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
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/** Rules of S11 sections 4 and 5 that have no reference vector: C-2, C-3, C-6, C-7, C-8, D-3 and TR-5. */
class S11FilesRulesTest {
    private interface Body {
        void run(Path repo) throws Exception;
    }

    private static void withCopy(String name, Body body) throws Exception {
        Path root = Vectors.bundle("S11", "repos.tar.xz").freshCopy(name);
        try {
            body.run(root.resolve(name));
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    private static Query open(Path repo, boolean secret) throws Exception {
        return Query.of(RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build())), (secret ? io.github.search5.hg4j.HgScope.INCLUDING_SECRET : io.github.search5.hg4j.HgScope.VISIBLE));
    }

    private static List<Path> files(Path dir) throws Exception {
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).toList();
        }
    }

    @Test
    void missingLfsObjectReportsWhichFileAndStillAnswersSize() throws Exception {
        withCopy("lfs-missing", repo -> {
            Query q = open(repo, false);
            int tip = q.tipRev();
            byte[] path = "y.big".getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            assertThatThrownBy(() -> q.cat(tip, path, out)).isInstanceOfSatisfying(QueryException.class, e -> {
                assertThat(e.kind()).isEqualTo(HgErrorKind.LFS_MISSING);
                assertThat(e.missing()).hasSize(1);
                assertThat(e.missing().get(0).path()).isEqualTo("y.big");
                assertThat(e.missing().get(0).oid()).hasSize(64);
                assertThat(e.missing().get(0).size()).isPositive();
                assertThat(e.getMessage()).doesNotContain(repo.toString());
            });
            assertThat(out.size()).isZero(); // no substitute content is returned
            assertThat(q.size(tip, path)).isPositive(); // the pointer's size, available even without the object
        });
    }

    @Test
    void userCacheIsNeverRead() throws Exception {
        withCopy("lfs", repo -> {
            Query q = open(repo, false);
            int tip = 0;
            byte[] path = "x.big".getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream good = new ByteArrayOutputStream();
            q.cat(tip, path, good);
            Path objects = repo.resolve(".hg/store/lfs/objects");
            Path cache = repo.resolveSibling("usercache");
            Files.createDirectories(cache);
            for (Path f : files(objects)) {
                Path rel = objects.relativize(f);
                Files.createDirectories(cache.resolve(rel).getParent());
                Files.copy(f, cache.resolve(rel));
                Files.delete(f);
            }
            Files.writeString(repo.resolve(".hg/hgrc"), "[lfs]\nusercache = " + cache + "\n");
            Query q2 = open(repo, false);
            assertThatThrownBy(() -> q2.cat(tip, path, new ByteArrayOutputStream())).isInstanceOfSatisfying(
                    QueryException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.LFS_MISSING));
            assertThat(good.size()).isPositive();
        });
    }

    @Test
    void corruptLfsObjectFailsAtTheEndNotSilently() throws Exception {
        withCopy("lfs", repo -> {
            Query q = open(repo, false);
            int tip = 0;
            byte[] path = "x.big".getBytes(StandardCharsets.UTF_8);
            Path obj = files(repo.resolve(".hg/store/lfs/objects")).get(0);
            byte[] content = Files.readAllBytes(obj);
            content[content.length / 2] ^= 0x55;
            Files.write(obj, content);
            // It is not known which object belongs to x.big, so every object is corrupted (one above, the rest below)
            for (Path f : files(repo.resolve(".hg/store/lfs/objects"))) {
                byte[] c = Files.readAllBytes(f);
                if (c.length > 0) {
                    c[0] ^= 0x55;
                    Files.write(f, c);
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            assertThatThrownBy(() -> q.cat(tip, path, out)).isInstanceOf(java.io.IOException.class);
        });
    }

    @Test
    void largefilesAreOnlyInterpretedWithTheRequirement() throws Exception {
        withCopy("largefiles", repo -> {
            Query q = open(repo, false);
            int tip = 0;
            ByteArrayOutputStream big = new ByteArrayOutputStream();
            q.cat(tip, "l/data.bin".getBytes(StandardCharsets.UTF_8), big);
            assertThat(big.size()).isGreaterThan(41);
            ByteArrayOutputStream standin = new ByteArrayOutputStream();
            q.cat(tip, ".hglf/l/data.bin".getBytes(StandardCharsets.UTF_8), standin);
            assertThat(standin.size()).isEqualTo(41);
            // Once the requirement is removed, .hglf/ is an ordinary directory and the original name does not exist
            Path req = repo.resolve(".hg/store/requires");
            Files.writeString(req, Files.readString(req).replace("largefiles\n", ""));
            Query plain = open(repo, false);
            assertThatThrownBy(() -> plain.cat(tip, "l/data.bin".getBytes(StandardCharsets.UTF_8), new ByteArrayOutputStream()))
                    .isInstanceOf(QueryException.class);
            ByteArrayOutputStream again = new ByteArrayOutputStream();
            plain.cat(tip, ".hglf/l/data.bin".getBytes(StandardCharsets.UTF_8), again);
            assertThat(again.size()).isEqualTo(41);
        });
    }

    @Test
    void missingLargefileObjectIsReported() throws Exception {
        withCopy("largefiles", repo -> {
            for (Path f : files(repo.resolve(".hg/largefiles"))) {
                Files.delete(f);
            }
            Query q = open(repo, false);
            assertThatThrownBy(() -> q.cat(q.tipRev(), "moved.bin".getBytes(StandardCharsets.UTF_8),
                    new ByteArrayOutputStream())).isInstanceOfSatisfying(QueryException.class, e -> {
                        assertThat(e.kind()).isEqualTo(HgErrorKind.LFS_MISSING);
                        assertThat(e.missing().get(0).largefile()).isTrue();
                        assertThat(e.missing().get(0).path()).isEqualTo("moved.bin");
                    });
        });
    }

    @Test
    void catOfAFolderIsAnErrorAndWritesNothing() throws Exception {
        withCopy("basic", repo -> {
            Query q = open(repo, false);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            assertThatThrownBy(() -> q.cat(q.tipRev(), "dir".getBytes(StandardCharsets.UTF_8), out))
                    .isInstanceOfSatisfying(QueryException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.NOT_A_FILE));
            assertThat(out.size()).isZero();
        });
    }

    private static List<String> keys(List<Query.TreeItem> items) {
        return items.stream().map(i -> new String(i.key(), StandardCharsets.UTF_8)).toList();
    }

    @Test
    void treeInPiecesEqualsTheWholeAndTrailingSlashRules() throws Exception {
        withCopy("basic", repo -> {
            Query q = open(repo, false);
            int tip = q.tipRev();
            byte[] root = new byte[0];
            List<Query.TreeItem> whole = q.tree(tip, root, 0, new byte[0], -1, false);
            assertThat(whole.size()).isGreaterThan(5);
            for (int n : new int[] {1, 2, 3}) {
                List<Query.TreeItem> joined = new ArrayList<>();
                byte[] after = new byte[0];
                while (true) {
                    List<Query.TreeItem> piece = q.tree(tip, root, 0, after, n, false);
                    if (piece.isEmpty()) {
                        break;
                    }
                    joined.addAll(piece);
                    after = piece.get(piece.size() - 1).key();
                }
                assertThat(joined.stream().map(i -> new String(i.key(), StandardCharsets.UTF_8)).toList())
                        .isEqualTo(whole.stream().map(i -> new String(i.key(), StandardCharsets.UTF_8)).toList());
            }
            // A directory query ignores one trailing /, while an entry query with a trailing / finds nothing
            assertThat(keys(q.tree(tip, "dir/".getBytes(StandardCharsets.UTF_8), 0, new byte[0], -1, false)))
                    .isEqualTo(keys(q.tree(tip, "dir".getBytes(StandardCharsets.UTF_8), 0, new byte[0], -1, false)));
            assertThatThrownBy(() -> q.entry(tip, "dir/".getBytes(StandardCharsets.UTF_8))).isInstanceOf(QueryException.class);
            // a does not include ab/, and .. and a leading / match nothing
            for (String bad : new String[] {"..", "/dir", "dir//sub", "di"}) {
                assertThatThrownBy(() -> q.tree(tip, bad.getBytes(StandardCharsets.UTF_8), 0, new byte[0], -1, false))
                        .as(bad).isInstanceOf(QueryException.class);
            }
            // the root of an empty revision exists and lists nothing
            assertThat(q.tree(-1, root, 0, new byte[0], -1, false)).isEmpty();
        });
    }
}
