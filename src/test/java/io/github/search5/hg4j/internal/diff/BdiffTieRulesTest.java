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
 * 같은 길이 후보의 승자 규칙(명세 4.3), 창 경계(4.6), 닿은 블록 밀기(5절)의 경계. 기대값은 명세 문장대로 손으로 따져 정했고 기준 구현의 결과와 같음을
 * 확인했다(명세 6.5 와 5절의 예는 명세에 적힌 값). 마지막 시험은 기준 구현({@link BdiffReference})과 작은 입력 전수 비교다.
 */
class BdiffTieRulesTest {
    /** 공백으로 나눈 낱말 하나가 한 줄(끝 줄바꿈 포함). */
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
        // 길이 2 후보가 행 1, 4, 7 에 있다. 영역 중앙 행은 (0 + 8 - 1) / 2 = 3, 행 1 만 앞쪽 절반(열 1 은 b 시작보다 오른쪽)
        expect(blocks("m1 m2 s m1 m2 t m1 m2", "m1 m2"), new int[] {0, 2, 0, 2}, new int[] {8, 8, 2, 2});
        // 길이 3 후보가 행 2, 5, 11. 중앙 행 5 까지가 앞쪽 절반이고 둘 다 열이 시작보다 오른쪽이라 마지막인 행 5 가 이긴다
        expect(blocks("a b c a b c d e f a b c", "x a b c y"), new int[] {3, 6, 1, 4}, new int[] {12, 12, 5, 5});
        // 앞쪽 절반의 후보가 하나뿐이므로 처음 나온 행이 이긴다(명세 6.5 의 첫 일치)
        expect(blocks("p a b q a b r", "a b"), new int[] {1, 3, 0, 2}, new int[] {7, 7, 2, 2});
        expect(blocks("a b", "p a b q a b r"), new int[] {0, 2, 1, 3}, new int[] {2, 2, 7, 7});
    }

    @Test
    void 같은_행에_후보가_여럿이면_b_중앙_이하인_가장_큰_열_없으면_가장_작은_열_4_3_둘째_조건() {
        // 행 0 은 창 시작이라 가장 작은 열
        expect(blocks("x", "x y x y x"), new int[] {0, 1, 0, 1}, new int[] {1, 1, 5, 5});
        // 행 1, 열 0 2 4, 중앙 열 (0 + 5 - 1) / 2 = 2 이하 가운데 가장 큰 열 2
        expect(blocks("q x", "x y x y x"), new int[] {1, 2, 2, 3}, new int[] {2, 2, 5, 5});
        // 열 0 2 3, 중앙 열 (0 + 4 - 1) / 2 = 1: 중앙 이하는 0 뿐
        expect(blocks("q x", "x y x x"), new int[] {1, 2, 0, 1}, new int[] {2, 2, 4, 4});
        // 열 2 3 은 모두 중앙(1) 보다 크다: 가장 작은 열
        expect(blocks("q x", "y y x x"), new int[] {1, 2, 2, 3}, new int[] {2, 2, 4, 4});
        // 열 1 2 4, 중앙 열 2: 2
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
        // 30000 줄: 행 0 과 20000 이 후보. 중앙 행 14999 까지만 앞쪽 절반이라 행 0 이 이긴다
        assertThat(Bdiff.blocks(longText(30000, new int[] {0, 20000}), b).get(0)).containsExactly(0, 1, 3, 4);
        // 30001 줄: 창은 행 1 부터라 행 0 은 후보가 아니고 행 20000 이 이긴다
        assertThat(Bdiff.blocks(longText(30001, new int[] {0, 20000}), b).get(0)).containsExactly(20000, 20001, 3, 4);
    }

    @Test
    void 밀기는_닿은_쌍마다_갈_수_있는_만큼_한_번에_밀고_앞_쌍의_결과를_다음_쌍이_읽는다_5절() {
        // 명세 5절의 예: 겹쳐 놓인 y 가 b 의 줄 2 로 밀린다
        expect(blocks("x y x x", "x y y x x"), new int[] {0, 2, 0, 2}, new int[] {2, 4, 3, 5}, new int[] {4, 4, 5, 5});
        // 맞는 줄이 없는 쪽(Q 가 끝 표지)은 밀리지 않는다
        expect(blocks("a a a a", "a a"), new int[] {0, 2, 0, 2}, new int[] {4, 4, 2, 2});
        // 줄이 하나 늘어 밀리는 한 칸 연쇄: 여러 줄이 한꺼번에 밀려도 결과가 한 줄씩 밀 때와 같다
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
