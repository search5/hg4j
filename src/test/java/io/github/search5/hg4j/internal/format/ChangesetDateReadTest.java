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
 * S01 F-49 읽기 쪽(R3-03): 명세 S16 T-5 와 S15 V-13 의 규칙을 구현이 지키는지 확인한다. 시각이 수로 읽히면(소수, 지수 꼴, 음수,
 * 32비트 밖) 정수로 받고 범위를 검사하지 않으며, 시간대가 정수가 아니면 0, 정수이면 범위 밖이어도 그 값이다. 시각이 수가 아니거나
 * 시간대 칸이 없으면 해석할 수 없는 글이다. (이 읽기 규칙은 S01 F-49 의 "읽는 규칙 정리"에 올라 있다.)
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

    /** 정규식 없이 푸는 빠른 길(큰 훑기용)이 원래 규칙과 같은 값을 낸다. */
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

    /** 머리만 읽는 길은 같은 머리 필드와 같은 오류를 내고 파일 목록과 설명만 비운다. */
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

    /** 실제 hg 7.2 는 extra 의 모르는 이스케이프와 홀로 있는 끝 백슬래시에 예외로 죽는다(관찰 2026-12-04): 조용히 고치지 않고 거절한다. */
    @Test
    void extra_의_모르는_이스케이프와_끝의_홀로_있는_백슬래시는_거절한다() throws Exception {
        for (String bad : new String[] {"k:a\\x", "k:a\\", "k\\q:v"}) {
            assertThatThrownBy(() -> parse("1 0 " + bad)).as(bad).isInstanceOf(io.github.search5.hg4j.internal.error.RepoFormatException.class);
        }
        assertThat(parse("1 0 k:a\\\\b\\n\\r\\0").extra()).hasSize(1);
    }
}
