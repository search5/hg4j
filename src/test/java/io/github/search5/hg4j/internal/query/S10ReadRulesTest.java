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
package io.github.search5.hg4j.internal.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/** S10 read rules that have no reference vector: B-4 (shapes accepted on read), B-6 (clean errors), B-74 (broken obsstore) and B-3. */
class S10ReadRulesTest {
    private interface Body {
        void run(Path repo, String node3) throws Exception;
    }

    private static void withRepo(Body body) throws Exception {
        Path root = Vectors.bundle("S10", "repos.tar.xz").freshCopy("line");
        try {
            Path repo = root.resolve("line");
            RepoState st = RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build()));
            body.run(repo, java.util.HexFormat.of().formatHex(st.revlog().node(3)));
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    private static void write(Path repo, String rel, String text) throws Exception {
        Path f = repo.resolve(".hg").resolve(rel);
        Files.createDirectories(f.getParent());
        Files.write(f, text.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static byte[] phases(Path repo) throws Exception {
        return RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build())).phases();
    }

    @Test
    void phaserootsAcceptsUppercaseExtraSpacesCrlfAndNoFinalNewline() throws Exception {
        withRepo((repo, n) -> {
            write(repo, "store/phaseroots", "1   " + n.toUpperCase() + "\r\n");
            assertThat(phases(repo)[3]).isEqualTo((byte) 1);
            write(repo, "store/phaseroots", "2 " + n);
            assertThat(phases(repo)[3]).isEqualTo((byte) 2);
            write(repo, "store/phaseroots", "0 " + n + "\n");
            assertThat(phases(repo)[3]).isEqualTo((byte) 0);
        });
    }

    @Test
    void phaserootsIgnoresNodeNotInChangelog() throws Exception {
        withRepo((repo, n) -> {
            write(repo, "store/phaseroots", "2 " + "ab".repeat(20) + "\n");
            for (byte p : phases(repo)) {
                assertThat(p).isEqualTo((byte) 0);
            }
        });
    }

    @Test
    void phaserootsMalformedLinesAreCleanErrors() throws Exception {
        withRepo((repo, n) -> {
            String[] bad = {"\n", "1\n", "1 " + n + " x\n", "3 " + n + "\n", "-1 " + n + "\n", "x " + n + "\n",
                "1 " + n.substring(1) + "\n", "1 " + "0".repeat(40) + "\n", "1 zz" + n.substring(2) + "\n"};
            for (String b : bad) {
                write(repo, "store/phaseroots", b);
                assertThatThrownBy(() -> phases(repo)).as(b).isInstanceOfSatisfying(RepoFormatException.class,
                        e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CORRUPT));
            }
        });
    }

    @Test
    void brokenObsstoreFailsInsteadOfBeingIgnored() throws Exception {
        withRepo((repo, n) -> {
            // unknown format version
            write(repo, "store/obsstore", "\u0002rest");
            assertThatThrownBy(() -> RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build())))
                    .isInstanceOf(RepoFormatException.class).hasMessageContaining("unknown version 2");
            // version 1, the record length exceeds the remaining bytes
            write(repo, "store/obsstore", "\u0001\u0000\u0000\u0001\u0000abc");
            assertThatThrownBy(() -> RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build())))
                    .isInstanceOf(RepoFormatException.class);
            // version 1, the record length is smaller than the record header
            write(repo, "store/obsstore", "\u0001\u0000\u0000\u0000\u0005");
            assertThatThrownBy(() -> RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build())))
                    .isInstanceOf(RepoFormatException.class);
            // a one-byte file (the version only) holds no markers
            write(repo, "store/obsstore", "\u0001");
            assertThat(RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build())).markers()).isEmpty();
            write(repo, "store/obsstore", "");
            assertThat(RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build())).markers()).isEmpty();
        });
    }

    @Test
    void readingNeverWritesToTheRepository() throws Exception {
        withRepo((repo, n) -> {
            write(repo, "store/phaseroots", "1 " + n + "\n");
            java.util.Map<Path, Long> before = snapshot(repo);
            RepoState st = RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build()));
            st.visibleRevs(io.github.search5.hg4j.HgScope.VISIBLE);
            st.visibleRevs(io.github.search5.hg4j.HgScope.INCLUDING_SECRET);
            st.bookmarks();
            st.markers();
            assertThat(snapshot(repo)).isEqualTo(before);
        });
    }

    private static java.util.Map<Path, Long> snapshot(Path repo) throws Exception {
        java.util.Map<Path, Long> m = new java.util.TreeMap<>();
        try (var s = Files.walk(repo)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                m.put(p, Files.isDirectory(p) ? -1L : Files.getLastModifiedTime(p).toMillis() * 1_000_000 + Files.size(p));
            }
        }
        return m;
    }
}
