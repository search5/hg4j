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
import org.junit.jupiter.api.Test;

/**
 * Boundaries of the equal-length candidate winner rule (spec 4.3), the window boundary (4.6) and pushing of touching blocks (section 5). The expected values were worked out by hand from the spec sentences and
 * confirmed to equal the result of the reference implementation (the examples of spec 6.5 and section 5 are the values written in the spec). The last test compares exhaustively on small inputs with the reference implementation ({@link BdiffReference}).
 */
class BdiffTieRulesTest {
    /** Each whitespace-separated word is one line (including a trailing newline). */
    private static byte[] text(String words) {
        StringBuilder sb = new StringBuilder();
        for (String w : words.split(" ")) {
            if (!w.isEmpty()) {
                sb.append(w).append('\n');
            }
        }
        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static List<int[]> blocks(String a, String b) {
        return Bdiff.blocks(text(a), text(b));
    }

    private static void expect(List<int[]> got, int[]... want) {
        assertThat(got).hasSize(want.length);
        for (int i = 0; i < want.length; i++) {
            assertThat(got.get(i)).as("block " + i).containsExactly(want[i]);
        }
    }

    @Test
    void 같은_길이_행이_여럿이면_앞쪽_절반의_마지막_행이_이긴다_4_3_첫째_조건() {
        // length-2 candidates are in rows 1, 4 and 7. The middle row of the region is (0 + 8 - 1) / 2 = 3, and only row 1 is in the front half (column 1 is to the right of the start of b)
        expect(blocks("m1 m2 s m1 m2 t m1 m2", "m1 m2"), new int[] {0, 2, 0, 2}, new int[] {8, 8, 2, 2});
        // length-3 candidates are in rows 2, 5 and 11. The front half extends to the middle row 5 and both columns are right of the start, so row 5, the last one, wins
        expect(blocks("a b c a b c d e f a b c", "x a b c y"), new int[] {3, 6, 1, 4}, new int[] {12, 12, 5, 5});
        // only one candidate lies in the front half, so the row that appears first wins (the first match of spec 6.5)
        expect(blocks("p a b q a b r", "a b"), new int[] {1, 3, 0, 2}, new int[] {7, 7, 2, 2});
        expect(blocks("a b", "p a b q a b r"), new int[] {0, 2, 1, 3}, new int[] {2, 2, 7, 7});
    }

    @Test
    void 같은_행에_후보가_여럿이면_b_중앙_이하인_가장_큰_열_없으면_가장_작은_열_4_3_둘째_조건() {
        // row 0 is the window start, so the smallest column
        expect(blocks("x", "x y x y x"), new int[] {0, 1, 0, 1}, new int[] {1, 1, 5, 5});
        // row 1 with columns 0 2 4 and middle column (0 + 5 - 1) / 2 = 2: the largest column at or below the middle is 2
        expect(blocks("q x", "x y x y x"), new int[] {1, 2, 2, 3}, new int[] {2, 2, 5, 5});
        // columns 0 2 3 and middle column (0 + 4 - 1) / 2 = 1: only 0 is at or below the middle
        expect(blocks("q x", "x y x x"), new int[] {1, 2, 0, 1}, new int[] {2, 2, 4, 4});
        // columns 2 and 3 are both above the middle (1): the smallest column
        expect(blocks("q x", "y y x x"), new int[] {1, 2, 2, 3}, new int[] {2, 2, 4, 4});
        // columns 1 2 4 and middle column 2: 2
        expect(blocks("q x", "y x x y x"), new int[] {1, 2, 2, 3}, new int[] {2, 2, 5, 5});
    }

    private static byte[] longText(int lines, int[] sameAtRows) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines; i++) {
            sb.append("u").append(i).append('\n');
        }
        List<String> parts = new ArrayList<>(List.of(sb.toString().split("\n")));
        for (int row : sameAtRows) {
            parts.set(row, "m");
        }
        return (String.join("\n", parts) + "\n").getBytes(StandardCharsets.ISO_8859_1);
    }

    @Test
    void 창_경계에서_첫_행이_후보에서_빠진다_4_6() {
        byte[] b = text("z0 z1 z2 m z4 z5 z6 z7 z8 z9");
        // 30000 lines: rows 0 and 20000 are candidates. Only up to the middle row 14999 is the front half, so row 0 wins
        assertThat(Bdiff.blocks(longText(30000, new int[] {0, 20000}), b).get(0)).containsExactly(0, 1, 3, 4);
        // 30001 lines: the window starts at row 1, so row 0 is not a candidate and row 20000 wins
        assertThat(Bdiff.blocks(longText(30001, new int[] {0, 20000}), b).get(0)).containsExactly(20000, 20001, 3, 4);
    }

    @Test
    void 밀기는_닿은_쌍마다_갈_수_있는_만큼_한_번에_밀고_앞_쌍의_결과를_다음_쌍이_읽는다_5절() {
        // the example of spec section 5: the overlapping y is pushed to line 2 of b
        expect(blocks("x y x x", "x y y x x"), new int[] {0, 2, 0, 2}, new int[] {2, 4, 3, 5}, new int[] {4, 4, 5, 5});
        // a side with no matching line (Q is the end marker) is not pushed
        expect(blocks("a a a a", "a a"), new int[] {0, 2, 0, 2}, new int[] {4, 4, 2, 2});
        // a one-step chain where one line was added and is pushed: pushing several lines at once gives the same result as pushing them one line at a time
        expect(blocks("x x x y x x x", "x x x x y x x x"), new int[] {0, 7, 1, 8}, new int[] {7, 7, 8, 8});
    }

    private static List<byte[]> allTexts(int alphabet, int maxLines) {
        List<byte[]> out = new ArrayList<>();
        List<int[]> level = new ArrayList<>();
        level.add(new int[0]);
        for (int n = 0; n <= maxLines; n++) {
            List<int[]> next = new ArrayList<>();
            for (int[] w : level) {
                StringBuilder sb = new StringBuilder();
                for (int v : w) {
                    sb.append((char) ('a' + v)).append('\n');
                }
                out.add(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
                if (n < maxLines) {
                    for (int v = 0; v < alphabet; v++) {
                        int[] longer = java.util.Arrays.copyOf(w, n + 1);
                        longer[n] = v;
                        next.add(longer);
                    }
                }
            }
            level = next;
        }
        return out;
    }

    @Test
    void 작은_알파벳_짧은_글_전수는_기준_구현과_같다() {
        List<byte[]> texts = allTexts(3, 6);
        for (byte[] a : texts) {
            for (byte[] b : texts) {
                List<int[]> want = BdiffReference.blocks(a, b);
                List<int[]> got = Bdiff.blocks(a, b);
                assertThat(got).hasSameSizeAs(want);
                for (int i = 0; i < want.size(); i++) {
                    assertThat(got.get(i)).containsExactly(want.get(i));
                }
            }
        }
    }
}
