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
package io.github.search5.hg4j.internal.changelog;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestRepos;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S01 5절(F-33): 캐시 없이 저장소 본문에서 heads 와 브랜치 heads 를 계산한다. 정답은 실제 hg 7.2 의 관찰이다:
 * {@code hg heads} 와 {@code hg branches -c} 를 정답 저장소 basic 에서 돌린 값(14 default, 11 "br anch" 열림,
 * 4 "br anch\x" 닫힘).
 */
class ChangelogTest {
    @Test
    void basic_저장소의_heads_와_브랜치_heads_가_hg_의_관찰과_같다() throws Exception {
        Path dir = TestRepos.s01Repos();
        try {
            RepoLayout l = RepoLayout.open(dir.resolve("basic"));
            Changelog cl = new Changelog(Revlog.open(l.storeDir().resolve("00changelog.i"), l.storeDir().resolve("00changelog.d")));
            // 위상 heads: 11 은 다른 브랜치(default)의 12 가 자식이라 위상 head 가 아니다(hg heads 는 브랜치 heads 를 보여 14, 11)
            assertThat(cl.heads()).containsExactly(4, 14);
            Map<String, Changelog.BranchHeads> bh = cl.branchHeads();
            assertThat(bh.keySet()).containsExactly("br anch", "br anch\\x", "default");
            assertThat(bh.get("default").open()).containsExactly(14);
            assertThat(bh.get("default").closed()).isEmpty();
            assertThat(bh.get("br anch").open()).containsExactly(11);
            assertThat(bh.get("br anch\\x").open()).isEmpty();
            assertThat(bh.get("br anch\\x").closed()).isEqualTo(List.of(4));
            assertThat(Changelog.branchOf(cl.read(11))).isEqualTo("br anch");
            assertThat(Changelog.branchOf(cl.read(0))).isEqualTo("default");
            assertThat(Changelog.closes(cl.read(4))).isTrue();
            assertThat(Changelog.closes(cl.read(3))).isFalse();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void 개정이_없으면_heads_도_없다() throws Exception {
        Path dir = SafeFiles.newTempDir("cl-");
        try {
            Changelog cl = new Changelog(Revlog.open(dir.resolve("none.i"), dir.resolve("none.d")));
            assertThat(cl.heads()).isEmpty();
            assertThat(cl.branchHeads()).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
