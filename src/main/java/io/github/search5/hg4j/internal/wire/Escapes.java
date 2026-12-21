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
package io.github.search5.hg4j.internal.wire;

import java.io.ByteArrayOutputStream;

/**
 * The escaping used inside {@code batch} requests and responses: {@code :} becomes {@code :c}, {@code ,} becomes {@code :o},
 * {@code ;} becomes {@code :s}, and {@code =} becomes {@code :e}, so that the separators of the batch syntax never occur in values.
 */
final class Escapes {
    private Escapes() {}

    /** Escapes the four special bytes of {@code in}. */
    static byte[] escape(byte[] in) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length + 8);
        for (byte b : in) {
            switch (b) {
                case ':' -> out.writeBytes(new byte[] {':', 'c'});
                case ',' -> out.writeBytes(new byte[] {':', 'o'});
                case ';' -> out.writeBytes(new byte[] {':', 's'});
                case '=' -> out.writeBytes(new byte[] {':', 'e'});
                default -> out.write(b);
            }
        }
        return out.toByteArray();
    }

    /**
     * Reverses {@link #escape}.
     *
     * @implNote The sequences are replaced in the order {@code :e}, {@code :s}, {@code :o}, {@code :c}, with {@code :c} last so
     *     that a decoded colon can never combine with the following character into a new escape sequence.
     */
    static byte[] unescape(byte[] in) {
        byte[] cur = in;
        for (char c : new char[] {'e', 's', 'o', 'c'}) {
            byte to = switch (c) {
                case 'e' -> '=';
                case 's' -> ';';
                case 'o' -> ',';
                default -> ':';
            };
            ByteArrayOutputStream out = new ByteArrayOutputStream(cur.length);
            for (int i = 0; i < cur.length; i++) {
                if (cur[i] == ':' && i + 1 < cur.length && cur[i + 1] == c) {
                    out.write(to);
                    i++;
                } else {
                    out.write(cur[i]);
                }
            }
            cur = out.toByteArray();
        }
        return cur;
    }
}
