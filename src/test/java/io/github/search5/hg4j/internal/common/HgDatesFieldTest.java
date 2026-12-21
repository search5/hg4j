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

import java.time.Instant;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;

/** T-3 date field parsing: a space-padded single digit and a run-together time read one digit at a time are rejected, because they are strptime accidents (corrected 2026-12-08). */
class HgDatesFieldTest {
    private static final Instant NOW = Instant.ofEpochSecond(1796290495L);

    private static long seconds(String text) {
        return HgDates.parse(text, ZoneId.of("UTC"), NOW).unixSeconds();
    }

    private static void rejected(String text) {
        assertThatThrownBy(() -> seconds(text)).isInstanceOf(HgInputException.class).hasMessageContaining("invalid date");
    }

    @Test
    void 일_칸은_공백으로_채운_한_자리를_받지_않는다() {
        for (String text : new String[] {"2006-12- 1", "12/ 1/2006", "2006-12- 1 13:18:29", "2006-12- 10", "12/  1"}) {
            rejected(text);
        }
    }

    @Test
    void 시_칸도_공백으로_채운_한_자리를_받지_않는다() {
        for (String text : new String[] {"2006-12-06T 0:18", "2006-12-06T 1:2:3", "2006-12-06T 1318", "2006-12-06T 13:18"}) {
            rejected(text);
        }
    }

    @Test
    void 월_분_초_두_자리_연도_칸은_앞_공백을_받지_않는다() {
        for (String text : new String[] {"2006- 1-06", "2006-12-06 13: 1", "2006-12-06 13:18: 1", "12/6/ 6", "Dec 6  6"}) {
            rejected(text);
        }
    }

    @Test
    void 붙여_쓴_시각은_두_자리씩이다() {
        assertThat(seconds("2006-12-06 1318")).isEqualTo(seconds("2006-12-06 13:18"));
        rejected("2006-12-06 249");
        rejected("2006-12-06 960");
    }
}
