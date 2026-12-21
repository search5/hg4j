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
package io.github.search5.hg4j.internal.compress;

/** The bzip2 checksum: CRC-32 with polynomial 0x04c11db7, most significant bit first. The start value is {@code 0xffffffff} and the final value is bit-inverted. */
final class Bzip2Crc {
    private static final int[] TABLE = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int c = i << 24;
            for (int k = 0; k < 8; k++) {
                c = (c & 0x80000000) != 0 ? (c << 1) ^ 0x04c11db7 : c << 1;
            }
            TABLE[i] = c;
        }
    }

    private Bzip2Crc() {}

    static int update(int crc, int b) {
        return (crc << 8) ^ TABLE[(crc >>> 24) ^ (b & 0xff)];
    }
}
