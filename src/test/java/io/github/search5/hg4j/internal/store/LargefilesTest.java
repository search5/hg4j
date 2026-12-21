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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S01 section 16 (F-97a): where a large file lives and whether it exists (6 recorded lfile cases), and for a share the
 * original's {@code .hg/largefiles} (F-93).
 */
class LargefilesTest {
    @Test
    void 정답_lfile_6건() throws Exception {
        Path dir = TestRepos.s01Repos2();
        try {
            int n = 0;
            for (Map<String, Object> r : Vectors.jsonl("S01", "expected2.jsonl.xz")) {
                if (!"lfile".equals(r.get("k"))) {
                    continue;
                }
                n++;
                RepoLayout l = RepoLayout.open(dir.resolve(Json.str(r.get("repo"))));
                String hash = Json.str(r.get("hash"));
                Path got = Largefiles.file(l, hash);
                assertThat(got.toRealPath()).isEqualTo(dir.resolve(Json.str(r.get("path"))).toRealPath());
                assertThat(Files.isRegularFile(got)).isTrue();
                assertThat(Files.exists(Largefiles.file(l, "0".repeat(40)))).isFalse();
            }
            assertThat(n).isEqualTo(6);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void share_는_원본의_largefiles_를_가리킨다() throws Exception {
        Path dir = TestRepos.s01Repos2();
        try {
            RepoLayout share = RepoLayout.open(dir.resolve("share-abs-S"));
            Path got = Largefiles.file(share, "a".repeat(40));
            assertThat(got).isEqualTo(dir.resolve("share-src-S/.hg/largefiles/" + "a".repeat(40)));
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void 해시가_40자_소문자_16진수가_아니면_거절한다() throws Exception {
        Path dir = TestRepos.s01Repos2();
        try {
            RepoLayout l = RepoLayout.open(dir.resolve("largefiles-S"));
            for (String bad : new String[] {"", "../x", "A".repeat(40), "a".repeat(39), "a".repeat(41), "g".repeat(40)}) {
                assertThrows(IllegalArgumentException.class, () -> Largefiles.file(l, bad), bad);
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
