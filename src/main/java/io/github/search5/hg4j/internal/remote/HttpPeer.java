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
import io.github.search5.hg4j.internal.compress.Bzip2InputStream;
import io.github.search5.hg4j.internal.compress.ZlibInputStream;
import io.github.search5.hg4j.internal.compress.ZstdCodec;
import io.github.search5.hg4j.internal.exchange.UrlQuote;
import io.github.search5.hg4j.transport.ConnectionTarget;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Authenticator;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import javax.net.ssl.SSLParameters;
import org.jspecify.annotations.Nullable;

/**
 * Wire connection to an HTTP(S) source.
 *
 * <p>Uses the JDK {@link HttpClient} but follows redirects itself, applying the address check and the credential rules at
 * every hop. Each request connects to the address that was checked. Credentials are attached only to the same origin as the
 * original address. The JDK's system proxy properties are ignored; only the configured proxy is used. Must be closed.
 *
 * @implNote For plain {@code http} a host name is replaced by the checked IP literal so that the name is not resolved again
 *     (a different answer could bypass the check); for {@code https} the name is kept because the certificate check binds the
 *     connection to it. Behind a proxy the name is left to the proxy. Redirects are followed only for 301, 302, 303, 307,
 *     and 308 (as in Mercurial 7.2; 300, 304, 305, and 306 end as HTTP errors), at most 10 hops; a redirect from https to
 *     http is rejected, and the redirect must keep the original query. Authentication is tried only after a {@code 401}: the
 *     credentials come from the URL or from the {@link LoginSource}, are offered once per request, and use Digest if the server
 *     asked for it and Basic otherwise (Basic wins if both are offered). A {@code 407} from a proxy always fails with
 *     {@code TRANSPORT}. The request carries the {@code X-HgProto-1} header to negotiate compression, arguments go in
 *     {@code X-HgArg-N} headers split at the advertised {@code httpheader} width, or in the body if {@code httppostargs} is
 *     advertised. Content types must start with {@code application/mercurial-} and version 0.1 or 0.2; a non-Mercurial
 *     answer is {@code REMOTE_NOT_FOUND}. Not thread-safe.
 */
final class HttpPeer implements Peer {
    private static final int MAX_REDIRECTS = 10;
    private static final String PROTO = "0.1 0.2 comp=zstd,zlib,none,bzip2 partial-pull";

    private final AddressGuard guard;
    private final Watchdog watchdog;
    private final Counter received;
    private final LoginSource loginSource;
    private final RemoteUrl original;
    private final long responseMax;
    private final HttpClient client;
    private final RemoteSecurity security;
    private final Duration requestTimeout;
    private String scheme;
    private String host;
    private int port;
    private String path;
    private final String credScheme;
    private final String credHost;
    private final int credPort;
    private @Nullable Login login;
    private @Nullable DigestChallenge digest;
    private Map<String, String> caps = Map.of();
    private int headerWidth = 1024;

    HttpPeer(RemoteUrl url, AddressGuard guard, Watchdog watchdog, Counter received, LoginSource loginSource,
            Duration connectTimeout, Duration requestTimeout, long responseMax, RemoteSecurity security) {
        this.security = security;
        this.original = url;
        this.guard = guard;
        this.watchdog = watchdog;
        this.received = received;
        this.loginSource = loginSource;
        this.responseMax = responseMax;
        this.requestTimeout = requestTimeout;
        this.scheme = url.scheme();
        this.host = url.host();
        this.port = url.port();
        this.path = url.path();
        this.credScheme = scheme;
        this.credHost = host;
        this.credPort = port;
        SSLParameters ssl = new SSLParameters();
        ssl.setProtocols(security.tlsProtocols());
        HttpClient.Builder cb = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(connectTimeout).sslContext(security.sslContext()).sslParameters(ssl).proxy(security.selector());
        Authenticator proxyAuth = security.authenticator();
        if (proxyAuth != null) {
            cb.authenticator(proxyAuth);
        }
        this.client = cb.build();
        if (url.user() != null && url.password() != null) {
            this.login = new Login(url.user(), url.password());
        }
    }

