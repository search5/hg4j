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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S01 F-61 (the sum of chunk lengths in a delta chain is at most twice the full text, and there are at most 1000 deltas), S01 8.5 P-3 (the same fact
 * as F-61), F-62 (in a revlog that is not generaldelta, a delta is against rev-1 and the base column is the first revision of the chain).
 * Checks every revision of a filelog built by editing one file slightly more than a thousand times.
 */
@Tag("slow")
class DeltaChainRulesTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options(String... overrides) {
        HgEnvironment.Builder b = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"));
        for (int i = 0; i < overrides.length; i += 3) {
            b.configOverride(overrides[i], overrides[i + 1], overrides[i + 2]);
        }
        return OpenOptions.defaults().environment(b.build());
    }

    private static String text(int rev) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 1500; i++) {
            sb.append("line ").append(i).append(i == rev % 1500 ? " changed " + rev : " same text of the line").append('\n');
        }
        return sb.toString();
    }

    private static void build(Path repo, OpenOptions o, int revs) throws Exception {
        try (Hg hg = Hg.init().setDirectory(repo).setOptions(o).call()) {
            NodeId prev = null;
            for (int r = 0; r < revs; r++) {
                var c = hg.commit().setParent(prev == null ? new ParentSpec.Root() : new ParentSpec.Node(prev)).setUser(USER).setMessage("c" + r)
                        .setDate(WHEN).addChange(new FileChange.Put("f", FileContent.of(text(r).getBytes(StandardCharsets.UTF_8)), null));
                prev = c.call().node();
            }
        }
    }

    @Test
    void S01_F_61_generaldelta_chain_는_조각_길이_합이_2배_이하이고_delta_수가_1000_이하() throws Exception {
        Path w = SafeFiles.newTempDir("chain-gd");
        try {
            Path repo = w.resolve("r");
            build(repo, options(), 1150);
            Revlog f = Revlog.open(repo.resolve(".hg/store/data/f.i"), repo.resolve(".hg/store/data/f.d"));
            assertThat(f.count()).isEqualTo(1150);
            assertThat(f.generalDelta()).isTrue();
            int fulls = 0;
            int maxChain = 0;
            for (int r = 0; r < f.count(); r++) {
                int deltas = 0;
                long sum = f.storedLength(r);
                int cur = r;
                while (f.base(cur) != cur) {
                    int parent = f.deltaParent(cur);
                    deltas++;
                    cur = parent;
                    sum += f.storedLength(cur);
                }
                if (deltas == 0) {
                    fulls++;
                }
                maxChain = Math.max(maxChain, deltas);
                assertThat(deltas).as("rev %d delta 수", r).isLessThanOrEqualTo(1000);
                assertThat(sum).as("rev %d chain 조각 길이 합", r).isLessThanOrEqualTo(2L * f.fullLength(r));
            }
            assertThat(fulls).as("천 개가 넘는 개정이면 chain 이 끊기고 새 전체 글이 생긴다").isGreaterThanOrEqualTo(2);
            assertThat(maxChain).isGreaterThan(10);
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    @Test
    void S01_F_62_generaldelta_가_아닌_revlog_의_delta_는_rev_마이너스_1_이고_base_는_chain_첫_개정() throws Exception {
        Path w = SafeFiles.newTempDir("chain-nogd");
        try {
            Path repo = w.resolve("r");
            build(repo, options("format", "usegeneraldelta", "no", "format", "sparse-revlog", "no"), 300);
            Revlog f = Revlog.open(repo.resolve(".hg/store/data/f.i"), repo.resolve(".hg/store/data/f.d"));
            assertThat(f.generalDelta()).isFalse();
            assertThat(f.count()).isEqualTo(300);
            int deltaRevs = 0;
            for (int r = 0; r < f.count(); r++) {
                int base = f.base(r);
                if (base == r) {
                    continue;
                }
                deltaRevs++;
                assertThat(f.deltaParent(r)).as("rev %d delta 바탕", r).isEqualTo(r - 1);
                // The base is the first revision of the chain: that revision is its own base, and the base stays the same up to r
                assertThat(f.base(base)).isEqualTo(base);
                for (int k = base; k <= r; k++) {
                    assertThat(f.base(k)).as("rev %d 의 chain", k).isEqualTo(base);
                }
            }
            assertThat(deltaRevs).isGreaterThan(100);
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    @Test
    void S01_F_60_빈_글은_전체_글로_저장하고_다른_개정의_delta_바탕으로_쓰지_않는다() throws Exception {
        Path w = SafeFiles.newTempDir("chain-empty");
        try {
            Path repo = w.resolve("r");
            OpenOptions o = options();
            try (Hg hg = Hg.init().setDirectory(repo).setOptions(o).call()) {
                NodeId prev = null;
                String[] texts = {text(0), "", text(2), text(3), "", text(5)};
                for (int r = 0; r < texts.length; r++) {
                    prev = hg.commit().setParent(prev == null ? new ParentSpec.Root() : new ParentSpec.Node(prev)).setUser(USER).setMessage("c" + r)
                            .setDate(WHEN).addChange(new FileChange.Put("f", FileContent.of(texts[r].getBytes(StandardCharsets.UTF_8)), null)).call().node();
                }
            }
            Revlog f = Revlog.open(repo.resolve(".hg/store/data/f.i"), repo.resolve(".hg/store/data/f.d"));
            assertThat(f.count()).isEqualTo(6);
            for (int empty : new int[] {1, 4}) {
                assertThat(f.fullLength(empty)).isZero();
                assertThat(f.base(empty)).as("빈 글 rev %d 는 전체 글", empty).isEqualTo(empty);
            }
            for (int r = 0; r < f.count(); r++) {
                int p = f.deltaParent(r);
                assertThat(p == 1 || p == 4).as("rev %d 의 delta 바탕이 빈 글", r).isFalse();
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }
}
