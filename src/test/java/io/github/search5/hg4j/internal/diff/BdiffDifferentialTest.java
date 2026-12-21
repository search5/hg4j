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
 * 구간 단위로 다시 짠 {@link Bdiff} 가 명세를 글자 그대로 옮긴 느린 기준 구현({@link BdiffReference})과 블록 목록이 원소 하나하나 같음을 무작위 입력으로 본다.
 * 입력 계열: 작은 어휘(중복 줄이 많음), 인기 줄 상한이 걸리는 큰 글(31000 줄 이상), 창(30000 줄)을 넘는 글.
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

    /** 원본 줄들에서 끼움, 지움, 바꿈, 구간 복제, 구간 이동을 섞어 두 번째 글을 만든다. */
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
        // 기준 구현이 느려서 입력을 줄였다(이전: 500~4500 줄).
        Random r = new Random(77);
        for (int n = 0; n < 200; n++) {
            int vocab = 2 + r.nextInt(400);
            List<String> a = randomLines(r, 200 + r.nextInt(500), vocab, r.nextDouble() * 0.5);
            same(join(a, true), join(mutate(r, a, 1 + r.nextInt(60), vocab), true), "mid " + n);
        }
    }

    /**
     * 31000 줄 이상이면 인기 줄 상한(nb/1000)이 걸리고, 30000 줄 이상이면 창이 영역보다 작아진다. 기준 구현이 느려서 줄 수가
     * 큰 쪽은 거의 모든 줄이 서로 다른 글(어휘 크게)과 편집 몇 개로 줄이고, 어휘가 작은 글은 시험하지 않는다
     * (이전: 6개 크기 x 어휘 2종, 최대 10만 줄). 어휘가 작은 큰 입력은 정답 large/ 와 BdiffLargeVectorTest 가 본다.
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

    /** 맞는 줄이 길게 이어진 글(작은 편집 몇 개). 이전에는 9만 줄이었으나 기준 구현이 느려서 3000 줄로 줄였다. */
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
