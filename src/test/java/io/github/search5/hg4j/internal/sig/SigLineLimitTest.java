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
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * R3b2-32: the boundary of the 64 KiB per-line limit (the line terminator does not count toward it), the line number of
 * lines after an over-limit line, and the numbering of empty lines.
 */
class SigLineLimitTest {
    private static final String NODE = "0123456789abcdef0123456789abcdef01234567";

    private static String lineOf(int bytes) {
        String head = NODE + " 0 ";
        return head + "A".repeat(bytes - head.length());
    }

    private static List<SigLine> parse(SigFileKind kind, String text) {
        List<SigLine> out = new ArrayList<>();
        SigLineParser p = new SigLineParser(kind, out::add);
        byte[] b = text.getBytes(StandardCharsets.ISO_8859_1);
        p.write(b, 0, b.length);
        p.finish();
        return out;
    }

    @Test
    void exactlyTheLimitIsAcceptedWithLfOrCrlfAndOneByteMoreIsNot() {
        int max = SigLineParser.MAX_LINE;
        // Pad so that the base64 length at 64 KiB is a multiple of 4.
        int fit = max - ((max - (NODE + " 0 ").length()) % 4);
        for (String eol : new String[] {"\n", "\r\n"}) {
            assertThat(parse(SigFileKind.HGSIGS, lineOf(fit) + eol)).as("한도 이하 " + eol.length()).extracting(SigLine::state)
                    .containsExactly(SigLine.State.OK);
        }
        // One byte above the limit is TOO_LONG, whatever the line terminator.
        for (String eol : new String[] {"\n", "\r\n"}) {
            assertThat(parse(SigFileKind.HGSIGS, lineOf(max + 1) + eol)).extracting(SigLine::state).containsExactly(SigLine.State.TOO_LONG);
        }
        // Exactly at the limit passes the limit check even when the length is not a multiple of 4; a separate base64
        // error is reported instead.
        assertThat(parse(SigFileKind.HGSIGS, lineOf(max) + "\n")).extracting(SigLine::state).doesNotContain(SigLine.State.TOO_LONG);
        // The same holds for a last line without a terminator.
        assertThat(parse(SigFileKind.HGSIGS, lineOf(max + 1))).extracting(SigLine::state).containsExactly(SigLine.State.TOO_LONG);
    }

    @Test
    void lineNumbersCountTheOverlongLineAndHgsigsSkipsBlankLinesWhileLocalsigsCountsThem() {
        String good = lineOf(100 - (100 - (NODE + " 0 ").length()) % 4) + "\n";
        String huge = lineOf(SigSizes.TOO_BIG) + "\n";
        List<SigLine> h = parse(SigFileKind.HGSIGS, good + huge + "\n\n" + good);
        assertThat(h).extracting(SigLine::line).containsExactly(1, 2, 3);
        assertThat(h).extracting(SigLine::state).containsExactly(SigLine.State.OK, SigLine.State.TOO_LONG, SigLine.State.OK);
        List<SigLine> l = parse(SigFileKind.LOCALSIGS, good + huge + "\n\n" + good);
        assertThat(l).extracting(SigLine::line).containsExactly(1, 2, 5);
        // A lone \r inside a line splits the line in {@code .hgsigs} (observed on two hg 7.2 builds) but not in {@code
        // .hg/localsigs}.
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes((NODE + " 0 AAAA\rAAAA\n").getBytes(StandardCharsets.ISO_8859_1));
        assertThat(parse(SigFileKind.HGSIGS, o.toString(StandardCharsets.ISO_8859_1))).hasSize(2);
        assertThat(parse(SigFileKind.LOCALSIGS, o.toString(StandardCharsets.ISO_8859_1))).hasSize(1);
    }

    private static final class SigSizes {
        static final int TOO_BIG = SigLineParser.MAX_LINE + 5000;
    }
}
