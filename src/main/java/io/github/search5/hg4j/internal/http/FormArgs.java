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
package io.github.search5.hg4j.internal.http;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** Parses form-encoded argument text. Values are bytes; no character set conversion is done. */
public final class FormArgs {
    private FormArgs() {}

    /**
     * Parses {@code name=value} pairs.
     *
     * @param raw the encoded text
     * @return the values by name in order of appearance; a name is the bytes read as ISO-8859-1
     * @implNote Pieces are split at {@code &} and each at its first {@code =}. {@code +} is a space and {@code %XX} is that byte;
     *     a malformed {@code %} stays as a literal character. A piece without {@code =} has an empty value. Empty pieces and
     *     pieces with an empty name are skipped. When a name repeats, the first value wins.
     */
    public static Map<String, byte[]> parse(byte[] raw) {
        Map<String, byte[]> out = new LinkedHashMap<>();
        int start = 0;
        for (int i = 0; i <= raw.length; i++) {
            if (i < raw.length && raw[i] != '&') {
                continue;
            }
            int eq = -1;
            for (int j = start; j < i; j++) {
                if (raw[j] == '=') {
                    eq = j;
                    break;
                }
            }
            int nameEnd = eq < 0 ? i : eq;
            if (nameEnd > start) {
                String name = new String(decode(raw, start, nameEnd), StandardCharsets.ISO_8859_1);
                byte[] value = eq < 0 ? new byte[0] : decode(raw, eq + 1, i);
                out.putIfAbsent(name, value);
            }
            start = i + 1;
        }
        return out;
    }

    /** Converts text from the container (header or query) to bytes: ISO-8859-1 when every character fits in one byte, UTF-8 otherwise. */
    static byte[] bytesOf(String v) {
        for (int i = 0; i < v.length(); i++) {
            if (v.charAt(i) > 0xff) {
                return v.getBytes(StandardCharsets.UTF_8);
            }
        }
        return v.getBytes(StandardCharsets.ISO_8859_1);
    }

    /**
     * Decodes {@code +} and {@code %XX}.
     *
     * @param raw the encoded bytes
     * @return the decoded bytes; a malformed {@code %} is kept as a literal character
     */
    public static byte[] decode(byte[] raw) {
        return decode(raw, 0, raw.length);
    }

    static byte[] decode(byte[] raw, int from, int to) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(to - from);
        for (int i = from; i < to; i++) {
            byte c = raw[i];
            if (c == '+') {
                out.write(' ');
            } else if (c == '%' && i + 2 < to && hex(raw[i + 1]) >= 0 && hex(raw[i + 2]) >= 0) {
                out.write(hex(raw[i + 1]) << 4 | hex(raw[i + 2]));
                i += 2;
            } else {
                out.write(c);
            }
        }
        return out.toByteArray();
    }

    static int hex(int c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }
}
