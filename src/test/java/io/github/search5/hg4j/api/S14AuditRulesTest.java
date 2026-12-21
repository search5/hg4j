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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.FileMode;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Boundaries of S14 C-3, C-14, C-23c, C-49 and T-6c, found by cross-checking the specification against the code. Repositories are built with real hg. */
class S14AuditRulesTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private Path work;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        work = SafeFiles.newTempDir("s14a");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static String hg(Path dir, String... args) throws Exception {
        TestHg.Out o = TestHg.run(dir, args);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out();
    }

    private static void commit(Path dir, String message) throws Exception {
        hg(dir, "commit", "-m", message, "-u", "t <t@x>", "-d", "1700000000 0");
    }

    private static String node(Path dir, String rev) throws Exception {
        return hg(dir, "log", "-r", rev, "-T", "{node}").strip();
    }

    private Path repo() throws Exception {
        Path dir = work.resolve("r");
        Files.createDirectories(dir);
        hg(dir, "init", ".");
        Files.writeString(dir.resolve("a"), "a\n");
        Files.writeString(dir.resolve("e"), "");
        hg(dir, "add", "a", "e");
        commit(dir, "c0");
        return dir;
    }

    private static CommitCommand on(Hg hg, String parent) {
        return hg.commit().setParent(new ParentSpec.Node(NodeId.fromHex(parent))).setUser(USER).setDate(WHEN).setMessage("m");
    }

    private static void refused(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, HgErrorKind kind) {
        assertThatThrownBy(call).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(kind));
    }

    @Test
    void emptyOrNulSymlinkTargetIsRefusedForRenameAndCopyToo() throws Exception {
        Path dir = repo();
        String c0 = node(dir, "0");
        try (Hg hg = Hg.open(dir, options())) {
            refused(() -> on(hg, c0).addChange(new FileChange.Rename("a", "l", FileContent.of(new byte[0]), FileMode.SYMLINK)).call(),
                    HgErrorKind.SYMLINK);
            refused(() -> on(hg, c0).addChange(new FileChange.Copy("a", "l", FileContent.of(new byte[] {'x', 0}), FileMode.SYMLINK))
                    .call(), HgErrorKind.SYMLINK);
            refused(() -> on(hg, c0).addChange(new FileChange.Copy("e", "l", null, FileMode.SYMLINK)).call(), HgErrorKind.SYMLINK);
        }
        assertThat(node(dir, "tip")).isEqualTo(c0);
    }

    @Test
    void aRenameSourceRewrittenWithTheSameContentIsNotListedLikeHg() throws Exception {
        Path dir = repo();
        String c0 = node(dir, "0");
        Path other = work.resolve("hg");
        hg(work, "clone", "-q", dir.toString(), other.toString());
        hg(other, "mv", "a", "b");
        Files.writeString(other.resolve("a"), "a\n");
        hg(other, "add", "a");
        commit(other, "m");
        try (Hg hg = Hg.open(dir, options())) {
            NodeId made = on(hg, c0).addChange(new FileChange.Rename("a", "b", null, null))
                    .addChange(new FileChange.Put("a", FileContent.of("a\n".getBytes(StandardCharsets.US_ASCII)), null)).call().node();
            assertThat(made.toHex()).isEqualTo(node(other, "tip"));
        }
    }

    @Test
    void tagOnTheNullParentOfARepositoryWithAnOpenHeadNeedsForce() throws Exception {
        Path dir = repo();
        String c0 = node(dir, "0");
        try (Hg hg = Hg.open(dir, options())) {
            refused(() -> hg.tag().setParent(new ParentSpec.Root()).setUser(USER).setDate(WHEN).setNames(List.of("x"))
                    .setTarget(NodeId.fromHex(c0)).call(), HgErrorKind.TAGHEAD);
        }
        assertThat(node(dir, "tip")).isEqualTo(c0);
    }

    @Test
    void anUnreadableParentTagFileIsRefusedBeforeThePretagHookWithItsPath() throws Exception {
        Path dir = repo();
        String c0 = node(dir, "0");
        Files.writeString(dir.resolve(".hgtags"), c0 + " one\n");
        hg(dir, "add", ".hgtags");
        commit(dir, "c1");
        Files.writeString(dir.resolve(".hgtags"), c0 + " one\n" + c0 + " two\n");
        commit(dir, "c2");
        String c2 = node(dir, "2");
        Files.writeString(dir.resolve(".hgtags"), c0 + " one\n");
        commit(dir, "c3");
        hg(dir, "--config", "extensions.censor=", "censor", "-r", "2", ".hgtags");
        Files.writeString(dir.resolve(".hg/hgrc"), "[hooks]\npretag = touch pretag-ran\n");
        try (Hg hg = Hg.open(dir, options())) {
            Throwable t = catchThrowable(() -> hg.tag().setParent(new ParentSpec.Node(NodeId.fromHex(c2))).setUser(USER).setDate(WHEN)
                    .setNames(List.of("x")).setTarget(NodeId.fromHex(c0)).setForce(true).call());
            assertThat(t).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CENSORED));
            assertThat(t).hasMessageContaining(".hgtags");
        }
        assertThat(dir.resolve("pretag-ran")).doesNotExist();
    }
}
