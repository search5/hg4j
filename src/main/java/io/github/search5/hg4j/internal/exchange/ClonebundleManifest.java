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
import org.jspecify.annotations.Nullable;

/**
 * Parser for {@code .hg/clonebundles.manifest}.
 *
 * <p>Each line is {@code URL [key=value ...]}; fields are separated by spaces or tabs and the first field is the URL. A field is
 * split at its first {@code =} and both parts are percent-decoded ({@code +} stays as is). A later duplicate key wins, empty
 * lines are ignored, and keys that are not reserved (upper-case) are kept. A field without {@code =} is not an attribute.
 *
 * @apiNote The server serves the file as is and never checks or edits it; this parser is used when the server needs to
 *     recognize the kind of an entry address (inline), and by client-side code.
 */
public final class ClonebundleManifest {
    private static final String INLINE = "peer-bundle-cache://";

    private ClonebundleManifest() {}

    /**
     * One line: the address and its attributes in order of appearance.
     *
     * @param url the address
     * @param attributes the decoded attributes
     */
    public record Entry(String url, Map<String, String> attributes) {
        /** Returns {@code name} when the address is {@code peer-bundle-cache://name} (a file in {@code .hg/bundle-cache}), otherwise {@code null}. */
        public @Nullable String inlineName() {
            return url.startsWith(INLINE) ? url.substring(INLINE.length()) : null;
        }
    }

    /** Parses the manifest bytes (read as ISO-8859-1) into entries, skipping empty lines. */
    public static List<Entry> parse(byte[] manifest) {
        List<Entry> out = new ArrayList<>();
        String text = new String(manifest, StandardCharsets.ISO_8859_1);
        for (String line : text.split("\n", -1)) {
            String[] fields = line.split("[ \t\r]+");
            int first = 0;
            while (first < fields.length && fields[first].isEmpty()) {
                first++;
            }
            if (first >= fields.length) {
                continue;
            }
            Map<String, String> attrs = new LinkedHashMap<>();
            for (int i = first + 1; i < fields.length; i++) {
                String f = fields[i];
                int eq = f.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                attrs.put(unquote(f.substring(0, eq)), unquote(f.substring(eq + 1)));
            }
            out.add(new Entry(fields[first], attrs));
        }
        return out;
    }

    private static String unquote(String s) {
        return new String(UrlQuote.unquote(s.getBytes(StandardCharsets.ISO_8859_1)), StandardCharsets.ISO_8859_1);
    }
}
