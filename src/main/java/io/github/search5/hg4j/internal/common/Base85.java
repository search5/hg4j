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

import java.nio.charset.StandardCharsets;

/** Base85 with the RFC 1924 alphabet and no padding characters (a last group of n bytes gives n+1 characters). */
public final class Base85 {
    private static final byte[] ALPHABET =
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz!#$%&()*+-;<=>?@^_`{|}~".getBytes(StandardCharsets.US_ASCII);

    private Base85() {}

    /**
     * Encodes bytes.
     *
     * @param data the bytes
     * @return the ASCII text
     */
    public static byte[] encode(byte[] data) {
        int full = data.length / 4;
        int rest = data.length % 4;
        byte[] out = new byte[full * 5 + (rest == 0 ? 0 : rest + 1)];
        int o = 0;
        for (int g = 0; g <= full; g++) {
            int n = g < full ? 4 : rest;
            if (n == 0) {
                break;
            }
            long v = 0;
            for (int i = 0; i < 4; i++) {
                v = (v << 8) | (i < n ? data[g * 4 + i] & 0xff : 0);
            }
            byte[] c = new byte[5];
            for (int i = 4; i >= 0; i--) {
                c[i] = ALPHABET[(int) (v % 85)];
                v /= 85;
            }
            int len = n == 4 ? 5 : n + 1;
            System.arraycopy(c, 0, out, o, len);
            o += len;
        }
        return out;
    }
}
