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

/** Implementation tests for S12 F-2 to F-10, R-11(2), R-11(5) and R-12. */
class SigLineParserTest {
    private static final String N = "0123456789abcdef0123456789abcdef01234567";
    // base64 of the three signature bytes 0x01 0x02 0x03.
    private static final String B64 = "AQID";

    static List<SigLine> parse(String text, SigFileKind kind) throws Exception {
        return parse(text.getBytes(StandardCharsets.ISO_8859_1), kind);
    }

    static List<SigLine> parse(byte[] text, SigFileKind kind) throws Exception {
        List<SigLine> out = new ArrayList<>();
        SigLineParser p = new SigLineParser(kind, out::add);
        // Feed the input in deliberately small pieces; the result must not depend on where the chunk boundaries fall.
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
        // Observed on real hg 7.2 and Rust 7.2.4 (recording of S12ReadLineBreaksHgTest): in {@code .hgsigs}, \n, \r\n
        // and a lone \r end a line, while in {@code .hg/localsigs} only \n does.
        String two = N + " 0 " + B64 + "\r" + N.replace('0', 'f') + " 0 " + B64 + "\r";
        List<SigLine> h = parse(two, SigFileKind.HGSIGS);
        assertThat(h).hasSize(2);
        assertThat(h).allSatisfy(x -> assertThat(x.state()).isEqualTo(State.OK));
        assertThat(h.get(1).line()).isEqualTo(2);
        assertThat(parse(two, SigFileKind.LOCALSIGS)).hasSize(1);
        // \r\r\n is two line ends (one empty line) that does not advance the line number, and \n\r is also two line
        // ends.
        assertThat(parse(N + " 0 " + B64 + "\r\r\n" + N + " 0 " + B64 + "\n", SigFileKind.HGSIGS)).extracting(SigLine::line).containsExactly(1, 2);
        assertThat(parse(N + " 0 " + B64 + "\n\r" + N + " 0 " + B64 + "\n", SigFileKind.HGSIGS)).extracting(SigLine::line).containsExactly(1, 2);
        // A lone \r inside a line splits it in two at that point: if the first piece has too few fields it is a bad
        // line (hg dies here, an intentional difference noted as S12 D-4).
        List<SigLine> cut = parse(N + " 0 AQ\rID\n", SigFileKind.HGSIGS);
        assertThat(cut).extracting(SigLine::state).containsExactly(State.BAD_BASE64, State.TOO_FEW_FIELDS);
    }

    @Test
    void base64IgnoresNonAlphabetCharacters() throws Exception {
        SigLine s = parse(N + " 0 AQ\rID\t\n", SigFileKind.LOCALSIGS).get(0); // a lone \r ends a line in .hgsigs (see loneCarriageReturnEndsALineInHgsigsButNotInLocalsigs above)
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
        assertThat(l).extracting(SigLine::line).containsExactly(1, 2); // an empty line does not advance the line number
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
        // A line is well formed even if the decoded bytes are not a signature; judging that is left to the verdict
        // step.
        SigLine s = parse(N + " 0 bm90IGEgc2lnbmF0dXJl\n", SigFileKind.HGSIGS).get(0);
        assertThat(s.state()).isEqualTo(State.OK);
        assertThat(new String(s.signature(), StandardCharsets.US_ASCII)).isEqualTo("not a signature");
    }
}
