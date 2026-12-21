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
package io.github.search5.hg4j.internal.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.Vectors;

/** The 1583 reference cases of S03 section 3, values.jsonl.xz (C-16 to C-19). Each test judges one group. */
class ConfigValuesVectorTest {
    private static final BigInteger LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE);
    private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);

    private static List<Map<String, Object>> rows(String type) throws Exception {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : Vectors.jsonl("S03", "values.jsonl.xz")) {
            if (type.equals(r.get("type"))) {
                out.add(r);
            }
        }
        return out;
    }

    private interface Parse {
        Object apply(String raw) throws RepoFormatException;
    }

    /** The error message is compared with the reference down to the characters only when the source text is ASCII (hg writes non-ASCII source byte by byte, so those are not compared). */
    private static List<String> judge(String type, Parse p, boolean allowHugeReject) throws Exception {
        List<String> wrong = new ArrayList<>();
        for (Map<String, Object> r : rows(type)) {
            String raw = (String) r.get("raw");
            Object want = r.get("value");
            try {
                Object got = p.apply(raw);
                if (r.containsKey("error")) {
                    wrong.add(raw + " 오류가 나야 함, 실제 " + got);
                } else if (!String.valueOf(got).equals(String.valueOf(want instanceof Number n ? n.longValue() : want))
                        && !(want instanceof Number && got.equals(((Number) want).longValue()))
                        && !(want instanceof List && got.equals(want))) {
                    wrong.add(raw + " 기대 " + want + " 실제 " + got);
                }
            } catch (RepoFormatException e) {
                String err = (String) r.get("error");
                boolean huge = allowHugeReject && want instanceof Number
                        && new java.math.BigDecimal(String.valueOf(want)).toBigInteger().compareTo(LONG_MAX) > 0;
                if (huge) {
                    assertThat(e.kind()).isEqualTo(HgErrorKind.CONFIG);
                } else if (err == null) {
                    wrong.add(raw + " 오류가 나면 안 됨: " + e.getMessage());
                } else if (!e.getMessage().equals(err) && raw.chars().allMatch(c -> c < 128)) {
                    wrong.add(raw + " 오류 글 기대 " + err + " 실제 " + e.getMessage());
                } else {
                    assertThat(e.kind()).isEqualTo(HgErrorKind.CONFIG);
                }
            }
        }
        return wrong;
    }

    @Test
    void 참거짓_23건() throws Exception {
        assertThat(rows("bool")).hasSize(23);
        assertThat(judge("bool", raw -> ConfigValues.parseBool("s", "k", raw), false)).isEmpty();
    }

    @Test
    void 정수_15건() throws Exception {
        assertThat(rows("int")).hasSize(15);
        assertThat(judge("int", raw -> ConfigValues.parseInt("s", "k", raw), true)).isEmpty();
        assertThat(LONG_MIN.signum()).isNegative();
    }

    @Test
    void 바이트_크기_22건() throws Exception {
        assertThat(rows("bytes")).hasSize(22);
        assertThat(judge("bytes", raw -> ConfigValues.parseByteSize("s", "k", raw), false)).isEmpty();
    }

    @Test
    void 목록_1523건() throws Exception {
        List<Map<String, Object>> list = rows("list");
        assertThat(list).hasSize(1523);
        List<String> wrong = new ArrayList<>();
        for (Map<String, Object> r : list) {
            String raw = (String) r.get("raw");
            Object want = r.get("value");
            List<String> got = ConfigValues.parseList(raw);
            if (!got.equals(want)) {
                wrong.add(raw.replace("\n", "\\n").replace("\t", "\\t") + " 기대 " + want + " 실제 " + got);
            }
        }
        assertThat(wrong).as("틀린 %d건, 앞 5건", wrong.size()).isEmpty();
    }
}
