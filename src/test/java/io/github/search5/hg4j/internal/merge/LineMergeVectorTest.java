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
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.Vectors;

/** S13 section 8 line merge: the 2400 reference cases of {@code golden/lines.json.xz} (base, ours, theirs, result, conflict flag). The labels are Yours and Theirs. */
class LineMergeVectorTest {
    private static byte[] b64(Object o) {
        return Base64.getDecoder().decode((String) o);
    }

    @Test
    void all2400() throws Exception {
        List<?> rows = (List<?>) Vectors.json("S13", "golden/lines.json.xz");
        assertThat(rows).hasSize(2400);
        List<String> bad = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            List<?> r = (List<?>) rows.get(i);
            LineMerge.Result got = LineMerge.merge(b64(r.get(0)), b64(r.get(1)), b64(r.get(2)),
                    "Yours".getBytes(StandardCharsets.US_ASCII), "Theirs".getBytes(StandardCharsets.US_ASCII), false);
            boolean conflict = (Boolean) r.get(4);
            if (got.conflict() != conflict || !java.util.Arrays.equals(got.text(), b64(r.get(3)))) {
                bad.add("#" + i);
            }
        }
        assertThat(bad).as("틀린 건수 %d, 앞 10개", bad.size()).isEmpty();
    }
}
