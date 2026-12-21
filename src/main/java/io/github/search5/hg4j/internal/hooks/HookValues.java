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
package io.github.search5.hg4j.internal.hooks;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.jspecify.annotations.Nullable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/** Builders for the values of hook environment variables. */
public final class HookValues {
    private HookValues() {}

    /**
     * Returns the value of {@code HG_PENDING}.
     *
     * @param repoRoot repository root
     * @return the real path of the root, with symbolic links resolved (the absolute normalized path if that fails)
     */
    public static String pending(Path repoRoot) {
        try {
            return repoRoot.toRealPath().toString();
        } catch (IOException e) {
            return repoRoot.toAbsolutePath().normalize().toString();
        }
    }

    /**
     * Returns {@code HG_VALUES}: the {@code listkeys} result in Python dictionary notation ({@code {'main': '<node>', 'old': '<node>'}}).
     * Keys are in byte order and an empty result is {@code {}}. Names for which {@code exclusion} is true are left out, so the
     * set of names equals the result that goes to the client.
     *
     * @param values {@code listkeys} result
     * @param exclusion tells which names to leave out
     * @return the dictionary text
     */
    public static String listkeys(Map<String, String> values, Predicate<String> exclusion) {
        List<Map.Entry<String, String>> entries = new ArrayList<>();
        for (Map.Entry<String, String> e : values.entrySet()) {
            if (!exclusion.test(e.getKey())) {
                entries.add(e);
            }
        }
        entries.sort(Comparator.comparing(e -> e.getKey().getBytes(StandardCharsets.UTF_8), java.util.Arrays::compareUnsigned));
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < entries.size(); i++) {
            sb.append(i == 0 ? "" : ", ").append(pyRepr(entries.get(i).getKey())).append(": ").append(pyRepr(entries.get(i).getValue()));
        }
        return sb.append('}').toString();
    }

    /**
     * Returns {@code HG_USERVAR_<key in ASCII upper case>} if the pushvar key can be an environment variable name, otherwise
     * {@code null}.
     *
     * <p>As observed on Mercurial 7.2 (a bundle2 with two changegroups given to {@code hg unbundle} with
     * {@code push.pushvars.server=true}): a key that is not letters, digits, and underscores ({@code [A-Za-z0-9_]*}; an empty
     * key is allowed) is left out of the hook environment, and only that pushvar, while the push goes on. This holds for
     * equals signs, spaces, dots, minus signs, NUL, and non-ASCII characters alike. Upper-casing works per byte, so only ASCII
     * changes.
     *
     * @param key pushvar key
     * @return the variable name, or {@code null} if the key cannot be one
     */
    public static @Nullable String userVarName(String key) {
        StringBuilder sb = new StringBuilder("HG_USERVAR_");
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c >= 'a' && c <= 'z') {
                sb.append((char) (c - 32));
            } else if (c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_') {
                sb.append(c);
            } else {
                return null;
            }
        }
        return sb.toString();
    }

    /**
     * Turns {@code --pushvars K=V} into {@code HG_USERVAR_<K in upper case>=V} when {@code push.pushvars.server} is true; keys that cannot be a name are dropped.
     *
     * @param clientVars pushvars sent by the client
     * @param serverEnabled value of {@code push.pushvars.server}
     * @return the environment entries, in input order; empty if the server does not enable pushvars
     */
    public static Map<String, String> pushvars(Map<String, String> clientVars, boolean serverEnabled) {
        Map<String, String> out = new LinkedHashMap<>();
        if (serverEnabled) {
            clientVars.forEach((k, v) -> {
                String name = userVarName(k);
                if (name != null) {
                    out.put(name, v);
                }
            });
        }
        return out;
    }

    /**
     * Returns the string notation used in {@code HG_VALUES}, as observed on Mercurial 7.2 with bookmark names: always in single
     * quotes; a single quote is {@code \'}; a double quote, a backslash, and a tab stay as they are; control characters below
     * 0x20 (except tab), 0x7f, and bytes from 0x80 up become {@code \xNN} per byte (two lower-case hex digits; a non-ASCII
     * character gives one escape per UTF-8 byte). This differs from Python's {@code repr}, which would switch to double quotes
     * and double the backslash.
     */
    private static String pyRepr(String s) {
        StringBuilder sb = new StringBuilder().append('\'');
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if (c == '\'') {
                sb.append("\\'");
            } else if (c == '\t' || c >= 0x20 && c < 0x7f) {
                sb.append((char) c);
            } else {
                sb.append(String.format("\\x%02x", c));
            }
        }
        return sb.append('\'').toString();
    }
}
