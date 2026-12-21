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
package io.github.search5.hg4j.internal.format;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * S01 F-49 read side (R3-03): verifies that the implementation follows the rules of spec S16 T-5 and S15 V-13. If the timestamp parses as a number (fractional, exponent form, negative,
 * outside 32 bits) it is accepted as an integer without a range check; a time zone that is not an integer reads as 0, and an integer time zone is kept even if out of range. A timestamp that is not a number, or a missing
 * time zone field, makes the text unparseable. (These read rules are part of the S01 F-49 reading rules.)
 */
class ChangesetDateReadTest {
    private static ChangesetData parse(String date) throws IOException {
        String text = "0".repeat(40) + "\nuser <u@e>\n" + date + "\nf\n\nmsg";
        return ChangesetCodec.parse(text.getBytes(StandardCharsets.ISO_8859_1));
    }

    @Test
    void 수로_읽히는_시각은_범위를_검사하지_않고_받는다() throws Exception {
        assertThat(parse("12.0 0").time()).isEqualTo(12);
        assertThat(parse("1e3 0").time()).isEqualTo(1000);
        assertThat(parse("-5 0").time()).isEqualTo(-5);
        assertThat(parse("99999999999 0").time()).isEqualTo(99999999999L);
        assertThat(parse("-99999999999 0").time()).isEqualTo(-99999999999L);
    }

    /** The fast path that parses without a regular expression (used for large scans) gives the same values as the original rules. */
    @Test
    void 정수_꼴_시각의_빠른_길은_원래_규칙과_같다() throws Exception {
        assertThat(parse("0 0").time()).isZero();
        assertThat(parse("-0 0").time()).isZero();
        assertThat(parse("+5 0").time()).isEqualTo(5);
        assertThat(parse("999999999999999999 0").time()).isEqualTo(999999999999999999L);
        assertThat(parse("-999999999999999999 0").time()).isEqualTo(-999999999999999999L);
        assertThat(parse("1234567890 0").time()).isEqualTo(1234567890L);
        for (String bad : new String[] {"- 0", "1-2 0", "12a 0", "9999999999999999999 0"}) {
            assertThatThrownBy(() -> parse(bad)).as(bad).isInstanceOf(IOException.class);
        }
    }

    /** Reading only the header yields the same header fields and the same errors as a full read, and leaves just the file list and the description empty. */
    @Test
    void 머리만_읽으면_extra_는_같고_파일과_설명은_비어_있다() throws Exception {
        byte[] text = ("0".repeat(40) + "\nuser <u@e>\n5 0 branch:b\0close:1\nf1\nf2\n\nmessage\nmore").getBytes(StandardCharsets.ISO_8859_1);
        ChangesetData full = ChangesetCodec.parse(text);
        ChangesetData head = ChangesetCodec.parseHead(text);
        assertThat(head.extra()).hasSize(2).hasSameSizeAs(full.extra());
        for (int i = 0; i < 2; i++) {
            assertThat(head.extra().get(i).key()).isEqualTo(full.extra().get(i).key());
            assertThat(head.extra().get(i).value()).isEqualTo(full.extra().get(i).value());
        }
        assertThat(head.time()).isEqualTo(full.time());
        assertThat(head.manifest()).isEqualTo(full.manifest());
        assertThat(full.files()).hasSize(2);
        assertThat(head.files()).isEmpty();
        assertThat(head.description()).isEmpty();
        assertThatThrownBy(() -> ChangesetCodec.parseHead("short\n".getBytes(StandardCharsets.ISO_8859_1))).isInstanceOf(IOException.class);
    }

    @Test
    void 시간대는_정수가_아니면_0_정수이면_범위_밖이어도_그_값이다() throws Exception {
        assertThat(parse("1 abc").tz()).isZero();
        assertThat(parse("1 1.5").tz()).isZero();
        assertThat(parse("1 99999999").tz()).isEqualTo(99999999);
        assertThat(parse("1 -99999999").tz()).isEqualTo(-99999999);
    }

    @Test
    void 시각이_수가_아니거나_시간대_칸이_없으면_해석할_수_없는_글이다() {
        for (String bad : new String[] {"zz 0", "nan 0", "inf 0", "NaN 0", "Infinity 0", "1", ""}) {
            assertThatThrownBy(() -> parse(bad)).as(bad).isInstanceOf(IOException.class);
        }
    }

    /** A real hg 7.2 crashes with an exception on an unknown escape in {@code extra} and on a lone trailing backslash; this library does not silently repair such text but rejects it. */
    @Test
    void extra_의_모르는_이스케이프와_끝의_홀로_있는_백슬래시는_거절한다() throws Exception {
        for (String bad : new String[] {"k:a\\x", "k:a\\", "k\\q:v"}) {
            assertThatThrownBy(() -> parse("1 0 " + bad)).as(bad).isInstanceOf(io.github.search5.hg4j.internal.error.RepoFormatException.class);
        }
        assertThat(parse("1 0 k:a\\\\b\\n\\r\\0").extra()).hasSize(1);
    }
}
