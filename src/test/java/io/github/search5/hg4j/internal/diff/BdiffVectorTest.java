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
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import vectors.Vectors;

/** The 363 reference Bdiff cases: the block list must match element by element. */
class BdiffVectorTest {
    @Test
    void allCases() throws Exception {
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Map<String, Object> c : Vectors.jsonl("Bdiff", "cases.jsonl")) {
            total++;
            byte[] a = ((String) c.get("a")).getBytes(StandardCharsets.ISO_8859_1);
            byte[] b = ((String) c.get("b")).getBytes(StandardCharsets.ISO_8859_1);
            List<int[]> want = new ArrayList<>();
            for (Object o : (List<?>) c.get("blocks")) {
                List<?> t = (List<?>) o;
                want.add(new int[] {((Number) t.get(0)).intValue(), ((Number) t.get(1)).intValue(),
                    ((Number) t.get(2)).intValue(), ((Number) t.get(3)).intValue()});
            }
            List<int[]> got = Bdiff.blocks(a, b);
            if (!same(want, got)) {
                failures.add(c.get("name") + " got " + show(got) + " want " + show(want));
            }
        }
        assertThat(total).isEqualTo(363);
        assertThat(failures).as("failed %d, first: %s", failures.size(), failures.stream().limit(3).toList()).isEmpty();
    }

    /**
     * The slow reference implementation ({@link BdiffReference}) is also compared directly with the reference answers. It compares all (lines x lines) pairs per region and
     * counts whether each candidate is popular by scanning the whole text, so reference cases where the product of the two line counts exceeds a limit are skipped (mostly large cases
     * that hit the 30000-line window and the popular-line limit; other tests already check those with Bdiff).
     */
    @Test
    void referenceImplementationAgreesWithOracleOnSmallCases() throws Exception {
        final long productLimit = 400_000L;
        int checked = 0;
        int skipped = 0;
        List<String> failures = new ArrayList<>();
        for (Map<String, Object> c : Vectors.jsonl("Bdiff", "cases.jsonl")) {
            byte[] a = ((String) c.get("a")).getBytes(StandardCharsets.ISO_8859_1);
            byte[] b = ((String) c.get("b")).getBytes(StandardCharsets.ISO_8859_1);
            if ((long) countLines(a) * countLines(b) > productLimit) {
                skipped++;
                continue;
            }
            checked++;
            List<int[]> want = new ArrayList<>();
            for (Object o : (List<?>) c.get("blocks")) {
                List<?> t = (List<?>) o;
                want.add(new int[] {((Number) t.get(0)).intValue(), ((Number) t.get(1)).intValue(),
                    ((Number) t.get(2)).intValue(), ((Number) t.get(3)).intValue()});
            }
            if (!same(want, BdiffReference.blocks(a, b))) {
                failures.add(String.valueOf(c.get("name")));
            }
        }
        System.out.println("BdiffReference vs oracle: checked " + checked + ", skipped " + skipped);
        assertThat(failures).isEmpty();
        assertThat(checked).isGreaterThan(300);
    }

    private static int countLines(byte[] t) {
        int n = 0;
        for (byte x : t) {
            if (x == '\n') {
                n++;
            }
        }
        return t.length > 0 && t[t.length - 1] != '\n' ? n + 1 : n;
    }

    @Test
    void examplesFromTheSpec() {
        assertThat(show(Bdiff.blocks(new byte[0], new byte[0]))).isEqualTo("[0,0,0,0]");
        assertThat(show(Bdiff.blocks("a".getBytes(), "a\n".getBytes()))).isEqualTo("[1,1,1,1]");
        assertThat(show(Bdiff.blocks("a\nb\n".getBytes(), new byte[0]))).isEqualTo("[2,2,0,0]");
        assertThat(show(Bdiff.blocks("a\nb\nc\n".getBytes(), "a\nx\nc\n".getBytes()))).isEqualTo("[0,1,0,1][2,3,2,3][3,3,3,3]");
    }

    @Test
    void neverThrowsAndStaysConsistentOnRandomInput() {
        Random r = new Random(7);
        for (int n = 0; n < 2000; n++) {
            byte[] a = random(r);
            byte[] b = random(r);
            List<int[]> bl = Bdiff.blocks(a, b);
            int[] last = bl.get(bl.size() - 1);
            assertThat(last[0]).isEqualTo(last[1]);
            assertThat(last[2]).isEqualTo(last[3]);
            int pa = 0;
            int pb = 0;
            for (int[] t : bl) {
                assertThat(t[0]).isGreaterThanOrEqualTo(pa);
                assertThat(t[2]).isGreaterThanOrEqualTo(pb);
                assertThat(t[1] - t[0]).isEqualTo(t[3] - t[2]);
                pa = t[1];
                pb = t[3];
            }
        }
    }

    private static byte[] random(Random r) {
        int lines = r.nextInt(30);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines; i++) {
            sb.append((char) ('a' + r.nextInt(4)));
            if (i < lines - 1 || r.nextBoolean()) {
                sb.append('\n');
            }
        }
        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static boolean same(List<int[]> x, List<int[]> y) {
        if (x.size() != y.size()) {
            return false;
        }
        for (int i = 0; i < x.size(); i++) {
            if (!Arrays.equals(x.get(i), y.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static String show(List<int[]> l) {
        StringBuilder sb = new StringBuilder();
        for (int[] t : l) {
            sb.append(Arrays.toString(t).replace(" ", ""));
        }
        return sb.toString();
    }
}
