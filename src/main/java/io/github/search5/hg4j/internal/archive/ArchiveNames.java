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
package io.github.search5.hg4j.internal.archive;

import java.util.HexFormat;

/**
 * Expands format directives in archive prefixes and destination names. Only {@code %%}, {@code %H} (full hex node),
 * {@code %h} (first 12 hex digits) and {@code %R} or {@code %r} (revision number) are supported. Stateless and thread-safe.
 */
public final class ArchiveNames {
    private ArchiveNames() {}

    /**
     * Expands the directives in a name.
     *
     * @param s the text with directives
     * @param node the 20-byte node id used for {@code %H} and {@code %h}
     * @param rev the revision number used for {@code %R} and {@code %r}
     * @return the expanded text; {@code s} itself when it contains no {@code %}
     * @throws IllegalArgumentException for a directive that cannot be expanded here ({@code %b}, {@code %m}, {@code %N},
     *     {@code %n}, any unknown one, or a {@code %} at the end)
     */
    public static String expand(String s, byte[] node, int rev) {
        if (s.indexOf('%') < 0) {
            return s;
        }
        StringBuilder out = new StringBuilder();
        String hex = HexFormat.of().formatHex(node);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '%') {
                out.append(c);
                continue;
            }
            if (i + 1 >= s.length()) {
                throw new IllegalArgumentException("incomplete format spec");
            }
            char d = s.charAt(++i);
            switch (d) {
                case '%' -> out.append('%');
                case 'H' -> out.append(hex);
                case 'h' -> out.append(hex, 0, 12);
                case 'R', 'r' -> out.append(rev);
                default -> throw new IllegalArgumentException("invalid format spec '%" + d + "'");
            }
        }
        return out.toString();
    }
}
