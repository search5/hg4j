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
package io.github.search5.hg4j.internal.sig;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.model.SigFileKind;
import io.github.search5.hg4j.model.SigLine;
import io.github.search5.hg4j.model.SigLine.State;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** S12 F-2~F-10, R-11(2), R-11(5), R-12 의 구현 시험 항목. */
class SigLineParserTest {
    private static final String N = "0123456789abcdef0123456789abcdef01234567";
    // 서명 바이트 3개(0x01 0x02 0x03)의 base64
    private static final String B64 = "AQID";

    static List<SigLine> parse(String text, SigFileKind kind) throws Exception {
        return parse(text.getBytes(StandardCharsets.ISO_8859_1), kind);
    }

    static List<SigLine> parse(byte[] text, SigFileKind kind) throws Exception {
        List<SigLine> out = new ArrayList<>();
        SigLineParser p = new SigLineParser(kind, out::add);
        // 일부러 쪼개서 넣는다: 경계에 상관없이 같은 결과여야 한다
        int step = 7;
        for (int i = 0; i < text.length; i += step) {
            p.write(text, i, Math.min(step, text.length - i));
        }
        p.finish();
        return out;
    }

    @Test
    void goodLineHasSigningTextAndBytes() throws Exception {
        List<SigLine> l = parse(N + " 0 " + B64 + "\n", SigFileKind.HGSIGS);
        assertThat(l).hasSize(1);
        SigLine s = l.get(0);
        assertThat(s.state()).isEqualTo(State.OK);
        assertThat(s.line()).isEqualTo(1);
        assertThat(s.nodeField()).isEqualTo(N);
        assertThat(s.versionField()).isEqualTo("0");
        assertThat(s.signature()).containsExactly(1, 2, 3);
        assertThat(s.signingText()).isEqualTo((N + "\n").getBytes(StandardCharsets.US_ASCII)).hasSize(41);
    }

    @Test
    void signingTextIsLowercaseEvenWhenNodeFieldIsUppercase() throws Exception {
        SigLine s = parse(N.toUpperCase() + " 0 " + B64 + "\n", SigFileKind.HGSIGS).get(0);
        assertThat(s.nodeField()).isEqualTo(N.toUpperCase());
        assertThat(s.signingText()).isEqualTo((N + "\n").getBytes(StandardCharsets.US_ASCII));
    }

