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
package io.github.search5.hg4j.internal.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** The reference dump cases (deferred ones excluded): the canonical text of bundles made by both hg builds and of responses and requests taken from the wire records (S04 12.3). */
class BundleDumpVectorTest {
    @Test
    void dumpMatchesAllVectors() throws IOException {
        Map<String, Object> dump = S04Vectors.map("dump");
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Map.Entry<String, Object> e : new TreeMap<>(dump).entrySet()) {
            if (S04Vectors.held(e.getKey())) {
                continue;
            }
            total++;
            String want = (String) e.getValue();
            String got;
            try (InputStream in = S04Vectors.open(e.getKey())) {
                got = String.join("\n", BundleDumper.dump(in));
            } catch (Exception ex) {
                got = "err " + ex;
            }
            if (!want.equals(got)) {
                failures.add(e.getKey() + " " + firstDiff(want, got));
            }
        }
        System.out.println("S04 dump: " + (total - failures.size()) + " / " + total);
        // the spec says 191, but counted with the replayer's deferral rules (including tree) it is 199 - 10 = 189
        assertThat(total).isEqualTo(189);
        assertThat(failures).isEmpty();
    }

    static String firstDiff(String want, String got) {
        String[] a = want.split("\n");
        String[] b = got.split("\n");
        for (int i = 0; i < Math.min(a.length, b.length); i++) {
            if (!a[i].equals(b[i])) {
                int k = 0;
                while (k < a[i].length() && k < b[i].length() && a[i].charAt(k) == b[i].charAt(k)) {
                    k++;
                }
                int from = Math.max(0, k - 60);
                return "line " + (i + 1) + " col " + k + ": want ..." + a[i].substring(from, Math.min(a[i].length(), k + 100))
                        + " got ..." + b[i].substring(from, Math.min(b[i].length(), k + 100));
            }
        }
        return "length want " + a.length + " got " + b.length + (b.length > 0 ? " last " + cut(b[b.length - 1]) : "");
    }

    private static String cut(String s) {
        return s.length() > 160 ? s.substring(0, 160) : s;
    }
}
