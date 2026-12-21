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
package io.github.search5.hg4j.internal.txn;

import java.math.BigInteger;
import org.jspecify.annotations.Nullable;

/**
 * Parses a decimal integer with the rules of Python's {@code int()} as observed with Mercurial 7.2.
 *
 * <p>Leading and trailing white space (space, tab, line feed, carriage return, form feed, vertical tab) is ignored. One
 * {@code +} or {@code -} may come first. Digits are ASCII only, may have leading zeros, and may be separated by single
 * underscores. Everything else (empty text, {@code 1e3}, {@code 0x10}, a trailing underscore, non-ASCII digits) is not a number.
 * Used for the pid field of a lock owner and the length field of a journal line, which Mercurial writes and reads with the same
 * rules.
 */
public final class PyInt {
    private PyInt() {}

    /**
     * Parses {@code text}.
     *
     * @param text the text to parse
     * @return the value, or {@code null} when Python's {@code int()} would reject the text
     */
    public static @Nullable BigInteger parse(String text) {
        int a = 0;
        int b = text.length();
        while (a < b && isSpace(text.charAt(a))) {
            a++;
        }
        while (b > a && isSpace(text.charAt(b - 1))) {
            b--;
        }
        boolean negative = false;
        if (a < b && (text.charAt(a) == '+' || text.charAt(a) == '-')) {
            negative = text.charAt(a) == '-';
            a++;
        }
        if (a >= b) {
            return null;
        }
        StringBuilder digits = new StringBuilder(b - a);
        boolean lastWasDigit = false;
        for (int i = a; i < b; i++) {
            char c = text.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
                lastWasDigit = true;
            } else if (c == '_' && lastWasDigit && i + 1 < b) {
                lastWasDigit = false;
            } else {
                return null;
            }
        }
        if (!lastWasDigit) {
            return null;
        }
        BigInteger v = new BigInteger(digits.toString());
        return negative ? v.negate() : v;
    }

    private static boolean isSpace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f' || c == 0x0b;
    }
}
