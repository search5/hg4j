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

/** R3b2-32: 한 줄 64 KiB 한도의 경계(줄바꿈은 한도에 들지 않는다), 한도를 넘은 줄 뒤의 줄 번호, 빈 줄의 번호. */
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
        // 64 KiB 에서 base64 길이가 4 의 배수가 되도록 맞춘다
        int fit = max - ((max - (NODE + " 0 ").length()) % 4);
        for (String eol : new String[] {"\n", "\r\n"}) {
            assertThat(parse(SigFileKind.HGSIGS, lineOf(fit) + eol)).as("한도 이하 " + eol.length()).extracting(SigLine::state)
                    .containsExactly(SigLine.State.OK);
        }
        // 한도의 정확히 한 바이트 위: 줄바꿈 종류와 상관없이 TOO_LONG
        for (String eol : new String[] {"\n", "\r\n"}) {
            assertThat(parse(SigFileKind.HGSIGS, lineOf(max + 1) + eol)).extracting(SigLine::state).containsExactly(SigLine.State.TOO_LONG);
        }
        // 한도 정확히(길이가 4 의 배수가 아니어도 한도 검사는 통과하고 base64 오류가 따로 난다)
        assertThat(parse(SigFileKind.HGSIGS, lineOf(max) + "\n")).extracting(SigLine::state).doesNotContain(SigLine.State.TOO_LONG);
        // 줄바꿈이 없는 마지막 줄도 같다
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
        // 줄 중간의 홀로 \\r 은 .hgsigs 에서는 줄을 가르고(hg 7.2 두 판 관찰) .hg/localsigs 에서는 가르지 않는다
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes((NODE + " 0 AAAA\rAAAA\n").getBytes(StandardCharsets.ISO_8859_1));
        assertThat(parse(SigFileKind.HGSIGS, o.toString(StandardCharsets.ISO_8859_1))).hasSize(2);
        assertThat(parse(SigFileKind.LOCALSIGS, o.toString(StandardCharsets.ISO_8859_1))).hasSize(1);
    }

    private static final class SigSizes {
        static final int TOO_BIG = SigLineParser.MAX_LINE + 5000;
    }
}
