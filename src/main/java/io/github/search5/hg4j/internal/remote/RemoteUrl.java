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
package io.github.search5.hg4j.internal.remote;

import io.github.search5.hg4j.errors.HgErrorKind;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * Address of a remote source ({@code http}, {@code https}, or {@code ssh}).
 *
 * <p>The URL is parsed in this one place only, so the host used for the address check is the host used for the connection.
 *
 * @param scheme {@code http}, {@code https}, or {@code ssh} (lower case)
 * @param user percent-decoded user name, or {@code null}
 * @param password percent-decoded password (HTTP only), or {@code null}
 * @param host host name; for HTTP(S) exactly as written, for SSH percent-decoded and lower-cased; an IPv6 literal is
 *     without brackets
 * @param port explicit port, or the scheme's default (80, 443, 22)
 * @param path path; for HTTP(S) the text starting with {@code /} as written (or {@code /} if empty); for SSH the
 *     percent-decoded Mercurial path (relative, absolute, or {@code .} if empty)
 * @param fragment text after {@code #}, or {@code null}
 * @implNote HTTP(S) hosts are kept as written because {@code [http_proxy]} and {@code [auth]} compare them as text; name
 *     resolution and origin comparison are case-insensitive. A space is accepted only inside an SSH address (the path is quoted
 *     in the remote command); a space in the user or host is rejected. Parsing rejects, with kind {@code USAGE}, control
 *     characters, a query string, more than one colon outside brackets (the port would be ambiguous), a port outside 1 to
 *     65535, and a host or user that starts with a dash ({@code potentially unsafe url}). An SSH address with a non-empty
 *     password is rejected, as in Mercurial 7.2; an empty password ({@code u:@h}) is accepted and dropped.
 */
public record RemoteUrl(String scheme, @Nullable String user, @Nullable String password, String host, int port, String path,
        @Nullable String fragment) {

    /**
     * Parses a remote address.
     *
     * @param text the address, for example {@code https://host/path#fragment}
     * @return the parsed address
     * @throws RemoteException with kind {@code USAGE} if the address is unsupported or malformed
     */
    public static RemoteUrl parse(String text) throws RemoteException {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            // spaces are allowed in an ssh path (quoted in the remote command); spaces in user and host are rejected below
            if (c < 0x20 || c == 0x7f || c == 0x20 && !text.startsWith("ssh://")) {
                throw bad("the source address has spaces or control characters");
            }
        }
        String s = text;
        String fragment = null;
        int hash = s.indexOf('#');
        if (hash >= 0) {
            fragment = s.substring(hash + 1);
            s = s.substring(0, hash);
        }
        int sep = s.indexOf("://");
        if (sep <= 0) {
            throw bad("unsupported source address");
        }
        String scheme = s.substring(0, sep);
        if (!scheme.equals("http") && !scheme.equals("https") && !scheme.equals("ssh")) {
            throw bad("unsupported source address");
        }
        String rest = s.substring(sep + 3);
        if (rest.indexOf('?') >= 0) {
            throw bad("unsupported URL component in the source address");
        }
        int slash = rest.indexOf('/');
        String authority = slash < 0 ? rest : rest.substring(0, slash);
        String rawPath = slash < 0 ? "" : rest.substring(slash);
        String userinfo = null;
        int at = authority.lastIndexOf('@');
        String hostPort = authority;
        if (at >= 0) {
            userinfo = authority.substring(0, at);
            hostPort = authority.substring(at + 1);
        }
        String rawHost;
        String portText = null;
        if (hostPort.startsWith("[")) {
            int close = hostPort.indexOf(']');
            if (close < 0) {
                throw bad("bad host in the source address");
            }
            rawHost = hostPort.substring(1, close);
            String after = hostPort.substring(close + 1);
            if (!after.isEmpty()) {
                if (!after.startsWith(":")) {
                    throw bad("bad host in the source address");
                }
                portText = after.substring(1);
            }
        } else {
            int colon = hostPort.lastIndexOf(':');
            if (colon != hostPort.indexOf(':')) {
                // more than one ':' outside brackets leaves the port ambiguous: reject before connecting
                throw bad("bad host in the source address");
            }
            if (colon >= 0) {
                rawHost = hostPort.substring(0, colon);
                portText = hostPort.substring(colon + 1);
            } else {
                rawHost = hostPort;
            }
        }
        boolean ssh = scheme.equals("ssh");
        String host = rawHost;
        if (ssh) {
            host = decode(rawHost);
        } else if (rawHost.indexOf('%') >= 0) {
            throw bad("bad host in the source address");
        }
        if (host.isEmpty() || host.indexOf('@') >= 0 || host.indexOf('/') >= 0) {
            throw bad("bad host in the source address");
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c == 0x20 || Character.isISOControl(c)) {
                throw bad("bad host in the source address");
            }
        }
        int port = scheme.equals("https") ? 443 : ssh ? 22 : 80;
        if (portText != null) {
            if (portText.isEmpty() || portText.length() > 5 || !portText.chars().allMatch(c -> c >= '0' && c <= '9')) {
                throw bad("bad port in the source address");
            }
            port = Integer.parseInt(portText);
            if (port < 1 || port > 65535) {
                throw bad("bad port in the source address");
            }
        }
        String user = null;
        String password = null;
        if (userinfo != null) {
            int colon = userinfo.indexOf(':');
            user = decode(colon < 0 ? userinfo : userinfo.substring(0, colon));
            password = colon < 0 ? null : decode(userinfo.substring(colon + 1));
            if (ssh) {
                // Mercurial 7.2 rejects a non-empty password in an ssh address and accepts an empty one ("u:@h")
                if (password != null && !password.isEmpty()) {
                    throw bad("ssh passwords in the source address are not supported");
                }
                password = null;
            }
        }
        if (ssh && user != null && (user.isEmpty() || hasForbidden(user))) {
            throw bad("bad user in the source address");
        }
        if (ssh && (host.startsWith("-") || (user != null && user.startsWith("-")))) {
            throw bad("potentially unsafe url");
        }
        String path;
        if (ssh) {
            String p = rawPath.isEmpty() ? "" : rawPath.substring(1);
            p = decode(p);
            if (hasControl(p)) {
                throw bad("bad path in the source address");
            }
            path = p.isEmpty() ? "." : p;
        } else {
            path = rawPath.isEmpty() ? "/" : rawPath;
        }
        // an http host stays as written: [http_proxy] and [auth] compare it as text; name resolution and origin comparison ignore case
        return new RemoteUrl(scheme, user, password, ssh ? host.toLowerCase(Locale.ROOT) : host, port, path, fragment);
    }

    /** User field check: control characters and spaces are not accepted. */
    private static boolean hasForbidden(String v) {
        return v.indexOf(' ') >= 0 || hasControl(v);
    }

    /** Whether the text has a control character; spaces are fine in a path because the remote command quotes it. */
    private static boolean hasControl(String v) {
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (Character.isISOControl(c)) {
                return true;
            }
        }
        return false;
    }

    private static String decode(String v) throws RemoteException {
        if (v.indexOf('%') < 0) {
            return v;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] in = v.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < in.length; i++) {
            if (in[i] == '%') {
                int hi = i + 2 < in.length ? Character.digit((char) in[i + 1], 16) : -1;
                int lo = hi >= 0 ? Character.digit((char) in[i + 2], 16) : -1;
                if (hi < 0 || lo < 0) {
                    throw bad("bad percent escape in the source address");
                }
                out.write(hi << 4 | lo);
                i += 2;
            } else {
                out.write(in[i]);
            }
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static RemoteException bad(String message) {
        return new RemoteException(HgErrorKind.USAGE, message);
    }

    /**
     * Returns the address for display with the password replaced by {@code ***}.
     *
     * @return the text; the fragment is omitted and a default port is not shown
     */
    public String display() {
        StringBuilder sb = new StringBuilder(scheme).append("://");
        if (user != null) {
            sb.append(user);
            if (password != null) {
                sb.append(":***");
            }
            sb.append('@');
        }
        sb.append(host.indexOf(':') >= 0 ? "[" + host + "]" : host);
        int dflt = scheme.equals("https") ? 443 : scheme.equals("ssh") ? 22 : 80;
        if (port != dflt) {
            sb.append(':').append(port);
        }
        if (scheme.equals("ssh")) {
            sb.append('/').append(path.equals(".") ? "" : path.startsWith("/") ? "/" + path.substring(1) : path);
        } else {
            sb.append(path);
        }
        return sb.toString();
    }
}
