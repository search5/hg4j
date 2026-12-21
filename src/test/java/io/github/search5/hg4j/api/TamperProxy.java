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
package io.github.search5.hg4j.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;

/**
 * Tampering proxy placed in front of a real {@code hg serve} (V12, for observing S08 R3-23). It forwards every request unchanged, but
 * can strip named words from the {@code capabilities} reply (for example removing batch so that commands are sent separately) and
 * replace the reply of given commands with given text. The same tampering is applied to this library and to a real hg client so their
 * reactions can be compared. {@code cutAfter} also truncates a response midway (a cut in the middle of a large response).
 */
public final class TamperProxy implements AutoCloseable {
    private final HttpServer srv;
    public final int port;
    private final int upstream;
    private final Set<String> dropCaps;
    private final Map<String, byte[]> replace;
    private final String cutCmd;
    private final long cutAfter;
    private final HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    /** Per-command response body transform (V133b): requests zlib compression (comp=zlib) from upstream, decompresses the received bundle2 stream, applies the transform, and recompresses the result for the client. */
    private final Map<String, java.util.function.UnaryOperator<byte[]>> transforms = new java.util.concurrent.ConcurrentHashMap<>();

    /** Replaces the response of {@code cmd} (the decompressed bundle2 stream) using {@code fn}. The client receives a zlib-compressed response. */
    public TamperProxy transform(String cmd, java.util.function.UnaryOperator<byte[]> fn) {
        transforms.put(cmd, fn);
        return this;
    }

    /** Commands to replace on the first request only (V133b): after the replacement, the next request gets the real reply. */
    private final Set<String> onceKeys = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Set<String> onceUsed = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Limits the replacement of {@code cmd} to a single first request. */
    public TamperProxy once(String cmd) {
        onceKeys.add(cmd);
        return this;
    }

    private final Map<String, Runnable> before = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile boolean keepServing;

    /** Calls {@code r} just before {@code cmd} is forwarded upstream (simulates a server-side change while receiving). */
    public TamperProxy before(String cmd, Runnable r) {
        before.put(cmd, r);
        return this;
    }

    /** Cuts only the first request and keeps the server accepting (only that one connection dies). */
    public TamperProxy cutOneConnectionOnly() {
        keepServing = true;
        return this;
    }

    /** Record of the commands received. */
    public final List<String> cmds = new java.util.concurrent.CopyOnWriteArrayList<>();

