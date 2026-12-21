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

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgCursorException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.query.HeapInjection;
import io.github.search5.hg4j.query.ArchiveFormat;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S11 DF-33, query side: even when the heap really runs short, {@code OutOfMemoryError} does not reach the application and the call
 * ends with a resource error (RESOURCE). The heap shortage is injected with {@link HeapInjection}. The injection is global, so the test
 * runs only in the serial group.
 */
@Tag("serial")
class S11HeapExhaustionTest {
    private static final NodeId NODE = NodeId.fromHex("2fbd8bdd5c44e9c9fe3743840902b79bea3568c1");

    @AfterEach
    void off() {
        HeapInjection.at = null;
    }

    private interface Body {
        void run(Hg hg, Path work) throws Exception;
    }

    private static void with(Body body) throws Exception {
        Path root = Vectors.bundle("S11", "repos.tar.xz").freshCopy("basic");
        Path work = SafeFiles.newTempDir("heap");
        try (Hg hg = Hg.open(root.resolve("basic")).includingSecret()) {
            body.run(hg, work);
        } finally {
            SafeFiles.deleteTree(root);
            SafeFiles.deleteTree(work);
        }
    }

    private static void inject(String point) {
        HeapInjection.at = point::equals;
    }

    private static void resource(Throwable t) {
        assertThat(t).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.RESOURCE));
    }

    @Test
    void catFailsWithAResourceErrorAndTheHandleStaysUsable() throws Exception {
        with((hg, work) -> {
            inject("cat.copy");
            assertThatThrownBy(() -> hg.cat().setRevision(NODE).setPath("README").call()).isInstanceOf(HgLimitException.class).satisfies(S11HeapExhaustionTest::resource);
            assertThatThrownBy(() -> hg.cat().setRevision(NODE).setPath("README").copyTo(new ByteArrayOutputStream()))
                    .isInstanceOf(HgRepositoryException.class).satisfies(S11HeapExhaustionTest::resource);
            assertThatThrownBy(() -> hg.cat().setRevision(NODE).setPath("README").openStream()).satisfies(S11HeapExhaustionTest::resource);
            assertThatThrownBy(() -> hg.cat().setRevision(NODE).setPath("README").readHead(3)).satisfies(S11HeapExhaustionTest::resource);
            off();
            assertThat(new String(hg.cat().setRevision(NODE).setPath("README").call(), StandardCharsets.UTF_8)).isNotEmpty();
        });
    }

    @Test
    void archiveToAFileLeavesNothingBehind() throws Exception {
        with((hg, work) -> {
            for (ArchiveFormat f : List.of(ArchiveFormat.TAR, ArchiveFormat.TGZ, ArchiveFormat.ZIP)) {
                Path out = work.resolve("a." + f.name().toLowerCase());
                HeapInjection.at = p -> p.equals("archive.member");
                assertThatThrownBy(() -> hg.archive().setRevision(new RevisionSelector.Node(NODE)).setFormat(f).setDestination(out).call())
                        .isInstanceOf(HgLimitException.class).satisfies(S11HeapExhaustionTest::resource);
                assertThat(out).doesNotExist();
            }
            Path files = work.resolve("files");
            HeapInjection.at = p -> p.equals("archive.member");
            assertThatThrownBy(() -> hg.archive().setRevision(new RevisionSelector.Node(NODE)).setFormat(ArchiveFormat.FILES).setDestination(files).call())
                    .isInstanceOf(HgLimitException.class).satisfies(S11HeapExhaustionTest::resource);
            assertThat(files).doesNotExist();
            off();
            assertThat(hg.archive().setRevision(new RevisionSelector.Node(NODE)).setFormat(ArchiveFormat.TAR).setDestination(work.resolve("ok.tar")).call().fileCount())
                    .isGreaterThan(0);
        });
    }

    @Test
    void archiveToAStreamDoesNotCloseTheListing() throws Exception {
        with((hg, work) -> {
            // treat the heap as exhausted at the third member: only the first two members (not counting the meta file) are written, and there is neither the zip central directory nor the tar end marker (C-8)
            int[] seen = {0};
            HeapInjection.at = p -> p.equals("archive.member") && ++seen[0] == 3;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            assertThatThrownBy(() -> hg.archive().setRevision(new RevisionSelector.Node(NODE)).setFormat(ArchiveFormat.ZIP).setOutput(out).call())
                    .isInstanceOf(HgLimitException.class).satisfies(S11HeapExhaustionTest::resource);
            byte[] b = out.toByteArray();
            for (int i = 0; i + 3 < b.length; i++) {
                assertThat(b[i] == 'P' && b[i + 1] == 'K' && b[i + 2] == 5 && b[i + 3] == 6).as("zip 의 끝 목록이 없다").isFalse();
            }
            seen[0] = 0;
            ByteArrayOutputStream tar = new ByteArrayOutputStream();
            assertThatThrownBy(() -> hg.archive().setRevision(new RevisionSelector.Node(NODE)).setFormat(ArchiveFormat.TAR).setOutput(tar).call())
                    .isInstanceOf(HgLimitException.class);
            byte[] t = tar.toByteArray();
            // the tar end marker is two zero blocks (1024 bytes): the last 1024 bytes are not all zero
            boolean allZero = t.length >= 1024;
            for (int i = Math.max(0, t.length - 1024); i < t.length; i++) {
                allZero &= t[i] == 0;
            }
            assertThat(allZero).as("tar 의 끝 표시가 없다").isFalse();
        });
    }

    @Test
    void cursorsFailWithACursorExceptionOfKindResource() throws Exception {
        with((hg, work) -> {
            inject("cursor.next");
            assertThatThrownBy(() -> {
                try (var c = hg.log().setStart(NODE).call()) {
                    c.iterator().next();
                }
            }).isInstanceOf(HgCursorException.class).satisfies(t -> assertThat(((HgCursorException) t).kind()).isEqualTo(HgErrorKind.RESOURCE));
            assertThatThrownBy(() -> {
                try (var c = hg.manifest().setRevision(NODE).call()) {
                    c.iterator().next();
                }
            }).isInstanceOf(HgCursorException.class);
            assertThatThrownBy(() -> {
                try (var c = hg.tree().setRevision(NODE).setUnlimitedDepth().call()) {
                    c.iterator().next();
                }
            }).isInstanceOf(HgCursorException.class);
            off();
            try (var c = hg.log().setStart(NODE).call()) {
                assertThat(c.iterator().hasNext()).isTrue();
            }
        });
    }
}
