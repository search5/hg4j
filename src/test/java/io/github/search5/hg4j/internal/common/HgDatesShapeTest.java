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

/** T-3 accepted date shapes and whitespace handling (S16): strptime and {@code str.split} accidents in hg are deliberately not followed (corrected 2026-12-08). */
class HgDatesShapeTest {
    private static final Instant NOW = Instant.parse("2026-12-07T10:00:00Z");

    private static String parse(String text, String zone) {
        HgDates.Parsed p = HgDates.parse(text, ZoneId.of(zone), NOW);
        return p.unixSeconds() + " " + p.offsetSeconds();
    }

    private static void accepted(String text, String same) {
        for (String zone : new String[] {"UTC", "America/New_York"}) {
            assertThat(parse(text, zone)).as("%s %s", zone, text).isEqualTo(parse(same, zone));
        }
    }

    private static void rejected(String... texts) {
        for (String text : texts) {
            assertThatThrownBy(() -> parse(text, "UTC")).as(text).isInstanceOf(HgInputException.class)
                .hasMessageContaining("invalid date");
        }
    }

    @Test
    void 열두시간제_시각() {
        accepted("3:39pm", "15:39");
        accepted("1:18AM", "01:18");
        accepted("1:8aM", "01:08");
        accepted("12:00am", "00:00");
        accepted("12:30pm", "12:30");
        accepted("01:18:29Pm", "13:18:29");
        accepted("1:18:61pm", "13:18:61");
        accepted("2006-12-06 1:18pm", "2006-12-06 13:18");
        accepted("2006-12-06  1:18:29pm", "2006-12-06 13:18:29");
        accepted("Dec 6 1:18pm", "Dec 6 13:18");
        accepted("Dec 6 1:18:29pm", "Dec 6 13:18:29");
        accepted("Dec 6 1:18:29pm 2006", "Dec 6 13:18:29 2006");
        accepted("Wed Dec 6 1:18:29pm 2006", "Wed Dec 6 13:18:29 2006");
        accepted("1:18pm+09:00", "13:18+09:00");
        accepted("2006-12-06 1:18pm +0900", "2006-12-06 13:18 +0900");
        accepted("1:18pmUTC", "13:18 UTC");
    }

    @Test
    void 열두시간제를_받지_않는_모양() {
        rejected("1:18 pm", "1:18p", "1pm", "118pm", "0:18pm", "00:18am", "13:00am", "001:18am",
            "2006-12-06 118pm", "3:39pm 2006-12-06", "Dec 6 3:39pm 2006", "Wed Dec 6 1:18:29pm",
            "12/6 1:18pm", "12-6 1:18pm", "12/6/06 1:18pm");
    }

    @Test
    void 열두시간제는_24시간제와_같은_모양에서_받는다() {
        accepted("2006-12-06T1:18pm", "2006-12-06T13:18");
        accepted("Wed, 6 Dec 2006 1:18:29pm", "Wed, 6 Dec 2006 13:18:29");
        accepted("1:18pmZ", "13:18Z");
        accepted("Dec 6 1:18pmZ", "Dec 6 13:18Z");
    }

    @Test
    void 콜론_없는_시각은_두_자리씩이다() {
        accepted("2006-12-06 1318", "2006-12-06 13:18");
        accepted("2006-12-06T131829", "2006-12-06T13:18:29");
        rejected("2006-12-06 118", "2006-12-06 13182", "2006-12-06 1", "2006-12-06 2460");
    }

    @Test
    void 공백으로_채운_한_자리는_받지_않는다() {
        rejected("2006-12- 1", "2006-12-06T 1:18", "12- 6");
    }

    @Test
    void 월_일만_있는_모양() {
        accepted("12-6", "2026-12-06");
        accepted("12-06", "2026-12-06");
        accepted("1-31", "2026-01-31");
        accepted("12-6+0900", "2026-12-06 +0900");
        accepted("12-6 -0600", "2026-12-06 -0600");
        accepted("12-6Z", "2026-12-06Z");
        rejected("13-1", "0-6", "12-0", "1-32", "4-31", "012-6", "12-006", "12 - 6", "12-6 13:18", "12-6-06");
        assertThatThrownBy(() -> parse("12-6-2006", "UTC")).hasMessageContaining("impossible time zone offset: 72360");
    }

    @Test
    void 앞뒤에서_잘라_내는_것은_ASCII_공백_여섯_글자뿐이다() {
        accepted(" \t\n\013\f\r2006-12-06 \t\n\013\f\r", "2006-12-06");
        for (char c : new char[] {0x1c, 0x1f, 0x85, 0xa0, 0x1680, 0x2000, 0x2007, 0x2028, 0x202f, 0x205f, 0x3000}) {
            rejected(c + "2006-12-06", "2006-12-06" + c, c + "now", "1165411109 0" + c, "13:18" + c + "+0900",
                "13:18" + c + "UTC");
        }
    }

    @Test
    void 낱말_사이_공백은_ASCII_만이다() {
        for (char c : new char[] {0x1c, 0x1f, 0x85, 0xa0, 0x1680, 0x2000, 0x2007, 0x2028, 0x202f, 0x205f, 0x3000, 0x180e, 0x200b, 0xfeff}) {
            rejected("2006-12-06" + c + "13:18", "Dec" + c + "6");
        }
        accepted("Dec\t 6", "Dec 6");
    }

    @Test
    void 빈_글만_0_이고_공백만_있는_글은_거절한다() {
        assertThat(parse("", "America/New_York")).isEqualTo("0 0");
        rejected(" ", "\t", "   ");
    }

    @Test
    void 오류_글은_잘라_낸_글을_보인다() {
        assertThatThrownBy(() -> parse("  x \n", "UTC")).hasMessage("invalid date: 'x'");
        assertThatThrownBy(() -> parse("  2-30 ", "UTC")).hasMessage("invalid date: '2-30'");
    }

    @Test
    void 붙인_Z_는_시각_모양과_무관하게_받는다() {
        accepted("2006-12-06 1:18pmZ", "2006-12-06 13:18 UTC");
        accepted("2006-12-06 13:18Z", "2006-12-06 13:18 UTC");
        accepted("Dec 6 1:18:29pm 2006Z", "Dec 6 13:18:29 2006 UTC");
    }

    @Test
    void 숫자_둘은_공백_글자_하나로_나뉘고_각_수의_둘레에_다른_ASCII_공백이_있어도_된다() {
        for (String text : new String[] {"1 \t2", "1\t 2", "1 \n2", "1 \t\t2", "1 \013\f\r2"}) {
            accepted(text, "1 2");
        }
        accepted("1 \t+2", "1 2");
        rejected("1  2", "1\t2", "1 \t 2", "1 " + (char) 0x1c + "2", "1 " + (char) 0x3000 + "2");
    }
}