    public TamperProxy(int upstream, Set<String> dropCaps, Map<String, byte[]> replace, String cutCmd, long cutAfter) throws IOException {
        this.upstream = upstream;
        this.dropCaps = dropCaps;
        this.replace = replace;
        this.cutCmd = cutCmd;
        this.cutAfter = cutAfter;
        srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        }));
        srv.createContext("/", this::handle);
        srv.start();
        port = srv.getAddress().getPort();
    }

    private void handle(HttpExchange h) throws IOException {
        try {
            byte[] body = h.getRequestBody().readAllBytes();
            String query = h.getRequestURI().getRawQuery() == null ? "" : h.getRequestURI().getRawQuery();
            String cmd = "";
            for (String p : query.split("&")) {
                if (p.startsWith("cmd=")) {
                    cmd = p.substring(4);
                }
            }
            cmds.add(cmd.equals("batch") ? "batch[" + h.getRequestHeaders().getFirst("X-HgArg-1") + "]" : cmd);
            // listkeys can be replaced per namespace: key "listkeys:bookmarks"
            String ns = "";
            for (int i = 1; h.getRequestHeaders().getFirst("X-HgArg-" + i) != null; i++) {
                String v = h.getRequestHeaders().getFirst("X-HgArg-" + i);
                int at = v.indexOf("namespace=");
                if (at >= 0) {
                    ns = v.substring(at + 10).replaceFirst("&.*", "");
                }
            }
            if (replace.containsKey(cmd + ":" + ns)) {
                cmd = cmd + ":" + ns;
            }
            // Key "batch:lookup" replaces only the first batch of pull -r (listkeys bookmarks; lookup)
            String firstArg = h.getRequestHeaders().getFirst("X-HgArg-1");
            if (cmd.equals("batch") && firstArg != null && firstArg.contains("lookup") && replace.containsKey("batch:lookup")) {
                cmd = "batch:lookup";
            }
            Runnable hook = before.get(cmd);
            if (hook != null) {
                hook.run();
            }
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + upstream + h.getRequestURI()))
                    .timeout(Duration.ofSeconds(120));
            for (Map.Entry<String, List<String>> e : h.getRequestHeaders().entrySet()) {
                String k = e.getKey().toLowerCase(java.util.Locale.ROOT);
                if (Set.of("connection", "content-length", "authorization", "host", "expect", "upgrade").contains(k)) {
                    continue;
                }
                for (String v : e.getValue()) {
                    rb.header(e.getKey(), k.equals("x-hgproto-1") && transforms.containsKey(cmd) ? v.replaceAll("comp=\\S+", "comp=zlib") : v);
                }
            }
            rb.method(h.getRequestMethod(), body.length > 0 || h.getRequestMethod().equals("POST")
                    ? HttpRequest.BodyPublishers.ofByteArray(body) : HttpRequest.BodyPublishers.noBody());
            HttpResponse<java.io.InputStream> r;
            try {
                r = client.send(rb.build(), HttpResponse.BodyHandlers.ofInputStream());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
            String ct = r.headers().firstValue("content-type").orElse("application/mercurial-0.1");
            h.getResponseHeaders().add("Content-Type", ct);
            if (transforms.containsKey(cmd) && r.statusCode() == 200) {
                byte[] all = r.body().readAllBytes();
                byte[] pre = {4, 'z', 'l', 'i', 'b'};
                byte[] out = all;
                if (all.length >= pre.length && java.util.Arrays.equals(java.util.Arrays.copyOf(all, pre.length), pre)) {
                    java.util.zip.InflaterInputStream inf = new java.util.zip.InflaterInputStream(
                            new java.io.ByteArrayInputStream(all, pre.length, all.length - pre.length));
                    byte[] t = transforms.get(cmd).apply(inf.readAllBytes());
                    java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                    bo.writeBytes(pre);
                    try (java.util.zip.DeflaterOutputStream d = new java.util.zip.DeflaterOutputStream(bo)) {
                        d.write(t);
                    }
                    out = bo.toByteArray();
                }
                h.sendResponseHeaders(200, out.length == 0 ? -1 : out.length);
                if (out.length > 0) {
                    h.getResponseBody().write(out);
                }
                return;
            }
            if (replace.containsKey(cmd) && (!onceKeys.contains(cmd) || onceUsed.add(cmd))) {
                r.body().close();
                byte[] data = replace.get(cmd);
                h.sendResponseHeaders(200, data.length == 0 ? -1 : data.length);
                if (data.length > 0) {
                    h.getResponseBody().write(data);
                }
                return;
            }
            if (cmd.equals("capabilities") || cmd.equals("hello")) {
                String caps = new String(r.body().readAllBytes(), StandardCharsets.ISO_8859_1);
                List<String> kept = new ArrayList<>();
                for (String w : caps.split(" ", -1)) {
                    if (!dropCaps.contains(w.split("=", 2)[0])) {
                        kept.add(w);
                    }
                }
                byte[] data = String.join(" ", kept).getBytes(StandardCharsets.ISO_8859_1);
                h.sendResponseHeaders(200, data.length);
                h.getResponseBody().write(data);
                return;
            }
            if (cmd.equals(cutCmd) && (!keepServing || onceUsed.add("cut:" + cmd))) {
                // Advertise a large length and cut midway
                h.sendResponseHeaders(200, 1L << 40);
                OutputStream o = h.getResponseBody();
                byte[] buf = new byte[1 << 16];
                long sent = 0;
                int n;
                while (sent < cutAfter && (n = r.body().read(buf, 0, (int) Math.min(buf.length, cutAfter - sent))) >= 0) {
                    o.write(buf, 0, n);
                    sent += n;
                }
                o.flush();
                r.body().close();
                // Drop the connection without closing the response, so it looks as if the real connection died
                if (!keepServing) {
                    h.getHttpContext().getServer().stop(0);
                }
                return; // with the server kept up, the body ends short of the declared length and only this connection breaks
            }
            h.sendResponseHeaders(r.statusCode(), 0); // relay as a stream of unknown length
            try (java.io.InputStream in = r.body()) {
                in.transferTo(h.getResponseBody());
            }
        } catch (IOException e) {
            // the client hung up
        } finally {
            h.close();
        }
    }

    @Override
    public void close() {
        srv.stop(0);
    }

    /** Command line: {@code upstreamPort removedWords(comma-separated) cmd=text ...}; a {@code \n} in the text is a newline. Prints the port and waits until standard input closes. */
    public static void main(String[] a) throws Exception {
        Map<String, byte[]> rep = new LinkedHashMap<>();
        for (int i = 2; i < a.length; i++) {
            int eq = a[i].indexOf('=');
            rep.put(a[i].substring(0, eq), a[i].substring(eq + 1).replace("\\n", "\n").getBytes(StandardCharsets.ISO_8859_1));
        }
        try (TamperProxy p = new TamperProxy(Integer.parseInt(a[0]), Set.of(a[1].split(",")), rep, "", 0)) {
            System.out.println("PORT " + p.port);
            System.out.flush();
            System.in.readAllBytes();
        }
    }
}
