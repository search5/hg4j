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

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Parser for integer fields that accepts what Python's {@code int()} accepts for decimal text.
 *
 * <p>Surrounding white space, a sign, and single underscores between digits are accepted, and the size is unbounded. Forms
 * such as {@code 0x1}, {@code 1.0}, {@code 1e2}, doubled underscores, and a leading underscore are rejected. Only ASCII
 * digits count.
 *
 * @implNote Matches the integer fields of Mercurial 7.2 as observed.
 */
public final class PyInt {
    private static final Pattern PATTERN = Pattern.compile("[ \\t\\n\\r\\f\\x0b]*([+-]?[0-9]+(?:_[0-9]+)*)[ \\t\\n\\r\\f\\x0b]*");

    private PyInt() {}

    /**
     * Parses decimal text; returns the value, or {@code null} if the text is not a valid integer.
     *
     * @param text text to read
     * @return the value, or {@code null} if the text is not a valid integer
     */
    public static @Nullable BigInteger parse(String text) {
        java.util.regex.Matcher m = PATTERN.matcher(text);
        if (!m.matches()) {
            return null;
        }
        return new BigInteger(m.group(1).replace("_", ""));
    }

    /**
     * Parses bytes interpreted as ISO-8859-1; returns {@code null} if the text is not a valid integer.
     *
     * @param text text to read
     * @return the value, or {@code null} if the text is not a valid integer
     */
    public static @Nullable BigInteger parse(byte[] text) {
        return parse(new String(text, StandardCharsets.ISO_8859_1));
    }
}
