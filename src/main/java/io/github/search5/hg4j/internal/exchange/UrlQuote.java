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
package io.github.search5.hg4j.internal.exchange;

import java.io.ByteArrayOutputStream;

/**
 * Percent quoting of bytes.
 *
 * <p>Works on bytes (callers may pass ISO-8859-1 text, one char per byte). Letters, digits, {@code _.-~} and, by default,
 * {@code /} stay as they are; every other byte becomes {@code %XX} with upper-case hex digits.
 */
public final class UrlQuote {
    private UrlQuote() {}

    private static boolean safe(int c, boolean slash) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '.' || c == '-'
                || c == '~' || (slash && c == '/');
    }

    /** Quotes bytes, keeping {@code /} as is. */
    public static byte[] quote(byte[] in) {
        return quote(in, true);
    }

    /** Quotes bytes; when {@code slashSafe} is {@code false}, {@code /} is quoted too (as in bundle2 capabilities values). */
    public static byte[] quote(byte[] in, boolean slashSafe) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length + 8);
        for (byte b : in) {
            int c = b & 0xff;
            if (safe(c, slashSafe)) {
                out.write(c);
            } else {
                out.write('%');
                out.write("0123456789ABCDEF".charAt(c >> 4));
                out.write("0123456789ABCDEF".charAt(c & 15));
            }
        }
        return out.toByteArray();
    }

    /** Unquotes bytes; a malformed {@code %zz} is kept as is, and {@code +} is not turned into a space. */
    public static byte[] unquote(byte[] in) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length);
        for (int i = 0; i < in.length; i++) {
            int c = in[i] & 0xff;
            if (c == '%' && i + 2 < in.length && hex(in[i + 1]) >= 0 && hex(in[i + 2]) >= 0) {
                out.write(hex(in[i + 1]) << 4 | hex(in[i + 2]));
                i += 2;
            } else {
                out.write(c);
            }
        }
        return out.toByteArray();
    }

    private static int hex(byte b) {
        int c = b & 0xff;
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
