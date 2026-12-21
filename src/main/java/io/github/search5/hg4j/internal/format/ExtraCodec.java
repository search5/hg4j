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

import java.io.ByteArrayOutputStream;

/**
 * Escaping of changelog extra items. A backslash, newline, carriage return and NUL byte are written as the two-character
 * forms {@code \\}, {@code \n}, {@code \r} and {@code \0}. Stateless and thread safe.
 */
public final class ExtraCodec {
    private ExtraCodec() {}

    /**
     * Finds the colon that separates key and value in a stored item.
     *
     * @param item the stored (escaped) item
     * @return the index of the first {@code :}, or -1 when there is none
     * @implNote The first colon is taken whether or not it is preceded by a backslash, because the escaping never writes a
     *     colon.
     */
    public static int findUnescapedColon(byte[] item) {
        for (int i = 0; i < item.length; i++) {
            if (item[i] == ':') {
                return i;
            }
        }
        return -1;
    }

    /**
     * Replaces the two-character forms by the original bytes.
     *
     * @param text the escaped bytes
     * @return the unescaped bytes
     * @implNote Scans left to right in a single pass. An unknown escape and a trailing lone backslash are copied
     *     literally; use {@link #isWellFormed} to reject them.
     */
    public static byte[] decode(byte[] text) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(text.length);
        for (int i = 0; i < text.length; i++) {
            byte c = text[i];
            if (c == '\\' && i + 1 < text.length) {
                byte n = text[i + 1];
                int r = switch (n) {
                    case '\\' -> '\\';
                    case 'n' -> '\n';
                    case 'r' -> '\r';
                    case '0' -> 0;
                    default -> -1;
                };
                if (r >= 0) {
                    out.write(r);
                    i++;
                    continue;
                }
            }
            out.write(c);
        }
        return out.toByteArray();
    }

    /**
     * Tells whether the text has no unknown escape (a backslash followed by anything but {@code \}, {@code n}, {@code r}
     * or {@code 0}) and no lone backslash at the end.
     *
     * @param text the escaped bytes
     * @return {@code true} when every backslash starts a known two-character form
     * @apiNote Observed on Mercurial 7.2: it fails with an exception on {@code k:a\x} (an incomplete hexadecimal escape) and on
     *     a trailing {@code k:a\}, but it accepts other backslash forms: {@code \q} and {@code \8} stay as they are, and
     *     {@code \t}, {@code \x41} and {@code \101} are decoded as the Python string escapes they are. This check is stricter:
     *     it rejects every form except {@code \\}, {@code \n}, {@code \r} and {@code \0}; this is intended (the
     *     Python escape rules are a runtime by-product and are not followed). {@link #decode} copies them
     *     literally, and the reading side rejects them with this check.
     */
    public static boolean isWellFormed(byte[] text) {
        for (int i = 0; i < text.length; i++) {
            if (text[i] == '\\') {
                if (i + 1 >= text.length) {
                    return false;
                }
                byte n = text[++i];
                if (n != '\\' && n != 'n' && n != 'r' && n != '0') {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Escapes backslash, newline, carriage return and NUL as two-character forms.
     *
     * @param raw the unescaped bytes
     * @return the escaped bytes
     */
    public static byte[] encode(byte[] raw) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length + 8);
        for (byte c : raw) {
            switch (c) {
                case '\\' -> out.writeBytes(new byte[] {'\\', '\\'});
                case '\n' -> out.writeBytes(new byte[] {'\\', 'n'});
                case '\r' -> out.writeBytes(new byte[] {'\\', 'r'});
                case 0 -> out.writeBytes(new byte[] {'\\', '0'});
                default -> out.write(c);
            }
        }
        return out.toByteArray();
    }
}
