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
package io.github.search5.hg4j.internal.merge;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Checks with random three-way inputs that {@link LineMerge}, whose memory layout was changed (a counting variant and a variant
 * that writes with the exact size), gives the same result text and conflict flag, byte for byte, as the previous implementation
 * ({@link LineMergeReference}). {@link LineMerge#conflicts}, which only computes whether there is a conflict, must give the same value.
 */
class LineMergeDifferentialTest {
    private static byte[] join(List<String> lines, boolean endNl, String eol) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            sb.append(lines.get(i));
            if (i + 1 < lines.size() || endNl) {
                sb.append(eol);
            }
        }
        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static List<String> mutate(Random r, List<String> src, int edits, int vocab) {
        List<String> t = new ArrayList<>(src);
        for (int e = 0; e < edits && !t.isEmpty(); e++) {
            int at = r.nextInt(t.size());
            int len = 1 + r.nextInt(Math.min(6, t.size() - at));
            switch (r.nextInt(4)) {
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
                default -> t.addAll(r.nextInt(t.size() + 1), new ArrayList<>(t.subList(at, at + len)));
            }
        }
        return t;
    }

    private static void check(byte[] z, byte[] a, byte[] b, boolean union, String what) {
        byte[] la = "local".getBytes(StandardCharsets.ISO_8859_1);
        byte[] lb = "other".getBytes(StandardCharsets.ISO_8859_1);
        LineMergeReference.Result want = LineMergeReference.merge(z, a, b, la, lb, union);
        LineMerge.Result got = LineMerge.merge(z, a, b, la, lb, union);
        assertThat(got.text()).as(what).isEqualTo(want.text());
        assertThat(got.conflict()).as(what).isEqualTo(want.conflict());
        assertThat(LineMerge.conflicts(z, a, b, la, lb, union)).as(what + " conflicts()").isEqualTo(want.conflict());
    }

    @Test
    void 무작위_세_글_6000벌() {
        Random r = new Random(1203);
        int conflicts = 0;
        for (int n = 0; n < 6000; n++) {
            int vocab = 1 + r.nextInt(30);
            List<String> z = new ArrayList<>();
            int len = r.nextInt(80);
            for (int i = 0; i < len; i++) {
                z.add("line" + r.nextInt(vocab));
            }
            String eol = r.nextInt(5) == 0 ? "\r\n" : "\n";
            byte[] zb = join(z, r.nextBoolean(), eol);
            byte[] ab = join(mutate(r, z, r.nextInt(6), vocab), r.nextBoolean(), eol);
            byte[] bb = join(mutate(r, z, r.nextInt(6), vocab), r.nextBoolean(), eol);
            boolean union = r.nextInt(8) == 0;
            check(zb, ab, bb, union, "case " + n);
            if (LineMerge.conflicts(zb, ab, bb, new byte[0], new byte[0], union)) {
                conflicts++;
            }
        }
        assertThat(conflicts).as("충돌이 나는 사례도 충분히 섞여야 한다").isGreaterThan(300);
    }

    @Test
    void 큰_글_창을_넘는_세_글() {
        Random r = new Random(9);
        List<String> z = new ArrayList<>();
        for (int i = 0; i < 70000; i++) {
            z.add("row " + i + " " + (i % 97));
        }
        for (int n = 0; n < 4; n++) {
            check(join(z, true, "\n"), join(mutate(r, z, 12, 5000), true, "\n"), join(mutate(r, z, 12, 5000), true, "\n"), false, "big " + n);
        }
    }
}