    /** Fetches and stores the remote's capabilities and the advertised {@code httpheader} width (at least 64, default 1024). */
    void open() throws IOException {
        byte[] body = call("capabilities", Map.of(), responseMax);
        String text = new String(body, StandardCharsets.ISO_8859_1).strip();
        Map<String, String> m = new LinkedHashMap<>();
        for (String w : text.split("[ \n]+")) {
            if (w.isEmpty()) {
                continue;
            }
            int eq = w.indexOf('=');
            m.put(eq < 0 ? w : w.substring(0, eq), eq < 0 ? "" : w.substring(eq + 1));
        }
        caps = m;
        String hh = m.get("httpheader");
        if (hh != null) {
            try {
                headerWidth = Math.max(64, Integer.parseInt(hh));
            } catch (NumberFormatException e) {
                headerWidth = 1024;
            }
        }
    }

    @Override
    public Map<String, String> capabilities() {
        return caps;
    }

    @Override
    public String describe() {
        return original.display();
    }

    @Override
    public byte[] call(String cmd, Map<String, byte[]> args, long max) throws IOException {
        Response r = send(cmd, args);
        try (InputStream in = r.body) {
            return readBounded(in, max);
        }
    }

    @Override
    public InputStream stream(String cmd, Map<String, byte[]> args) throws IOException {
        Response r = send(cmd, args);
        String ct = r.contentType;
        if (ct.startsWith("application/mercurial-0.2")) {
            try {
                int n = r.body.read();
                if (n < 0) {
                    throw new RemoteException(HgErrorKind.PROTOCOL, "the response is empty");
                }
                byte[] name = r.body.readNBytes(n);
                String engine = new String(name, StandardCharsets.ISO_8859_1);
                return switch (engine) {
                    case "none" -> r.body;
                    case "zlib" -> new ZlibInputStream(r.body);
                    case "zstd" -> ZstdCodec.DEFAULT.decompress(r.body, 27);
                    case "bzip2" -> new Bzip2InputStream(r.body);
                    default -> throw new RemoteException(HgErrorKind.PROTOCOL, "unsupported response compression");
                };
            } catch (IOException e) {
                r.body.close();
                throw e;
            }
        }
        return new ZlibInputStream(r.body);
    }

    @Override
    public InputStream rawStream(String cmd, Map<String, byte[]> args) throws IOException {
        return send(cmd, args).body;
    }

    private record Response(InputStream body, String contentType) {}

