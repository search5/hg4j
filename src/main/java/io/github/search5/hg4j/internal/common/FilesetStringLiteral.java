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

/**
 * Reader for one quoted string (single or double quotes) in a fileset expression.
 *
 * <p>Shared by {@code Filesets} ({@code set:} expressions) and the LFS {@code lfs.track} and {@code .hglfs} expressions. The
 * rules follow the parsed stage output of Mercurial 7.2's {@code hg debugfileset --show-stage parsed}.
 * <ul>
 *   <li>A lower-case {@code r} before the opening quote makes the string raw: a backslash and the next character are kept
 *       as they are (a backslash before a quote stays in the text and does not close the string). Any other prefix, such as
 *       {@code R}, {@code u}, {@code b}, {@code f}, {@code rb}, or {@code rr}, is a token error.
 *   <li>{@code \\ \' \" \a \b \f \n \r \t \v} give that character; a backslash followed by a line feed disappears; a
 *       backslash followed by one to three octal digits gives that value (truncated to 0xff); {@code \x} must be followed by
 *       exactly two hexadecimal digits, otherwise the error is {@code invalid \x escape}. Any other escape (a backslash
 *       followed by {@code u}, {@code U}, {@code N}, {@code X}, {@code 8}, or {@code z}, for example) keeps the backslash and
 *       the character.
 * </ul>
 */
public final class FilesetStringLiteral {
    private FilesetStringLiteral() {}

    /**
     * Result of reading a string.
     *
     * @param value the text of the string
     * @param end position after the closing quote, or -1 if the quote is missing
     */
    public record Result(String value, int end) {}

    /**
     * Reads the string that starts at the opening quote.
     *
     * @param src whole expression
     * @param open position of the opening quote
     * @param raw true if a lower-case {@code r} prefix was present
     * @return the text and the end position
     * @throws IllegalArgumentException if {@code \x} is not followed by two hexadecimal digits; the message is
     *     {@code invalid \x escape at position N} as in Mercurial, where N is the position of that backslash within the quotes
     */
    public static Result read(String src, int open, boolean raw) {
        char q = src.charAt(open);
        int n = src.length();
        int i = open + 1;
        StringBuilder b = new StringBuilder();
        while (i < n) {
            char d = src.charAt(i++);
            if (d == '\\' && i < n) {
                char e = src.charAt(i++);
                if (raw) {
                    b.append('\\').append(e);
                } else {
                    i = unescape(src, e, i, b, open + 1);
                }
            } else if (d == q) {
                return new Result(b.toString(), i);
            } else {
                b.append(d);
            }
        }
        return new Result(b.toString(), -1);
    }

    /** Decodes the escape whose backslash was just read: {@code e} is the character after it; appends the result to {@code b} and returns the new read position. */
    private static int unescape(String src, char e, int i, StringBuilder b, int start) {
        switch (e) {
            case 'n' -> b.append('\n');
            case 't' -> b.append('\t');
            case 'r' -> b.append('\r');
            case 'a' -> b.append('\u0007');
            case 'b' -> b.append('\b');
            case 'f' -> b.append('\f');
            case 'v' -> b.append('\u000b');
            case '\\', '\'', '"' -> b.append(e);
            case '\n' -> { }
            case 'x' -> {
                if (i + 2 <= src.length() && Character.digit(src.charAt(i), 16) >= 0 && Character.digit(src.charAt(i + 1), 16) >= 0
                        && src.charAt(i) < 128 && src.charAt(i + 1) < 128) {
                    b.append((char) Integer.parseInt(src.substring(i, i + 2), 16));
                    return i + 2;
                }
                throw new IllegalArgumentException("invalid \\x escape at position " + (i - 2 - start));
            }
            default -> {
                if (e >= '0' && e <= '7') {
                    int v = e - '0';
                    int len = 1;
                    while (len < 3 && i < src.length() && src.charAt(i) >= '0' && src.charAt(i) <= '7') {
                        v = v * 8 + (src.charAt(i++) - '0');
                        len++;
                    }
                    b.append((char) (v & 0xff));
                } else {
                    b.append('\\').append(e);
                }
            }
        }
        return i;
    }
}
