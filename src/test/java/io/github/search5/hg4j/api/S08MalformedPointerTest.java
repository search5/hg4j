/*
 * Copyright 2026 Andrew Lee
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.lfs.LfsFixture;
import io.github.search5.hg4j.model.ForkResult;
import io.github.search5.hg4j.model.ObjectKind;
import io.github.search5.hg4j.model.PullResult;
import io.github.search5.hg4j.model.UnfetchedObject;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * A revision with a malformed LFS pointer: fork succeeds (R-90: the failure of one object does not cancel the job), and that object is reported as an unreceived
 * entry without a name (id). Pull rejects a malformed pointer and leaves the repository unchanged (R-51, GAP-E). No stand-in content is placed in the object location.
 */
class S08MalformedPointerTest {
    private Path tmp;

    @BeforeEach
    void setUp() throws IOException {
        tmp = SafeFiles.newTempDir("s08-badptr-");
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(tmp);
    }

    private static void assertIdLess(UnfetchedObject o) {
        assertThat(o.kind()).isEqualTo(ObjectKind.LFS);
        assertThat(o.id()).isNull();
        assertThat(o.path()).isEqualTo("a");
        assertThat(o.changeset()).isNotNull();
    }

    /**
     * S08 R-51, D-10 settled; GAP-E: for a revision holding a malformed LFS pointer, pull cancels the whole application (S07 R-110 5; hg accepts it:
     * stricter than the original). Pull does not succeed while reporting an unreceived entry without an id. The read-side behavior (V196) of filtering a malformed pointer already in the repository out of the list
     * is unchanged, and fork copies, so it succeeds as the tests below show.
     */
    @Test
    void pullRejectsTheMalformedPointerAndLeavesTheRepositoryUnchanged() throws Exception {
        Path src = LfsFixture.rawRepo(tmp, "src", "version https://git-lfs.github.com/spec/v1\nnot a pointer\n".getBytes(StandardCharsets.UTF_8));
        Path dst = tmp.resolve("dst");
        Hg.init().setDirectory(dst).call().close();
        var env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build();
        try (Hg h = Hg.open(dst, OpenOptions.defaults().environment(env))) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> h.pull().setSource(src.toString()).call())
                    .hasMessageContaining("invalid lfs pointer");
        }
        assertThat(!Files.exists(dst.resolve(".hg/store/00changelog.i")) || Files.size(dst.resolve(".hg/store/00changelog.i")) == 0).isTrue();
        assertThat(Files.exists(dst.resolve(".hg/store/lfs/objects")) && Files.list(dst.resolve(".hg/store/lfs/objects")).findAny()
                .isPresent()).isFalse();
    }

    @Test
    void forkSucceedsAndListsTheMalformedPointerWithoutAnId() throws Exception {
        Path src = LfsFixture.rawRepo(tmp, "src", "garbage that is not a pointer\n".getBytes(StandardCharsets.UTF_8));
        Path dst = tmp.resolve("forked");
        try (Hg h = Hg.open(src)) {
            ForkResult r = h.fork().setDestination(dst).call();
            assertThat(r.unfetchedObjects()).singleElement().satisfies(S08MalformedPointerTest::assertIdLess);
        }
        assertThat(Files.isDirectory(dst.resolve(".hg"))).isTrue();
    }

    /**
     * R3b2-13 (high risk): for LFS revisions of several shapes that cannot be read as a pointer, pull rejects and leaves the repository unchanged. For readable shapes it accepts, and the entry in the
     * unreceived list has an id that is a 64-character lowercase hexadecimal oid (the value read is never used as-is in a path or address). No object is created.
     */
    @Test
    void oddPointerShapesNeverFailThePullOrLeakAnUnvalidatedId() throws Exception {
        String hex = "ab".repeat(32);
        String v = "version https://git-lfs.github.com/spec/v1\n";
        String[] shapes = {
            v + "oid sha256:" + hex + "\n", // no size
            v + "size 5\n", // no oid
            v + "oid sha256:" + hex.toUpperCase() + "\nsize 5\n",
            v + "oid sha256:" + hex.substring(1) + "\nsize 5\n",
            v + "oid sha256:" + hex + "\nsize -1\n",
            v + "oid sha256:" + hex + "\nsize abc\n",
            v + "oid sha256:" + hex + "\nsize 99999999999999999999\n",
            v + "oid sha256:" + hex + "\nsize 5\ngarbage after the pointer\n",
            v + "oid sha256:" + hex + "\nsize 5\nx-extra value\n",
            v + "oid sha256:../../../etc/passwd\nsize 5\n",
            v + "oid md5:" + hex + "\nsize 5\n",
            "",
            "\0\0\0",
            "x".repeat(300_000),
        };
        for (int i = 0; i < shapes.length; i++) {
            Path src = LfsFixture.rawRepo(tmp, "src" + i, shapes[i].getBytes(StandardCharsets.UTF_8));
            Path dst = tmp.resolve("dst" + i);
            Hg.init().setDirectory(dst).call().close();
            var env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build();
            try (Hg h = Hg.open(dst, OpenOptions.defaults().environment(env))) {
                // GAP-E (S08 R-51): a shape that cannot be read as a pointer makes pull cancel (repository unchanged). A readable shape is accepted and the id of the unreceived entry is
                // 64 lowercase hexadecimal characters. Either way, an unvalidated id is never used in a path or address
                PullResult r = null;
                try {
                    r = h.pull().setSource(src.toString()).call();
                } catch (io.github.search5.hg4j.errors.HgFormatException e) {
                    assertThat(e.getMessage()).as("shape " + i).contains("invalid lfs pointer");
                    assertThat(!Files.exists(dst.resolve(".hg/store/00changelog.i")) || Files.size(dst.resolve(".hg/store/00changelog.i")) == 0).as("shape " + i).isTrue();
                }
                if (r != null) {
                    assertThat(r.newNodes()).as("shape " + i).hasSize(1);
                    assertThat(r.unfetchedObjects()).as("shape " + i).allSatisfy(o -> assertThat(o.id() == null || o.id().matches("[0-9a-f]{64}"))
                            .as(String.valueOf(o.id())).isTrue());
                }
            }
            assertThat(Files.exists(dst.resolve(".hg/store/lfs/objects")) && Files.list(dst.resolve(".hg/store/lfs/objects")).findAny()
                    .isPresent()).as("objects " + i).isFalse();
        }
    }
}