    private static String quoteArgs(Map<String, byte[]> args) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, byte[]> e : args.entrySet()) {
            if (sb.length() > 0) {
                sb.append('&');
            }
            sb.append(new String(UrlQuote.quote(e.getKey().getBytes(StandardCharsets.ISO_8859_1), false), StandardCharsets.ISO_8859_1))
                    .append('=')
                    .append(new String(UrlQuote.quote(e.getValue(), false), StandardCharsets.ISO_8859_1));
        }
        return sb.toString();
    }

    private static boolean sameOrigin(String s1, String h1, int p1, String s2, String h2, int p2) {
        return s1.equals(s2) && h1.equalsIgnoreCase(h2) && p1 == p2;
    }

    private Response send(String cmd, Map<String, byte[]> args) throws IOException {
        String argText = quoteArgs(args);
        boolean post = !argText.isEmpty() && caps.containsKey("httppostargs"); // follows the server's advertisement
        String query = "cmd=" + cmd;
        boolean triedLogin = false;
        boolean staleRetried = false;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            watchdog.check();
            @Nullable ConnectionTarget t = checkAddress(scheme, host, port, path);
            URI uri = uriFor(t, query);
            HttpRequest.Builder rb = HttpRequest.newBuilder(uri).timeout(requestTimeout)
                    .header("Accept", "application/mercurial-0.1").header("User-Agent", "hg4j")
                    .header("X-HgProto-1", PROTO);
            nameAsHost(rb, scheme, host, port, uri);
            if (post) {
                rb.header("X-HgArgs-Post", String.valueOf(argText.length())).header("Content-Type", "application/mercurial-0.1")
                        .POST(HttpRequest.BodyPublishers.ofString(argText, StandardCharsets.ISO_8859_1));
            } else {
                int n = 1;
                for (int i = 0; i < argText.length(); i += headerWidth) {
                    rb.header("X-HgArg-" + n++, argText.substring(i, Math.min(argText.length(), i + headerWidth)));
                }
                rb.GET();
            }
            boolean sent = false;
            Login use = login;
            if (use != null && sameOrigin(scheme, host, port, credScheme, credHost, credPort)) {
                rb.header("Authorization", authorization(use, post ? "POST" : "GET", uri));
                sent = true;
            }
            HttpResponse<InputStream> resp = execute(rb.build());
            int status = resp.statusCode();
            if (status == 407) {
                if (resp.body() != null) {
                    resp.body().close();
                }
                throw new RemoteException(HgErrorKind.TRANSPORT, "proxy authorization required or failed");
            }
            if (status == 401) {
                resp.body().close();
                DigestChallenge ch = DigestChallenge.parse(resp.headers().allValues("WWW-Authenticate"));
                if (sent) {
                    if (ch != null && (ch.stale || digest == null) && !staleRetried) {
                        staleRetried = true;
                        digest = ch;
                        hop--;
                        continue;
                    }
                    throw new RemoteException(HgErrorKind.AUTH, "authorization failed");
                }
                digest = ch;
                Login l = triedLogin ? null : loginSource.get(original);
                if (l == null || !sameOrigin(scheme, host, port, credScheme, credHost, credPort)) {
                    throw new RemoteException(HgErrorKind.AUTH, "http authorization required");
                }
                triedLogin = true;
                login = l;
                hop--; // resend the same request, now with credentials
                continue;
            }
            if (isRedirect(status)) {
                String loc = resp.headers().firstValue("Location").orElse(null);
                resp.body().close();
                if (loc == null) {
                    throw new RemoteException(HgErrorKind.TRANSPORT, "HTTP Error " + status + ": " + reason(status));
                }
                follow(logicalUri(query), loc, query);
                continue;
            }
            if (status < 200 || status >= 300) {
                resp.body().close();
                throw RemoteException.httpStatus(status, reason(status));
            }
            String ct = resp.headers().firstValue("Content-Type").orElse("");
            InputStream body = wrap(resp.body());
            if (ct.startsWith("application/hg-error")) {
                RemoteException remote;
                try (InputStream in = body) {
                    remote = new RemoteException(HgErrorKind.TRANSPORT,
                            "remote error: " + new String(readBounded(in, responseMax), StandardCharsets.UTF_8).strip());
                } catch (OutOfMemoryError e) {
                    // even within the limit, failing to hold the text on the heap ends as a resource limit, so a remote's size cannot take the application down
                    throw new RemoteException(HgErrorKind.LIMIT_EXCEEDED, "not enough memory to hold the remote error text");
                }
                throw remote;
            }
            if (!ct.startsWith(MERCURIAL_PREFIX)) {
                body.close();
                throw new RemoteException(HgErrorKind.REMOTE_NOT_FOUND, "the address does not appear to be an hg repository");
            }
            try {
                ct = canonicalContentType(ct);
            } catch (RemoteException e) {
                body.close();
                throw e;
            }
            return new Response(body, ct);
        }
        throw new RemoteException(HgErrorKind.TRANSPORT, "too many redirects");
    }

    /**
     * Downloads the content of an address that the remote announced (such as a clone bundle).
     *
     * @param location the absolute URL
     * @return the body stream, which honors deadline and cancellation while being read
     * @throws IOException {@code ADDRESS_REJECTED} if the address is not {@code http} or {@code https}, contains user
     *     information, or fails the address check; other errors as for any request
     * @apiNote Only {@code http} and {@code https} are accepted, no user information is allowed, and the repository's own
     *     credentials are never sent. Redirects are followed manually with the address check at every hop.
     */
    InputStream download(String location) throws IOException {
        return open("GET", location, Map.of(), null, false);
    }

    /**
     * Sends one request under the same rules as {@link #download}.
     *
     * @param method HTTP method
     * @param location the absolute URL
     * @param headers headers to add; only those given by the caller are sent (LFS batch and object requests)
     * @param body request body, or {@code null} for none
     * @param useLogin whether to attach Basic or Digest credentials, and only when the request is at the same origin as the
     *     repository source
     * @return the body stream of a {@code 200} answer
     * @throws IOException on an address rejection, an HTTP error status, or a transport failure
     * @implNote The caller's headers may carry credentials that the remote itself supplied, so once a redirect leaves the
     *     origin of the starting address only {@code Accept} and {@code Content-Type} are kept. A caller-supplied
     *     {@code User-Agent} replaces the default.
     */
    InputStream open(String method, String location, Map<String, String> headers, byte @Nullable [] body, boolean useLogin)
            throws IOException {
        URI uri;
        try {
            uri = new URI(location.strip());
        } catch (URISyntaxException e) {
            throw new RemoteException(HgErrorKind.ADDRESS_REJECTED, "the address is not allowed");
        }
        URI start = uri;
        boolean askedLogin = false;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            watchdog.check();
            String s = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if ((!s.equals("http") && !s.equals("https")) || uri.getHost() == null || uri.getRawUserInfo() != null) {
                throw new RemoteException(HgErrorKind.ADDRESS_REJECTED, "the address is not allowed");
            }
            String h = uri.getHost();
            if (h.startsWith("[")) {
                h = h.substring(1, h.length() - 1);
            }
            int prt = uri.getPort() >= 0 ? uri.getPort() : s.equals("https") ? 443 : 80;
            @Nullable ConnectionTarget t = checkAddress(s, h.toLowerCase(Locale.ROOT), prt, uri.getRawPath() == null ? "/" : uri.getRawPath());
            URI use = connectUri(s, h.toLowerCase(Locale.ROOT), prt, uri.getRawPath(), uri.getRawQuery(), t);
            HttpRequest.Builder rb = HttpRequest.newBuilder(use).timeout(requestTimeout).header("User-Agent", "hg4j");
            headers.forEach(rb::setHeader); // the caller's User-Agent replaces the default
            nameAsHost(rb, s, h.toLowerCase(Locale.ROOT), prt, use);
            if (useLogin && login != null && sameOrigin(s, h.toLowerCase(Locale.ROOT), prt, credScheme, credHost, credPort)) {
                rb.header("Authorization", authorization(login, method, use));
            }
            rb.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
            HttpResponse<InputStream> resp = execute(rb.build());
            int status = resp.statusCode();
            if (status == 407) {
                if (resp.body() != null) {
                    resp.body().close();
                }
                throw new RemoteException(HgErrorKind.TRANSPORT, "proxy authorization required or failed");
            }
            if (isRedirect(status)) {
                String loc = resp.headers().firstValue("Location").orElse(null);
                resp.body().close();
                if (loc == null) {
                    throw new RemoteException(HgErrorKind.TRANSPORT, "HTTP Error " + status + ": " + reason(status));
                }
                URI next;
                try {
                    next = uri.resolve(new URI(loc.strip()));
                } catch (URISyntaxException | IllegalArgumentException e) {
                    throw new RemoteException(HgErrorKind.TRANSPORT, "the redirect location is not valid");
                }
                String ns = next.getScheme() == null ? "" : next.getScheme().toLowerCase(Locale.ROOT);
                if (s.equals("https") && ns.equals("http")) {
                    throw new RemoteException(HgErrorKind.ADDRESS_REJECTED, "a redirect from https to http is not allowed");
                }
                if (next.getHost() == null || !sameOrigin(ns, next.getHost(), effectivePort(ns, next), start)) {
                    headers = portableHeaders(headers);
                }
                uri = next;
                continue;
            }
            // a 401 at the source's own origin: a connection not yet authenticated (objects only) gets credentials attached once, with Digest if that is what is asked for
            if (status == 401 && useLogin && !askedLogin && sameOrigin(s, h.toLowerCase(Locale.ROOT), prt, credScheme, credHost, credPort)) {
                DigestChallenge ch = DigestChallenge.parse(resp.headers().allValues("WWW-Authenticate"));
                if (login == null || ch != null && (digest == null || ch.stale)) {
                    askedLogin = true;
                    digest = ch;
                    if (login == null) {
                        login = loginSource.get(original);
                    }
                    if (login != null) {
                        resp.body().close();
                        continue;
                    }
                }
            }
            if (status != 200) {
                resp.body().close();
                throw RemoteException.httpStatus(status, reason(status));
            }
            return wrap(resp.body());
        }
        throw new RemoteException(HgErrorKind.TRANSPORT, "too many redirects");
    }

    private static int effectivePort(String scheme, URI u) {
        return u.getPort() >= 0 ? u.getPort() : scheme.equals("https") ? 443 : 80;
    }

    private static boolean sameOrigin(String scheme, String host, int port, URI start) {
        String s = String.valueOf(start.getScheme()).toLowerCase(Locale.ROOT);
        return start.getHost() != null && sameOrigin(scheme, host, port, s, start.getHost(), effectivePort(s, start));
    }

    /** Keeps only headers that may travel to another origin; any other header, whatever its name, could carry credentials. */
    private static Map<String, String> portableHeaders(Map<String, String> headers) {
        Map<String, String> kept = new LinkedHashMap<>();
        headers.forEach((k, v) -> {
            if (k.equalsIgnoreCase("Accept") || k.equalsIgnoreCase("Content-Type")) {
                kept.put(k, v);
            }
        });
        return kept;
    }

    /** Checks the address before connecting. Behind a proxy, a name that only the proxy can resolve passes and {@code null} is returned. */
    private @Nullable ConnectionTarget checkAddress(String s, String h, int prt, String p) throws RemoteException {
        return security.usesProxy(h) ? guard.checkViaProxy(s, h, prt, p) : guard.check(s, h, prt, p);
    }

    private InputStream wrap(InputStream raw) {
        watchdog.register(raw);
        InputStream guarded = watchdog.guard(new InputStream() {
            @Override
            public int read() throws IOException {
                int b = raw.read();
                if (b >= 0) {
                    received.add(1);
                }
                return b;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                int n = raw.read(b, off, len);
                if (n > 0) {
                    received.add(n);
                }
                return n;
            }

            @Override
            public void close() throws IOException {
                watchdog.unregister(raw);
                raw.close();
            }
        });
        return guarded;
    }

    private HttpResponse<InputStream> execute(HttpRequest req) throws IOException {
        CompletableFuture<HttpResponse<InputStream>> f = client.sendAsync(req, HttpResponse.BodyHandlers.ofInputStream());
        java.io.Closeable cancel = () -> f.cancel(true);
        watchdog.register(cancel);
        try {
            return f.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            f.cancel(true);
            throw new RemoteException(HgErrorKind.CANCELLED, "the operation was interrupted");
        } catch (CancellationException e) {
            watchdog.check();
            throw new RemoteException(HgErrorKind.CANCELLED, "the operation was cancelled");
        } catch (ExecutionException e) {
            watchdog.check();
            Throwable c = e.getCause();
            if (c instanceof java.net.http.HttpTimeoutException) {
                throw new RemoteException(HgErrorKind.TIMEOUT, "the request timed out");
            }
            RemoteException tls = tlsFailure(c);
            if (tls != null) {
                throw tls;
            }
            for (Throwable t = c; t != null; t = t.getCause() == t ? null : t.getCause()) {
                String m = t.getMessage();
                if (m != null && (m.contains("authentication attempts") || m.contains("407"))) {
                    // the authenticator exists only for the proxy (a 401 from the origin is handled directly)
                    throw new RemoteException(HgErrorKind.TRANSPORT, "proxy authorization required or failed", c);
                }
            }
            throw new RemoteException(HgErrorKind.TRANSPORT, "connection failed: " + (c == null ? "" : c.getClass().getSimpleName()), c);
        } finally {
            watchdog.unregister(cancel);
        }
    }

    /**
     * Maps a TLS failure to an error kind and message. A certificate rejection ({@link TlsTrust.VerifyException}) names the
     * reason but carries no server path, certificate content, or password; a configuration error is {@code CONFIG}, anything
     * else is {@code TRANSPORT}. Returns {@code null} if the failure is not TLS related.
     */
    private static @Nullable RemoteException tlsFailure(@Nullable Throwable cause) {
        boolean ssl = false;
        boolean versionAlert = false;
        for (Throwable t = cause; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof TlsTrust.VerifyException v) {
                return switch (v.reason) {
                    case CONFIG -> new RemoteException(HgErrorKind.CONFIG, v.getMessage(), cause);
                    default -> new RemoteException(HgErrorKind.TRANSPORT, "TLS error: " + v.getMessage(), cause);
                };
            }
            ssl |= t instanceof javax.net.ssl.SSLException;
            String m = t.getMessage();
            versionAlert |= m != null && (m.contains("protocol_version") || m.contains("protocol version"));
        }
        if (versionAlert) {
            return new RemoteException(HgErrorKind.TRANSPORT, "TLS error: " + TlsTrust.Reason.PROTOCOL.text, cause);
        }
        if (ssl) {
            return new RemoteException(HgErrorKind.TRANSPORT, "TLS error: " + cause.getClass().getSimpleName(), cause);
        }
        return null;
    }

    /**
     * Sends the {@code Host} header with the name when plain http connects to the checked IP instead of the name.
     *
     * @apiNote The JDK {@code HttpClient} blocks the {@code Host} header by default, so the name is sent only if the
     *     application enabled it with the JVM option {@code -Djdk.httpclient.allowRestrictedHeaders=host}. The library only
     *     reads that property and never sets it. If it is off, the IP address becomes the {@code Host} value, which is a known
     *     limit. Not applicable to https, which connects by name. The format is that of Mercurial: {@code name}, or
     *     {@code name:port} if the port is not 80.
     */
    private static void nameAsHost(HttpRequest.Builder rb, String scheme, String host, int port, URI target) {
        String uriHost = target.getHost();
        // an IPv6 literal is returned by URI in brackets and the JDK builds Host from that form; it is not a name, so it is left alone
        if (!scheme.equals("http") || uriHost == null || host.indexOf(':') >= 0 || uriHost.equalsIgnoreCase(host)
                || !hostHeaderAllowed()) {
            return;
        }
        try {
            rb.header("Host", port == 80 ? host : host + ":" + port);
        } catch (IllegalArgumentException e) {
            // the property was set after the JDK read it: the header stays blocked, so the IP remains
        }
    }

    /** Whether the application allowed the {@code Host} header by JVM option ({@code jdk.httpclient.allowRestrictedHeaders}, a comma-separated list, case-insensitive). */
    static boolean hostHeaderAllowed() {
        String v = System.getProperty("jdk.httpclient.allowRestrictedHeaders");
        if (v == null) {
            return false;
        }
        for (String t : v.split(",")) {
            if (t.equalsIgnoreCase("host")) { // like the JDK, spaces around the commas are not trimmed
                return true;
            }
        }
        return false;
    }

    /** Builds the request URI; for http with a name, it connects to the checked IP. */
    private URI uriFor(@Nullable ConnectionTarget t, String query) throws IOException {
        return connectUri(scheme, host, port, path.startsWith("/") ? path : "/" + path, query, t);
    }

    /**
     * Builds the request URI that connects to the checked address {@code t}: an IP literal stays as it is, a name stays for
     * https (the certificate binds to the name), and for http it is replaced by the checked IP literal so it is not resolved
     * again.
     */
    private URI connectUri(String scheme, String host, int port, @Nullable String rawPath, @Nullable String rawQuery,
            @Nullable ConnectionTarget t) throws IOException {
        String h = host;
        boolean literal = h.indexOf(':') >= 0 || h.matches("[0-9.]+");
        // behind a proxy the proxy resolves the name; it is not replaced by the checked IP
        if (!literal && scheme.equals("http") && t != null && !security.usesProxy(host)) {
            h = t.address().getHostAddress();
        }
        if (h.indexOf(':') >= 0 && !h.startsWith("[")) {
            h = "[" + h.replaceFirst("%.*", "") + "]";
        }
        try {
            return new URI(scheme + "://" + h + ":" + port + (rawPath == null || rawPath.isEmpty() ? "/" : rawPath)
                    + (rawQuery == null ? "" : "?" + rawQuery));
        } catch (URISyntaxException e) {
            throw new RemoteException(HgErrorKind.USAGE, "the source address is not valid");
        }
    }

    /** Returns the request URI with the host name as is; it is the base for a relative {@code Location}, not the IP literal used to connect. */
    private URI logicalUri(String query) throws IOException {
        return connectUri(scheme, host, port, path.startsWith("/") ? path : "/" + path, query, null);
    }

    /** Moves the base of later requests to the redirect target; only http and https, no https-to-http downgrade, and the query must not change. */
    private void follow(URI from, String location, String query) throws IOException {
        URI loc;
        try {
            loc = from.resolve(new URI(location.strip()));
        } catch (URISyntaxException | IllegalArgumentException e) {
            throw new RemoteException(HgErrorKind.TRANSPORT, "the redirect location is not valid");
        }
        String s = loc.getScheme() == null ? "" : loc.getScheme().toLowerCase(Locale.ROOT);
        if (!s.equals("http") && !s.equals("https")) {
            throw new RemoteException(HgErrorKind.ADDRESS_REJECTED, "the redirect target is not allowed");
        }
        if (scheme.equals("https") && s.equals("http")) {
            throw new RemoteException(HgErrorKind.ADDRESS_REJECTED, "a redirect from https to http is not allowed");
        }
        if (loc.getHost() == null) {
            throw new RemoteException(HgErrorKind.TRANSPORT, "the redirect location is not valid");
        }
        String q = loc.getRawQuery();
        if (q != null && !q.equals(query)) {
            throw new RemoteException(HgErrorKind.TRANSPORT, "the redirect location has an unexpected query");
        }
        String h = loc.getHost();
        if (h.startsWith("[")) {
            h = h.substring(1, h.length() - 1);
        }
        scheme = s;
        host = h;
        port = loc.getPort() >= 0 ? loc.getPort() : s.equals("https") ? 443 : 80;
        String p = loc.getRawPath();
        path = p == null || p.isEmpty() ? "/" : p;
    }

    /** Redirect codes that are followed: 301, 302, 303, 307, and 308, as in Mercurial 7.2 (300, 304, 305, and 306 end as HTTP errors). */
    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static final String MERCURIAL_PREFIX = "application/mercurial-";

    /**
     * Validates the content type as observed in Mercurial 7.2: if a dot-separated field after the prefix is not an integer
     * (surrounding spaces and a sign are allowed) the answer is a "broken Content-Type"; a version other than 0.1 or 0.2 is
     * "uses newer protocol"; the prefix is case-sensitive. Returns 0.1 and 0.2 in one canonical spelling.
     */
    private String canonicalContentType(String ct) throws RemoteException {
        String v = ct.substring(MERCURIAL_PREFIX.length());
        java.util.List<java.math.BigInteger> parts = new java.util.ArrayList<>();
        for (String piece : v.split("\\.", -1)) {
            String t = piece.strip();
            if (!t.matches("[+-]?[0-9]+")) {
                throw new RemoteException(HgErrorKind.TRANSPORT, "'" + original.display() + "' sent a broken Content-Type header (" + ct + ")");
            }
            parts.add(new java.math.BigInteger(t.startsWith("+") ? t.substring(1) : t));
        }
        boolean zero = parts.size() == 2 && parts.get(0).signum() == 0;
        if (zero && parts.get(1).equals(java.math.BigInteger.ONE)) {
            return MERCURIAL_PREFIX + "0.1";
        }
        if (zero && parts.get(1).equals(java.math.BigInteger.TWO)) {
            return MERCURIAL_PREFIX + "0.2";
        }
        throw new RemoteException(HgErrorKind.TRANSPORT, "'" + original.display() + "' uses newer protocol " + v);
    }

    private static String reason(int status) {
        return switch (status) {
            case 300 -> "Multiple Choices";
            case 301 -> "Moved Permanently";
            case 302 -> "Found";
            case 303 -> "See Other";
            case 306 -> "Switch Proxy";
            case 307 -> "Temporary Redirect";
            case 308 -> "Permanent Redirect";
            case 304 -> "Not Modified";
            case 305 -> "Use Proxy";
            case 400 -> "Bad Request";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 413 -> "Payload Too Large";
            case 500 -> "Internal Server Error";
            case 502 -> "Bad Gateway";
            case 503 -> "Service Unavailable";
            case 504 -> "Gateway Timeout";
            default -> "error";
        };
    }

    /** Returns the {@code Authorization} value: Digest if the server asked for it, otherwise Basic. */
    private String authorization(Login l, String method, URI uri) {
        DigestChallenge d = digest;
        if (d == null) {
            return "Basic " + Base64.getEncoder().encodeToString((l.user() + ":" + l.password()).getBytes(StandardCharsets.UTF_8));
        }
        String target = uri.getRawPath() + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        return d.header(l, method, target);
    }

    /** A server's Digest challenge (RFC 7616 with MD5 or SHA-256 and {@code qop=auth}). The nonce is reused and the nonce count is incremented for every request. */
    static final class DigestChallenge {
        final String realm;
        final String nonce;
        final @Nullable String opaque;
        final boolean qopAuth;
        final String algorithm;
        final boolean stale;
        private int nc;

        private DigestChallenge(String realm, String nonce, @Nullable String opaque, boolean qopAuth, String algorithm, boolean stale) {
            this.realm = realm;
            this.nonce = nonce;
            this.opaque = opaque;
            this.qopAuth = qopAuth;
            this.algorithm = algorithm;
            this.stale = stale;
        }

        /** Parses {@code WWW-Authenticate} headers: returns {@code null} if Basic is offered (Basic is used) or there is no usable Digest challenge; otherwise the Digest challenge. */
        static @Nullable DigestChallenge parse(List<String> headers) {
            String digest = null;
            for (String h : headers) {
                String t = h.strip();
                if (t.regionMatches(true, 0, "Basic", 0, 5)) {
                    return null;
                }
                if (t.regionMatches(true, 0, "Digest ", 0, 7) && digest == null) {
                    digest = t.substring(7);
                }
            }
            if (digest == null) {
                return null;
            }
            Map<String, String> m = new LinkedHashMap<>();
            java.util.regex.Matcher mt = java.util.regex.Pattern.compile("([A-Za-z0-9_-]+)\\s*=\\s*(\"([^\"]*)\"|[^,\\s]*)").matcher(digest);
            while (mt.find()) {
                m.put(mt.group(1).toLowerCase(Locale.ROOT), mt.group(3) != null ? mt.group(3) : mt.group(2));
            }
            String nonce = m.get("nonce");
            if (nonce == null) {
                return null;
            }
            String qop = m.getOrDefault("qop", "");
            boolean auth = java.util.Arrays.stream(qop.split("[ ,]+")).anyMatch(x -> x.equals("auth"));
            return new DigestChallenge(m.getOrDefault("realm", ""), nonce, m.get("opaque"), auth,
                    m.getOrDefault("algorithm", "MD5").toUpperCase(Locale.ROOT), "true".equalsIgnoreCase(m.get("stale")));
        }

        /** Builds the {@code Authorization} header value for one request. */
        synchronized String header(Login l, String method, String target) {
            try {
                java.security.MessageDigest md = java.security.MessageDigest.getInstance(algorithm.startsWith("SHA-256") ? "SHA-256" : "MD5");
                java.util.function.Function<String, String> h = x -> java.util.HexFormat.of()
                        .formatHex(md.digest(x.getBytes(StandardCharsets.UTF_8)));
                String ha1 = h.apply(l.user() + ":" + realm + ":" + l.password());
                String ha2 = h.apply(method + ":" + target);
                StringBuilder sb = new StringBuilder("Digest username=\"").append(l.user().replace("\"", "\\\"")).append("\", realm=\"")
                        .append(realm).append("\", nonce=\"").append(nonce).append("\", uri=\"").append(target).append('"');
                String response;
                if (qopAuth) {
                    String ncs = String.format("%08x", ++nc);
                    byte[] rnd = new byte[8];
                    new java.security.SecureRandom().nextBytes(rnd);
                    String cnonce = java.util.HexFormat.of().formatHex(rnd);
                    response = h.apply(ha1 + ":" + nonce + ":" + ncs + ":" + cnonce + ":auth:" + ha2);
                    sb.append(", qop=auth, nc=").append(ncs).append(", cnonce=\"").append(cnonce).append('"');
                } else {
                    response = h.apply(ha1 + ":" + nonce + ":" + ha2);
                }
                sb.append(", response=\"").append(response).append('"');
                if (opaque != null) {
                    sb.append(", opaque=\"").append(opaque).append('"');
                }
                sb.append(", algorithm=").append(algorithm);
                return sb.toString();
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** Reads a stream to its end; fails with {@code LIMIT_EXCEEDED} as soon as more than {@code max} bytes have been read. */
    static byte[] readBounded(InputStream in, long max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long total = 0;
        int n;
        while ((n = in.read(buf)) >= 0) {
            total += n;
            if (total > max) {
                throw new RemoteException(HgErrorKind.LIMIT_EXCEEDED, "the response is larger than the limit");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    @Override
    public void close() {
        client.shutdownNow();
    }
}
