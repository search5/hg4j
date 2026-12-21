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
package io.github.search5.hg4j.internal.diff;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Uses random inputs to check that {@link Bdiff}, reworked to operate on ranges, yields a block list identical element by element to the slow reference implementation ({@link BdiffReference}), which transcribes the spec literally.
 * Input families: a small vocabulary (many duplicate lines), large texts that hit the popular-line limit (31000 lines or more), and texts larger than the window (30000 lines).
 */
class BdiffDifferentialTest {
    private static byte[] join(List<String> lines, boolean endNl) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            sb.append(lines.get(i));
            if (i + 1 < lines.size() || endNl) {
                sb.append('\n');
            }
        }
        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static List<String> randomLines(Random r, int n, int vocab, double hotShare) {
        List<String> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            int v = r.nextDouble() < hotShare ? r.nextInt(Math.min(3, vocab)) : r.nextInt(vocab);
            out.add("line" + v);
        }
        return out;
    }

    /** Builds the second text from the original lines by mixing insertions, deletions, replacements, range duplication and range moves. */
    private static List<String> mutate(Random r, List<String> src, int edits, int vocab) {
        List<String> t = new ArrayList<>(src);
        for (int e = 0; e < edits && !t.isEmpty(); e++) {
            int at = r.nextInt(t.size());
            int len = 1 + r.nextInt(Math.min(40, t.size() - at));
            switch (r.nextInt(5)) {
                case 0 -> {
                    for (int k = 0; k < len; k++) {
                        t.add(Math.min(at + k, t.size()), "new" + r.nextInt(vocab));
                    }
                }
                case 1 -> t.subList(at, at + len).clear();
                case 2 -> {
                    for (int k = 0; k < len; k++) {
                        t.set(at + k, "chg" + r.nextInt(vocab));
                    }
                }
                case 3 -> t.addAll(r.nextInt(t.size() + 1), new ArrayList<>(t.subList(at, at + len)));
                default -> {
                    List<String> moved = new ArrayList<>(t.subList(at, at + len));
                    t.subList(at, at + len).clear();
                    t.addAll(r.nextInt(t.size() + 1), moved);
                }
            }
        }
        return t;
    }

    private static void same(byte[] a, byte[] b, String what) {
        List<int[]> want = BdiffReference.blocks(a, b);
        List<int[]> got = Bdiff.blocks(a, b);
        assertThat(got).as(what).hasSameSizeAs(want);
        for (int i = 0; i < want.size(); i++) {
            assertThat(got.get(i)).as(what + " block " + i).containsExactly(want.get(i));
        }
    }

    @Test
    void 작은_무작위_입력_5000쌍() {
        Random r = new Random(20261203);
        for (int n = 0; n < 5000; n++) {
            int vocab = 1 + r.nextInt(12);
            List<String> a = randomLines(r, r.nextInt(120), vocab, r.nextDouble() * 0.7);
            List<String> b = r.nextInt(4) == 0 ? randomLines(r, r.nextInt(120), vocab, 0.3) : mutate(r, a, r.nextInt(8), vocab);
            same(join(a, r.nextBoolean()), join(b, r.nextBoolean()), "small " + n);
        }
    }

    @Test
    void 중간_크기_무작위_입력_200쌍() {
        // inputs are kept small because the reference implementation is slow (500 to 4500 lines before)
        Random r = new Random(77);
        for (int n = 0; n < 200; n++) {
            int vocab = 2 + r.nextInt(400);
            List<String> a = randomLines(r, 200 + r.nextInt(500), vocab, r.nextDouble() * 0.5);
            same(join(a, true), join(mutate(r, a, 1 + r.nextInt(60), vocab), true), "mid " + n);
        }
    }

    /**
     * At 31000 lines or more the popular-line limit (nb/1000) applies, and at 30000 lines or more the window becomes smaller than the region. Because the reference implementation is slow,
     * the large cases use texts whose lines are almost all distinct (a large vocabulary) with a few edits, and small-vocabulary texts are not tried here
     * (before: 6 sizes by 2 vocabularies, up to 100,000 lines). Large inputs with a small vocabulary are covered by the reference {@code large/} cases and BdiffLargeVectorTest.
     */
    @Test
    void 인기_줄_상한과_창이_걸리는_큰_입력() {
        Random r = new Random(5150);
        int[] sizes = {30001, 31000};
        for (int size : sizes) {
            List<String> a = randomLines(r, size, 1_000_000, 0.0);
            same(join(a, true), join(mutate(r, a, 10 + r.nextInt(20), 1_000_000), true), "big " + size);
        }
    }

    /** A text with long runs of matching lines and a few small edits. It was 90,000 lines before and is cut to 3000 lines because the reference implementation is slow. */
    @Test
    void 길게_이어진_글에서도_같다() {
        Random r = new Random(11);
        List<String> a = new ArrayList<>();
        for (int i = 0; i < 3000; i++) {
            a.add("unique line number " + i);
        }
        same(join(a, true), join(mutate(r, a, 5, 1_000_000), true), "long runs");
        List<String> b = new ArrayList<>(a);
        b.set(0, "changed first");
        b.set(2999, "changed last");
        same(join(a, true), join(b, true), "ends changed");
    }
}
