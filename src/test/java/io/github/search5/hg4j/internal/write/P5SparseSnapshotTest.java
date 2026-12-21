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

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.revlog.Revlog;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S01 8.5 P-5(중간 스냅샷, 시험 항목): 정답 저장소 {@code chains-*} 에는 중간 스냅샷(바탕이 부모가 아닌 delta)이 없어서, 큰 변경과
 * 오래된 개정에서 갈라지는 가지를 섞은 파일 이력(개정 200개)을 실제 hg 7.2 로 만들고(sparse-revlog 기본), 그 revlog 를 같은 순서로
 * 이 라이브러리에 더해 저장 크기를 견준다. 합격은 Q-5 의 기준(revlog 마다 hg x 1.25 + 4096 이하); 중간 스냅샷의 수는 진행 지표로
 * 표준 출력에 낸다.
 */
@Tag("slow")
@Order(6)
class P5SparseSnapshotTest {
    private static String line(Random r) {
        return "line x %016x%016x\n".formatted(r.nextLong(), r.nextLong());
    }

    private static void hg(Path cwd, String... a) throws Exception {
        TestHg.Out o = TestHg.run(cwd, a);
        assertThat(o.rc()).as(String.join(" ", a) + "\n" + o.out()).isZero();
    }

    private static int intermediate(Path index) throws Exception {
        Revlog rl = Revlog.open(index, index.resolveSibling(index.getFileName().toString().replaceAll("\\.i$", ".d")));
        int n = 0;
        for (int r = 0; r < rl.count(); r++) {
            int b = rl.base(r);
            if (b != r && b != rl.p1(r) && b != rl.p2(r)) {
                n++;
            }
        }
        return n;
    }

    @Test
    void 중간_스냅샷이_생기는_이력의_저장_크기가_hg_와_비슷하다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("p5");
        try {
            hg(work, "init", "r");
            Path repo = work.resolve("r");
            Random rnd = new Random(9);
            java.util.List<String> lines = new java.util.ArrayList<>();
            for (int i = 0; i < 800; i++) {
                lines.add(line(rnd));
            }
            for (int k = 0; k < 200; k++) {
                if (k % 5 == 0 && k > 20) {
                    int base = rnd.nextInt(Math.max(1, k - 3 - Math.max(0, k - 80))) + Math.max(0, k - 80);
                    hg(repo, "update", "-C", "-r", Integer.toString(base));
                    lines = new java.util.ArrayList<>(java.util.List.of(Files.readString(repo.resolve("f"),
                            java.nio.charset.StandardCharsets.ISO_8859_1).split("(?<=\n)")));
                }
                if (k > 0) {
                    int[] counts = {5, 40, 150, 300};
                    for (int j = counts[rnd.nextInt(4)]; j > 0; j--) {
                        lines.set(rnd.nextInt(lines.size()), line(rnd));
                    }
                }
                Files.writeString(repo.resolve("f"), String.join("", lines), java.nio.charset.StandardCharsets.ISO_8859_1);
                if (k == 0) {
                    hg(repo, "add", "f");
                }
                hg(repo, "commit", "-m", Integer.toString(k));
            }
            Path out = work.resolve("replayed");
            Files.createDirectories(out);
            var rs = ChainsByteIdentityTest.replay(repo, out, "o");
            Path hgStore = repo.resolve(".hg/store");
            Path ourStore = out.resolve("o/.hg/store");
            long hgInter = intermediate(hgStore.resolve("data/f.i"));
            long ourInter = intermediate(ourStore.resolve("data/f.i"));
            long hgSum = 0;
            long ourSum = 0;
            for (var r : rs) {
                String rel = r.log();
                for (String f : new String[] {rel, rel.replaceAll("\\.i$", ".d")}) {
                    long a = Files.exists(hgStore.resolve(f)) ? Files.size(hgStore.resolve(f)) : 0;
                    long b = Files.exists(ourStore.resolve(f)) ? Files.size(ourStore.resolve(f)) : 0;
                    hgSum += a;
                    ourSum += b;
                    if (f.equals("data/f.i") || f.equals("data/f.d")) {
                        System.out.println("P-5 " + f + " hg=" + a + " ours=" + b);
                    }
                    if (rel.equals("data/f.i")) {
                        assertThat(b).as(f).isLessThanOrEqualTo((long) (a * 1.25) + 4096);
                    }
                }
            }
            System.out.println("P-5 중간 스냅샷 hg=" + hgInter + " ours=" + ourInter + ", 저장소 전체 hg=" + hgSum + " ours=" + ourSum);
            assertThat(ourSum).isLessThanOrEqualTo((long) (hgSum * 1.10) + 4096);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
