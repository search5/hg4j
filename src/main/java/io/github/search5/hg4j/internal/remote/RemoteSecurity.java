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
import io.github.search5.hg4j.internal.config.EffectiveConfig;
import java.io.IOException;
import java.net.Authenticator;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import javax.net.ssl.SSLContext;
import org.jspecify.annotations.Nullable;

/**
 * Security settings for HTTP(S) sources: HTTPS certificate validation ({@link TlsTrust}) and the {@code [http_proxy]} section
 * ({@code host}, {@code no}, {@code user}, {@code passwd}, {@code always}).
 *
 * @implNote Only a proxy named in the configuration is used; the JVM's system proxy properties are ignored, and a failing
 *     proxy never falls back to them. An invalid proxy setting is reported when this object is built, with kind
 *     {@code CONFIG}; the message never contains the password. The proxy host accepts an optional {@code http://} prefix,
 *     trailing slashes, and a port (default 80).
 */
final class RemoteSecurity {
    private static final Pattern HOST = Pattern.compile("([A-Za-z0-9]([A-Za-z0-9._-]*[A-Za-z0-9])?)|\\[[0-9a-fA-F:.]+\\]");

    /** Values of the {@code [http_proxy]} section; {@code user} is {@code null} when no proxy authentication is configured. */
    record ProxyConfig(String host, int port, @Nullable String user, @Nullable String password, Set<String> bypass, boolean always) {}

    private final TlsTrust trust;
    private final @Nullable ProxyConfig proxy;

    private RemoteSecurity(TlsTrust trust, @Nullable ProxyConfig proxy) {
        this.trust = trust;
        this.proxy = proxy;
    }

    /**
     * Reads the security settings from the configuration.
     *
     * @param config effective configuration
     * @return the settings
     * @throws RemoteException with kind {@code CONFIG} if the proxy host, port, or {@code always} value is invalid
     */
    static RemoteSecurity from(EffectiveConfig config) throws RemoteException {
        String hostSetting = config.get("http_proxy", "host");
        if (hostSetting == null || hostSetting.isBlank()) {
            return new RemoteSecurity(new TlsTrust(config), null);
        }
        String h = hostSetting.strip();
        if (h.regionMatches(true, 0, "http://", 0, 7)) {
            h = h.substring(7);
        }
        while (h.endsWith("/")) {
            h = h.substring(0, h.length() - 1);
        }
        int port = 80;
        String name = h;
        int colon = h.lastIndexOf(':');
        if (colon >= 0 && !(h.startsWith("[") && h.indexOf(']') > colon)) {
            name = h.substring(0, colon);
            try {
                port = Integer.parseInt(h.substring(colon + 1));
            } catch (NumberFormatException e) {
                throw new RemoteException(HgErrorKind.CONFIG, "the http_proxy host setting is not valid");
            }
            if (port < 1 || port > 65535) {
                throw new RemoteException(HgErrorKind.CONFIG, "the http_proxy host setting is not valid");
            }
        }
        if (!HOST.matcher(name).matches()) {
            throw new RemoteException(HgErrorKind.CONFIG, "the http_proxy host setting is not valid");
        }
        Set<String> bypass = new HashSet<>();
        String no = config.get("http_proxy", "no");
        if (no != null) {
            for (String n : no.split("[,\\s]+")) {
                if (!n.isEmpty()) {
                    bypass.add(n.toLowerCase(Locale.ROOT));
                }
            }
        }
        boolean always;
        try {
            always = config.getBoolean("http_proxy", "always", false);
        } catch (io.github.search5.hg4j.errors.HgRepositoryException e) {
            throw new RemoteException(HgErrorKind.CONFIG, "http_proxy.always is not a boolean");
        }
        String user = config.get("http_proxy", "user");
        String pw = config.get("http_proxy", "passwd");
        return new RemoteSecurity(new TlsTrust(config), new ProxyConfig(bare(name), port, user == null || user.isEmpty() ? null : user,
                user == null || user.isEmpty() ? null : pw == null ? "" : pw, Set.copyOf(bypass), always));
    }

    private static String bare(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        return h;
    }

    /** TLS context holding the configured trust. */
    SSLContext sslContext() {
        return trust.context();
    }

    /** Enabled TLS protocol names. */
    String[] tlsProtocols() {
        return trust.enabledProtocols();
    }

    /**
     * Tells whether the proxy is used for a host.
     *
     * @param host the host exactly as written in the URL
     * @return {@code true} if the proxy applies
     * @apiNote This follows Mercurial 7.2: with {@code always} true the proxy is always used; otherwise it is skipped only
     *     when the host is exactly {@code localhost} or {@code 127.0.0.1}, or matches the {@code no} list (lower-case
     *     entries; equal to the host, or a suffix starting with a dot). The host is compared as written, so an upper-case host
     *     matches neither the automatic bypass nor the list. An IPv6 literal never matches the list ({@code no=::1} and
     *     {@code no=[::1]} both still go through the proxy).
     */
    boolean usesProxy(String host) {
        ProxyConfig p = proxy;
        if (p == null) {
            return false;
        }
        if (p.always()) {
            return true;
        }
        if (host.equals("localhost") || host.equals("127.0.0.1")) {
            return false;
        }
        if (host.indexOf(':') >= 0) {
            return true; // an IPv6 literal never matches the list
        }
        for (String e : p.bypass()) {
            if (host.equals(e) || (e.startsWith(".") && host.endsWith(e))) {
                return false;
            }
        }
        return true;
    }

    /** Proxy selector for the JDK {@code HttpClient}: the configured proxy only, never the system settings. */
    ProxySelector selector() {
        return new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                ProxyConfig p = proxy;
                if (p == null || uri.getHost() == null || !usesProxy(uri.getHost())) {
                    return List.of(Proxy.NO_PROXY);
                }
                return List.of(new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(p.host(), p.port())));
            }

            @Override
            public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
                // never fall back to a system proxy
            }
        };
    }

    /**
     * Builds the proxy credentials. The {@code char[]} made from the password is overwritten with zeros before this returns;
     * {@link PasswordAuthentication} keeps its own copy.
     *
     * @param user the proxy user
     * @param password the proxy password
     * @param observer is given the temporary copy (for tests: it is all zeros once this method has returned)
     * @return the credentials
     */
    static PasswordAuthentication authentication(@Nullable String user, @Nullable String password, java.util.function.Consumer<char[]> observer) {
        char[] secret = (password == null ? "" : password).toCharArray();
        observer.accept(secret);
        try {
            return new PasswordAuthentication(user, secret);
        } finally {
            java.util.Arrays.fill(secret, '\0');
        }
    }

    /** Authenticator that answers only the proxy's authentication challenge, never the origin server's; {@code null} if no proxy user is configured. */
    @Nullable Authenticator authenticator() {
        ProxyConfig p = proxy;
        if (p == null || p.user() == null) {
            return null;
        }
        return new Authenticator() {
            @Override
            protected @Nullable PasswordAuthentication getPasswordAuthentication() {
                if (getRequestorType() != RequestorType.PROXY) {
                    return null;
                }
                return authentication(p.user(), p.password(), copy -> { });
            }
        };
    }
}
