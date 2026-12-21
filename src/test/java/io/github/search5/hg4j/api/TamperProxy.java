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
 * 실제 {@code hg serve} 앞에 두는 변조 프록시(V12, S08 R3-23 관찰용): 모든 요청을 그대로 전달하되 {@code capabilities} 답에서 지정한 낱말을
 * 뺄 수 있고(예: batch 를 빼 명령이 따로 가게 함) 지정한 명령의 답을 주어진 글로 바꾼다. 이 라이브러리와 실제 hg 클라이언트 양쪽에 같은
 * 변조를 줘서 반응을 견주는 데 쓴다. 응답을 중간에 끊는 {@code cutAfter} 도 있다(큰 응답의 중간 끊김).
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
    /** 명령별 응답 몸통 변환(V133b): 상류에 zlib 압축(comp=zlib)으로 청하고 받은 bundle2 흐름을 풀어 변환을 적용한 뒤 다시 압축해 돌려준다. */
    private final Map<String, java.util.function.UnaryOperator<byte[]>> transforms = new java.util.concurrent.ConcurrentHashMap<>();

    /** {@code cmd} 의 응답(풀어낸 bundle2 흐름)을 {@code fn} 으로 바꾼다. 클라이언트는 zlib 압축 응답을 받는다. */
    public TamperProxy transform(String cmd, java.util.function.UnaryOperator<byte[]> fn) {
        transforms.put(cmd, fn);
        return this;
    }

    /** 첫 요청에만 바꿀 명령(V133b): 바꾼 뒤 다음 요청은 진짜 답을 받는다. */
    private final Set<String> onceKeys = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Set<String> onceUsed = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** {@code cmd} 의 바꿔치기를 첫 요청 한 번으로 한정한다. */
    public TamperProxy once(String cmd) {
        onceKeys.add(cmd);
        return this;
    }

    private final Map<String, Runnable> before = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile boolean keepServing;

    /** {@code cmd} 를 상류에 전달하기 직전에 {@code r} 를 부른다(받는 도중의 서버 쪽 변화). */
    public TamperProxy before(String cmd, Runnable r) {
        before.put(cmd, r);
        return this;
    }

    /** 끊기를 첫 요청 한 번만 하고, 서버는 계속 받는다(그 연결 하나만 죽는다). */
    public TamperProxy cutOneConnectionOnly() {
        keepServing = true;
        return this;
    }

    /** 받은 명령의 기록. */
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
            // listkeys 는 이름공간별로 바꿀 수 있다: 열쇠 "listkeys:bookmarks"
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
            // pull -r 의 첫 batch(listkeys bookmarks;lookup 키)만 바꾸는 열쇠 "batch:lookup"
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
                // 길이를 크게 알리고 중간에서 끊는다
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
                // 닫지 않고 연결째 끊는다: 실제 연결이 죽은 것처럼 보이게 한다
                if (!keepServing) {
                    h.getHttpContext().getServer().stop(0);
                }
                return; // 서버를 두면 선언보다 짧게 닫혀 그 연결만 끊긴다
            }
            h.sendResponseHeaders(r.statusCode(), 0); // 길이를 모르는 흐름으로 그대로 전한다
            try (java.io.InputStream in = r.body()) {
                in.transferTo(h.getResponseBody());
            }
        } catch (IOException e) {
            // 클라이언트가 끊음
        } finally {
            h.close();
        }
    }

    @Override
    public void close() {
        srv.stop(0);
    }

    /** 명령줄: {@code 상류포트 뺄낱말(쉼표) 명령=글 ...}; 글의 {@code \n} 은 줄바꿈. 포트를 찍고 표준 입력이 닫힐 때까지 기다린다. */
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
