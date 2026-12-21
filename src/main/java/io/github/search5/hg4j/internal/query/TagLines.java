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
package io.github.search5.hg4j.internal.query;

import io.github.search5.hg4j.internal.common.Whitespace;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/** Line parser for {@code .hgtags} and {@code .hg/localtags}. */
public final class TagLines {
    private TagLines() {}

    /**
     * One tag line.
     *
     * @param node decoded node bytes (an even-length hex string; empty if the line starts with a space)
     * @param name tag name bytes with surrounding whitespace trimmed
     */
    public record Line(byte[] node, byte[] name) {}

    /**
     * Parses tag lines.
     *
     * @param text file content
     * @return the lines in file order; empty lines and lines that cannot be parsed are skipped
     * @implNote Lines end at {@code \n}, {@code \r\n} or a lone {@code \r}. A line is skipped when it has no space or when the
     *     text before the first space is not an even-length hex string. The node is not required to be 20 bytes here.
     */
    public static List<Line> parse(byte[] text) {
        List<Line> out = new ArrayList<>();
        int start = 0;
        int n = text.length;
        for (int i = 0; i <= n; i++) {
            if (i == n || text[i] == '\n' || text[i] == '\r') {
                if (i > start) {
                    line(text, start, i, out);
                }
                if (i < n && text[i] == '\r' && i + 1 < n && text[i + 1] == '\n') {
                    i++;
                }
                start = i + 1;
            }
        }
        return out;
    }

    private static void line(byte[] text, int start, int end, List<Line> out) {
        int sp = start;
        while (sp < end && text[sp] != ' ') {
            sp++;
        }
        if (sp >= end) {
            return; // no space in the line
        }
        int len = sp - start;
        if ((len & 1) != 0) {
            return;
        }
        for (int i = start; i < sp; i++) {
            if (!HexFormat.isHexDigit((char) (text[i] & 0xff))) {
                return;
            }
        }
        byte[] node = HexFormat.of().parseHex(new String(text, start, len, java.nio.charset.StandardCharsets.ISO_8859_1));
        byte[] name = Whitespace.trim(Arrays.copyOfRange(text, sp + 1, end));
        out.add(new Line(node, name));
    }
}
