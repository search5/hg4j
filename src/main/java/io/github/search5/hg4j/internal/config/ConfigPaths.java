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
package io.github.search5.hg4j.internal.config;

import org.jspecify.annotations.Nullable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Expands variables and a leading tilde in configuration paths: {@code $X}, {@code ${X}} and {@code ~}. Undefined variables stay as written. */
final class ConfigPaths {
    private static final Pattern VAR = Pattern.compile("\\$(?:([A-Za-z_][A-Za-z0-9_]*)|\\{([A-Za-z_][A-Za-z0-9_]*)\\})");

    private ConfigPaths() {}

    /**
     * Expands environment variables and a leading {@code ~} or {@code ~user}.
     *
     * @implNote {@code ~} becomes {@link #home}; {@code ~user} becomes the home that {@code homeOf} returns for that user. An
     *     unknown user, or a user without a home, leaves the text unchanged (Mercurial 7.2 expands only users that have a home).
     */
    static String expand(String text, Map<String, String> env, Function<String, @Nullable String> homeOf) {
        Matcher m = VAR.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String v = env.get(m.group(1) != null ? m.group(1) : m.group(2));
            m.appendReplacement(out, Matcher.quoteReplacement(v == null ? m.group() : v));
        }
        m.appendTail(out);
        String s = out.toString();
        if (s.startsWith("~")) {
            int slash = s.indexOf('/');
            String user = slash < 0 ? s.substring(1) : s.substring(1, slash);
            String rest = slash < 0 ? "" : s.substring(slash);
            String home = user.isEmpty() ? home(env, homeOf) : homeOf.apply(user);
            if (home != null && !home.isEmpty()) {
                return home + rest;
            }
        }
        return s;
    }

    /**
     * Returns the home directory that a bare {@code ~} stands for: {@code HOME}, or the home of the running account when
     * {@code HOME} is unset. Returns {@code null} when the value is empty or unknown.
     */
    static @Nullable String home(Map<String, String> env, Function<String, @Nullable String> homeOf) {
        String home = env.get("HOME");
        if (home == null) {
            home = homeOf.apply(System.getProperty("user.name", ""));
        }
        return home == null || home.isEmpty() ? null : home;
    }

    /**
     * Default user lookup: finds the home of {@code user} in {@code /etc/passwd}; {@code null} when absent or unreadable.
     *
     * @implNote Accounts that are not in the file (LDAP and similar) fall back to the JVM's {@code user.home}, and only for
     *     the running account.
     */
    static @Nullable String passwdHome(String user) {
        try {
            for (String line : Files.readAllLines(Path.of("/etc/passwd"), java.nio.charset.StandardCharsets.UTF_8)) {
                String[] f = line.split(":", -1);
                if (f.length >= 6 && f[0].equals(user)) {
                    return f[5];
                }
            }
        } catch (IOException | RuntimeException e) {
            // unreadable: treat as an unknown user
        }
        String own = System.getProperty("user.home", "");
        return user.equals(System.getProperty("user.name")) && Path.of(own).isAbsolute() ? own : null;
    }

    /** Resolves a relative path against {@code base}; with a null base or an absolute path the path is returned as is. */
    static Path resolveFrom(@Nullable Path base, String path) {
        Path p = Path.of(path);
        return p.isAbsolute() || base == null ? p : base.resolve(p);
    }
}
