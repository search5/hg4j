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
package io.github.search5.hg4j.internal.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** S16 M-14: boundaries of the regex limits (pattern 65536 characters, nesting depth 256, backtracking 1e8). Exceeding one is rejected with a clean error. */
class S16RegexLimitTest {
    @Test
    void S16_M_14_패턴_길이_65536_은_받고_65537_은_자원_오류() {
        assertThat(PyRegex.compile("a".repeat(65536))).isNotNull();
        assertThatThrownBy(() -> PyRegex.compile("a".repeat(65537))).isInstanceOfSatisfying(HgInputException.class,
                e -> assertThat(e.kind()).isEqualTo(HgInputException.Kind.RESOURCE));
    }

    private static String nested(int depth) {
        return "(?:".repeat(depth) + "a" + ")".repeat(depth);
    }

    @Test
    void S16_M_14_겹침_깊이_200_은_받고_넘는_깊이는_예외_없이_HgInputException() {
        assertThat(PyRegex.compile(nested(200))).isNotNull(); // observed in hg: 200 levels are accepted
        assertThatThrownBy(() -> PyRegex.compile(nested(300))).isInstanceOf(HgInputException.class);
        assertThatThrownBy(() -> PyRegex.compile(nested(500))).isInstanceOf(HgInputException.class);
    }

    @Test
    void S16_M_14_겹침_한도_256_의_경계는_한_칸_안쪽에서_바뀐다() {
        int lastOk = 0;
        for (int d = 250; d <= 260; d++) {
            try {
                PyRegex.compile(nested(d));
                lastOk = d;
            } catch (HgInputException e) {
                break;
            }
        }
        // spec: nesting deeper than 256 is rejected; 255 or 256 levels are accepted depending on whether the outer alternation level is counted
        assertThat(lastOk).isBetween(255, 256);
    }

    @Test
    void S16_M_14_역추적_단계_한도의_기본값은_1억() {
        assertThat(PyRegex.DEFAULT_STEP_LIMIT).isEqualTo(100_000_000L);
    }
}