    @Test
    void badLinesAreMarkedAndOthersContinue() throws Exception {
        String text = N + " 0 " + B64 + "\n"
                + "tip 0 " + B64 + "\n"
                + N + " 0\n"
                + "onlyonefield\n"
                + N + " 1 " + B64 + "\n"
                + N + "  0 " + B64 + "\n"
                + N + " 0 AQI\n"
                + N + " 0 \n"
                + N + " 0 " + B64 + "\n";
        List<SigLine> l = parse(text, SigFileKind.HGSIGS);
        assertThat(l).extracting(SigLine::state).containsExactly(State.OK, State.BAD_NODE_FIELD, State.TOO_FEW_FIELDS,
                State.TOO_FEW_FIELDS, State.UNKNOWN_VERSION, State.UNKNOWN_VERSION, State.BAD_BASE64, State.EMPTY_SIGNATURE,
                State.OK);
        assertThat(l).extracting(SigLine::line).containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9);
        assertThat(l.get(1).signingText()).isNull();
        assertThat(l.get(4).signingText()).isNotNull();
    }

    @Test
    void loneCarriageReturnEndsALineInHgsigsButNotInLocalsigs() throws Exception {
        // 실제 hg 7.2 와 Rust 7.2.4 관찰(S12ReadLineBreaksHgTest 의 녹화): .hgsigs 는 \n, \r\n, 단독 \r 이 줄 끝이고 .hg/localsigs 는 \n 만
        String two = N + " 0 " + B64 + "\r" + N.replace('0', 'f') + " 0 " + B64 + "\r";
        List<SigLine> h = parse(two, SigFileKind.HGSIGS);
        assertThat(h).hasSize(2);
        assertThat(h).allSatisfy(x -> assertThat(x.state()).isEqualTo(State.OK));
        assertThat(h.get(1).line()).isEqualTo(2);
        assertThat(parse(two, SigFileKind.LOCALSIGS)).hasSize(1);
        // \r\r\n 은 줄 끝 둘(빈 줄 하나)이고 번호에 세지 않으며, \n\r 도 줄 끝 둘이다
        assertThat(parse(N + " 0 " + B64 + "\r\r\n" + N + " 0 " + B64 + "\n", SigFileKind.HGSIGS)).extracting(SigLine::line).containsExactly(1, 2);
        assertThat(parse(N + " 0 " + B64 + "\n\r" + N + " 0 " + B64 + "\n", SigFileKind.HGSIGS)).extracting(SigLine::line).containsExactly(1, 2);
        // 줄 안의 단독 \r 은 그 자리에서 줄을 둘로 나눈다: 앞조각의 칸이 모자라면 잘못된 줄이다(hg 는 이때 죽는다: S12 D-4 의 의도적 차이)
        List<SigLine> cut = parse(N + " 0 AQ\rID\n", SigFileKind.HGSIGS);
        assertThat(cut).extracting(SigLine::state).containsExactly(State.BAD_BASE64, State.TOO_FEW_FIELDS);
    }

    @Test
    void base64IgnoresNonAlphabetCharacters() throws Exception {
        SigLine s = parse(N + " 0 AQ\rID\t\n", SigFileKind.LOCALSIGS).get(0); // 단독 \r 은 .hgsigs 에서는 줄 끝이다(위 loneCarriageReturnEndsALineInHgsigsButNotInLocalsigs 시험)
        assertThat(s.state()).isEqualTo(State.OK);
        assertThat(s.signature()).containsExactly(1, 2, 3);
        SigLine pad = parse(N + " 0 AQ==\n", SigFileKind.HGSIGS).get(0);
        assertThat(pad.signature()).containsExactly(1);
        assertThat(parse(N + " 0 AQ=\n", SigFileKind.HGSIGS).get(0).state()).isEqualTo(State.BAD_BASE64);
    }

    @Test
    void hgsigsCrlfBlankLinesAndNoFinalNewline() throws Exception {
        String text = N + " 0 " + B64 + "\r\n\r\n\n" + N + " 0 " + B64;
        List<SigLine> l = parse(text, SigFileKind.HGSIGS);
        assertThat(l).hasSize(2);
        assertThat(l).extracting(SigLine::line).containsExactly(1, 2); // 빈 줄은 번호에 세지 않는다
        assertThat(l).extracting(SigLine::state).containsOnly(State.OK);
        assertThat(l.get(0).signature()).containsExactly(1, 2, 3);
    }

    @Test
    void localsigsCountsBlankLinesAndIgnoresTrailingCr() throws Exception {
        String text = N + " 0 " + B64 + "\r\n\n" + N + " 0 " + B64 + "\n";
        List<SigLine> l = parse(text, SigFileKind.LOCALSIGS);
        assertThat(l).extracting(SigLine::line).containsExactly(1, 3);
        assertThat(l.get(0).signature()).containsExactly(1, 2, 3);
        assertThat(l.get(0).state()).isEqualTo(State.OK);
    }

    @Test
    void tooLongLineIsOnlyThatLine() throws Exception {
        byte[] head = (N + " 0 ").getBytes(StandardCharsets.US_ASCII);
        byte[] big = new byte[SigLineParser.MAX_LINE + 10];
        Arrays.fill(big, (byte) 'A');
        byte[] good = (N + " 0 " + B64 + "\n").getBytes(StandardCharsets.US_ASCII);
        byte[] all = new byte[good.length + head.length + big.length + 1 + good.length];
        int p = 0;
        for (byte[] part : new byte[][] {good, head, big, {'\n'}, good}) {
            System.arraycopy(part, 0, all, p, part.length);
            p += part.length;
        }
        List<SigLine> l = parse(all, SigFileKind.HGSIGS);
        assertThat(l).extracting(SigLine::state).containsExactly(State.OK, State.TOO_LONG, State.OK);
        assertThat(l.get(1).line()).isEqualTo(2);
    }

    @Test
    void lineExactlyAtTheLimitIsAccepted() throws Exception {
        int prefix = (N + " 0 ").length();
        StringBuilder sb = new StringBuilder(N).append(" 0 ");
        while (sb.length() < SigLineParser.MAX_LINE) {
            sb.append("AAAA");
        }
        sb.setLength(SigLineParser.MAX_LINE - (SigLineParser.MAX_LINE - prefix) % 4);
        assertThat(parse(sb.toString() + "\n", SigFileKind.HGSIGS).get(0).state()).isEqualTo(State.OK);
    }

    @Test
    void emptyInputGivesNothing() throws Exception {
        assertThat(parse("", SigFileKind.HGSIGS)).isEmpty();
        assertThat(parse("", SigFileKind.LOCALSIGS)).isEmpty();
    }

    @Test
    void garbageWithDecodableBase64IsAnOkLine() throws Exception {
        // 풀린 바이트가 서명이 아니어도 줄은 정상이다(판단은 판정의 몫)
        SigLine s = parse(N + " 0 bm90IGEgc2lnbmF0dXJl\n", SigFileKind.HGSIGS).get(0);
        assertThat(s.state()).isEqualTo(State.OK);
        assertThat(new String(s.signature(), StandardCharsets.US_ASCII)).isEqualTo("not a signature");
    }
}
