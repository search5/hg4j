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
package io.github.search5.hg4j.internal.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.search5.hg4j.internal.TestRepos;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S01 section 9, F-67, F-65a: the filelog list (taken from history in layouts without fncache) and LFS object locations. */
class StoreFilesTest {
    private static Set<String> onDisk(RepoLayout l) throws IOException {
        Set<String> out = new TreeSet<>();
        for (String top : new String[] {"data", "dh"}) {
            Path base = l.storeDir().resolve(top);
            if (!Files.isDirectory(base)) {
                continue;
            }
            try (Stream<Path> s = Files.walk(base)) {
                for (Path p : (Iterable<Path>) s::iterator) {
                    if (Files.isRegularFile(p) && p.getFileName().toString().endsWith(".i")) {
                        out.add(l.storeDir().relativize(p).toString());
                    }
                }
            }
        }
        return out;
    }

    private static void check(Path dir, String repo, int[] total) throws Exception {
        RepoLayout l = RepoLayout.open(dir.resolve(repo));
        Set<String> got = new TreeSet<>();
        for (byte[] f : StoreFiles.filelogIndexFiles(l)) {
            got.add(new String(f, StandardCharsets.UTF_8));
        }
        assertThat(got).as(repo).isEqualTo(onDisk(l));
        total[0] += got.size();
    }

    @Test
    void 정답_저장소의_filelog_목록이_디스크의_색인_파일과_같다() throws Exception {
        Path dir = TestRepos.s01Repos2();
        Path dir1 = TestRepos.s01Repos();
        try {
            int[] total = {0};
            try (Stream<Path> s = Files.list(dir)) {
                for (Path repo : (Iterable<Path>) s::iterator) {
                    check(dir, repo.getFileName().toString(), total);
                }
            }
            try (Stream<Path> s = Files.list(dir1)) {
                for (Path repo : (Iterable<Path>) s::iterator) {
                    if (!repo.getFileName().toString().equals("tree")) {
                        check(dir1, repo.getFileName().toString(), total);
                    }
                }
            }
            assertThat(total[0]).isGreaterThan(100);
        } finally {
            SafeFiles.deleteTree(dir);
            SafeFiles.deleteTree(dir1);
        }
    }

    @Test
    void LFS_객체_위치는_store_폴더_아래이고_store_가_없는_배치는_hg_아래이다() throws Exception {
        Path dir = TestRepos.s01Repos();
        Path dir2 = TestRepos.s01Repos2();
        try {
            RepoLayout l = RepoLayout.open(dir.resolve("lfs"));
            String oid = "a3bcad49cdb7f646ed37a10ed8df0f931f33303825e40fe930acffb69c1a87af";
            assertThat(StoreFiles.lfsObject(l, oid)).isRegularFile();
            assertThat(StoreFiles.lfsObject(l, oid)).isEqualTo(l.storeDir().resolve("lfs/objects/a3/" + oid.substring(2)));
            RepoLayout flat = RepoLayout.open(dir2.resolve("nostore-S"));
            assertThat(StoreFiles.lfsObject(flat, oid)).isEqualTo(flat.hgDir().resolve("lfs/objects/a3/" + oid.substring(2)));
            // a share uses the source's store (F-91)
            RepoLayout share = RepoLayout.open(dir2.resolve("share-abs-S"));
            assertThat(StoreFiles.lfsObject(share, oid)).isEqualTo(
                    dir2.resolve("share-src-S/.hg/store/lfs/objects/a3/" + oid.substring(2)));
            for (String bad : new String[] {"", "../" + oid.substring(3), oid.toUpperCase(), oid + "0", oid.substring(1)}) {
                assertThrows(IllegalArgumentException.class, () -> StoreFiles.lfsObject(l, bad), bad);
            }
        } finally {
            SafeFiles.deleteTree(dir);
            SafeFiles.deleteTree(dir2);
        }
    }
}
