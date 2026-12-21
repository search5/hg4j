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

/** The reference accept cases (deferred ones excluded): reads to the end like the receiving side, for both boundary inputs of the framing and valid files (spec 3.4, 3.5). */
class BundleAcceptVectorTest {
    @Test
    void acceptMatchesAllVectors() throws IOException {
        Map<String, Object> accept = S04Vectors.map("accept");
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Map.Entry<String, Object> e : new TreeMap<>(accept).entrySet()) {
            if (S04Vectors.held(e.getKey())) {
                continue;
            }
            total++;
            String want = (String) e.getValue();
            String got;
            try (InputStream in = S04Vectors.open(e.getKey())) {
                got = BundleAcceptor.accept(in, ExchangeLimits.defaults());
            }
            boolean ok;
            if (want.equals("err truncated") || want.equals("err format")) {
                String[] w = got.split(" ");
                ok = w.length >= 2 && w[0].equals("err") && (w[1].equals("truncated") || w[1].equals("format"));
            } else {
                ok = want.equals(got);
            }
            if (!ok) {
                failures.add(e.getKey() + " want " + want + " got " + got);
            }
        }
        System.out.println("S04 accept: " + (total - failures.size()) + " / " + total);
        assertThat(total).isEqualTo(93);
        assertThat(failures).isEmpty();
    }
}
