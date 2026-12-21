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
package io.github.search5.hg4j.internal.exchange.apply;

import io.github.search5.hg4j.internal.exchange.UrlQuote;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

/**
 * Decides whether a pull source address equals the value of a {@code [paths]} alias (used for the suffix of diverged
 * bookmarks). The rules follow what Mercurial 7.2 was observed to do.
 *
 * <ul>
 *   <li>If the source is remote (http, https, ssh), its percent escapes are decoded and the address text is compared as is.
 *       Letter case of scheme and host, user info and password, an omitted default port and a trailing slash all count
 *       literally. Only a source with an empty path ({@code http://h:P}) gets a single {@code /} appended before comparing.
 *       So an alias whose value is {@code http://h:P} (no path) equals no source, and an alias {@code http://h:P/} equals
 *       both {@code http://h:P} and {@code http://h:P/}.
 *   <li>If the source is a local path, only the source side is normalized to an absolute path ({@code ..}, a trailing slash,
 *       {@code file:}, {@code file://} and {@code file://localhost} are resolved on the source side only). An alias value that
 *       is an absolute path, {@code file:/absolute} or {@code file:///absolute} is compared as that path text (a trailing
 *       slash, {@code .} or a double slash makes it unequal); a relative alias is resolved against the repository root and
 *       normalized first. Aliases of the form {@code file:relative} and {@code file://localhost/...} never match.
 * </ul>
 */
public final class SourceAlias {
    private SourceAlias() {}

    /** Returns the comparison text of a local source: its normalized absolute path. */
    public static String localKey(Path source) {
        return source.toAbsolutePath().normalize().toString();
    }

    /**
     * Returns the comparison text of a remote source (http, https, ssh; pass it without the fragment).
     *
     * <p>Percent escapes of the user, host and path are decoded, and {@code /} is appended when there is no path. Password,
     * port and query stay literal. Alias values are never decoded.
     */
    public static String remoteKey(String address) {
        int sep = address.indexOf("://");
        if (sep < 0) {
            return address;
        }
        String scheme = address.substring(0, sep);
        if (!scheme.equals("http") && !scheme.equals("https") && !scheme.equals("ssh")) {
            return address;
        }
        int authorityStart = sep + 3;
        int slash = address.indexOf('/', authorityStart);
        String authority = address.substring(authorityStart, slash < 0 ? address.length() : slash);
        String path = slash < 0 ? "/" : address.substring(slash);
        int at = authority.lastIndexOf('@');
        String userinfo = "";
        if (at >= 0) {
            String u = authority.substring(0, at);
            int colon = u.indexOf(':');
            userinfo = (colon < 0 ? unquote(u) : unquote(u.substring(0, colon)) + u.substring(colon)) + "@";
        }
        return scheme + "://" + userinfo + unquote(authority.substring(at + 1)) + unquote(path);
    }

    private static String unquote(String part) {
        if (part.indexOf('%') < 0) {
            return part;
        }
        return new String(UrlQuote.unquote(part.getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8);
    }

    /** Returns whether the alias value {@code value} equals the source text {@code key}; {@code repoRoot} is the base for relative alias paths. */
    public static boolean matches(String value, String key, Path repoRoot) {
        String v = value.strip();
        String aliasKey;
        if (v.startsWith("file://") || v.startsWith("file:")) {
            String rest = v.startsWith("file://") ? v.substring(7) : v.substring(5);
            aliasKey = rest.startsWith("/") ? rest : v;
        } else if (v.contains("://") || v.startsWith("/")) {
            aliasKey = v;
        } else {
            try {
                aliasKey = repoRoot.resolve(v).toAbsolutePath().normalize().toString();
            } catch (InvalidPathException e) {
                return false;
            }
        }
        return aliasKey.equals(key);
    }
}
