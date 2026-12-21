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
 * S01 8.5 P-5 (intermediate snapshots, implementation test item): compares the stored size of a sparse-revlog built by a real hg 7.2
 * with the same history replayed into this library. Requires {@code hg}; the test is skipped otherwise. Tagged {@code slow}.
 * <p>
 * The reference repositories {@code chains-*} contain no intermediate snapshots (deltas whose base is not a parent), so this
 * test builds its own 200-revision file history that mixes large edits with branches forking from much older revisions. The
 * resulting revlog is added revision by revision, in the same order, through the library. The pass criterion is the Q-5 rule
 * (each revlog at most hg x 1.25 + 4096 bytes, total at most hg x 1.10 + 4096); the number of intermediate snapshots is only
 * printed to standard output as a progress indicator.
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

    /** A history that produces intermediate snapshots is stored at roughly the size hg produces. */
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
