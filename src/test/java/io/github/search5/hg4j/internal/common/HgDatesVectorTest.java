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

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import vectors.Json;

/** S16 section 7: the 70 reference {@code dates.offsets} cases and the 105 {@code dates.parse} cases with two numbers (T-1). */
class HgDatesVectorTest {
    private static final Pattern TWO_NUMBERS = Pattern.compile("-?\\d+ -?\\d+");

    @Test
    void 시간대_offset_70건은_UTC_서쪽이_양수다() throws Exception {
        List<Object> rows = Json.list(Json.map(S16Expected.map("dates")).get("offsets"));
        List<String> wrong = new ArrayList<>();
        for (Object o : rows) {
            Map<String, Object> c = Json.map(o);
            long epoch = Json.num(c.get("epoch"));
            int got = HgDates.offsetAt(ZoneId.of(Json.str(c.get("tz"))), epoch);
            if (got != Json.num(c.get("offset"))) {
                wrong.add(c.get("tz") + "@" + epoch + " 기대 " + c.get("offset") + " 실제 " + got);
            }
        }
        assertThat(rows).hasSize(70);
        assertThat(wrong).isEmpty();
    }

    @Test
    void 숫자_두_개짜리_날짜_105건은_범위_검사가_정답과_같다() throws Exception {
        List<Object> rows = Json.list(Json.map(S16Expected.map("dates")).get("parse"));
        int total = 0;
        List<String> wrong = new ArrayList<>();
        for (Object o : rows) {
            Map<String, Object> c = Json.map(o);
            String in = Json.str(c.get("in"));
            if (!TWO_NUMBERS.matcher(in).matches()) {
                continue;
            }
            total++;
            String[] p = in.split(" ");
            boolean ok;
            try {
                HgDates.checkStored(Long.parseLong(p[0]), Long.parseLong(p[1]));
                ok = true;
            } catch (IllegalArgumentException e) {
                ok = false;
            }
            if (ok != (c.get("result") != null)) {
                wrong.add(in + " 기대 " + (c.get("result") != null));
            }
        }
        assertThat(total).isEqualTo(105);
        assertThat(wrong).isEmpty();
    }

    @Test
    void 오류_글은_hg_와_같은_낱말을_쓴다() {
        assertThatThrownBy(() -> HgDates.checkStored(2147483648L, 0)).hasMessageContaining("date exceeds 32 bits: 2147483648");
        assertThatThrownBy(() -> HgDates.checkStored(5, 50400)).hasMessageContaining("impossible time zone offset: 50400");
        HgDates.checkStored(-2147483648L, -50400);
    }
}
