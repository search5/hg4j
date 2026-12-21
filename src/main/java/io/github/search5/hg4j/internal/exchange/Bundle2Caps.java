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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Encoder and decoder for the bundle2 capabilities text.
 *
 * <p>Keys and values are ISO-8859-1 strings (one char per byte) and are percent-quoted on the wire. The encoded form is one line
 * per key, {@code key} or {@code key=value,value}, joined by {@code \n} with no trailing newline.
 *
 * @implNote Encoding sorts keys in byte order; decoding keeps first-seen order and lets a repeated key replace the earlier one.
 */
public final class Bundle2Caps {
    private Bundle2Caps() {}

    private static String quote(String s) {
        return new String(UrlQuote.quote(s.getBytes(StandardCharsets.ISO_8859_1)), StandardCharsets.ISO_8859_1);
    }

    private static String unquote(String s) {
        return new String(UrlQuote.unquote(s.getBytes(StandardCharsets.ISO_8859_1)), StandardCharsets.ISO_8859_1);
    }

    /**
     * Encodes capabilities, sorted by key.
     *
     * @param caps keys mapped to value lists
     * @return the text; an empty value list yields the bare key, a single empty value yields {@code key=}
     */
    public static String encode(Map<String, List<String>> caps) {
        TreeMap<String, List<String>> sorted = new TreeMap<>(caps);
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, List<String>> e : sorted.entrySet()) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(quote(e.getKey()));
            if (!e.getValue().isEmpty()) {
                sb.append('=');
                for (int i = 0; i < e.getValue().size(); i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    sb.append(quote(e.getValue().get(i)));
                }
            }
        }
        return sb.toString();
    }

    /**
     * Decodes capabilities text.
     *
     * <p>Empty lines are ignored. Each line is split at the first {@code =}; the value part is split at {@code ,} and each piece
     * is unquoted. A later duplicate key wins, and a malformed escape such as {@code %zz} is kept as is.
     *
     * @param text the capabilities text
     * @return keys in first-seen order mapped to their value lists
     */
    public static Map<String, List<String>> decode(String text) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (String line : text.split("\n", -1)) {
            if (line.isEmpty()) {
                continue;
            }
            int eq = line.indexOf('=');
            String key = unquote(eq < 0 ? line : line.substring(0, eq));
            List<String> values = new ArrayList<>();
            if (eq >= 0) {
                for (String v : line.substring(eq + 1).split(",", -1)) {
                    values.add(unquote(v));
                }
            }
            out.put(key, values);
        }
        return out;
    }
}
