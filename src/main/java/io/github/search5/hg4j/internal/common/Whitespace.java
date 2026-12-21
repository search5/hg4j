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

import java.util.Arrays;

/** ASCII white space test and trimming for byte text such as user names and descriptions. White space is space, tab, line feed, carriage return, vertical tab, and form feed. */
public final class Whitespace {
    private Whitespace() {}

    /**
     * Tells whether {@code b} is ASCII white space.
     *
     * @param b the byte or byte array
     * @return {@code true} for ASCII white space
     */
    public static boolean isSpace(byte b) {
        return b == ' ' || b == '\t' || b == '\n' || b == '\r' || b == 0x0b || b == 0x0c;
    }

    /**
     * Returns a new array without leading and trailing ASCII white space.
     *
     * @param b the byte or byte array
     * @return the trimmed copy
     */
    public static byte[] trim(byte[] b) {
        int s = 0;
        int e = b.length;
        while (s < e && isSpace(b[s])) {
            s++;
        }
        while (e > s && isSpace(b[e - 1])) {
            e--;
        }
        return Arrays.copyOfRange(b, s, e);
    }
}
