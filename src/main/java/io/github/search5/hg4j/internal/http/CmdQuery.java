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

import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The parsed raw query string: the command and the query arguments.
 *
 * @param cmd the value of the {@code cmd} piece, as written (no percent or {@code +} decoding); {@code null} when there is no
 *     {@code cmd} piece, an empty string for an empty value
 * @param ambiguous whether the request is ambiguous: more than one {@code cmd}, an encoded name, or a value containing
 *     {@code %} or {@code +}
 * @param args the arguments of all pieces except {@code cmd}
 */
public record CmdQuery(@Nullable String cmd, boolean ambiguous, Map<String, byte[]> args) {
    /**
     * Parses a raw query string.
     *
     * @param rawQuery the query string as received; {@code null} or empty means none
     * @return the parsed query; with several {@code cmd} pieces the first one gives {@code cmd} and {@code ambiguous} is true
     */
    public static CmdQuery parse(@Nullable String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return new CmdQuery(null, false, Map.of());
        }
        String cmd = null;
        int count = 0;
        boolean ambiguous = false;
        StringBuilder rest = new StringBuilder();
        int start = 0;
        for (int i = 0; i <= rawQuery.length(); i++) {
            if (i < rawQuery.length() && rawQuery.charAt(i) != '&') {
                continue;
            }
            String piece = rawQuery.substring(start, i);
            start = i + 1;
            int eq = piece.indexOf('=');
            String name = eq < 0 ? piece : piece.substring(0, eq);
            if (name.isEmpty()) {
                continue;
            }
            String decodedName = new String(FormArgs.decode(FormArgs.bytesOf(name)), StandardCharsets.ISO_8859_1);
            if (decodedName.equals("cmd")) {
                String value = eq < 0 ? "" : piece.substring(eq + 1);
                count++;
                if (cmd == null) {
                    cmd = value;
                }
                if (!name.equals("cmd") || value.indexOf('%') >= 0 || value.indexOf('+') >= 0) {
                    ambiguous = true;
                }
            } else {
                if (rest.length() > 0) {
                    rest.append('&');
                }
                rest.append(piece);
            }
        }
        if (count > 1) {
            ambiguous = true;
        }
        return new CmdQuery(cmd, ambiguous, FormArgs.parse(FormArgs.bytesOf(rest.toString())));
    }
}
