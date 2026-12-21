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
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;

/**
 * S08 원격 시험의 가짜 원격들(시험 전용): 실제 hg 의 {@code hg serve}(블랙박스, 127.0.0.1 임시 포트), 그 앞의 기록 프록시(정답
 * 재생기의 프록시와 같은 일을 JDK 서버로 새로 씀), {@code hg -R <경로> serve --stdio} 를 실행하는 MINA SSHD 서버. 시험 코드만 외부 프로그램을
 * 실행한다.
 */
public final class RemoteFixtures {
    public static final String HG = "/usr/bin/hg";

    private RemoteFixtures() {}

    /**
     * 시험이 띄우는 서버 프로세스를 이 JVM 에 묶는 껍데기. 서버를 자식으로 띄우고 표준 입력(이 JVM 과의 파이프)이 끝나거나
     * TERM 을 받으면 서버를 죽인다. JVM 이 닫기를 부르지 못하고 죽어도(SIGKILL 포함) 파이프는 닫히므로 서버가 남지 않는다.
     * 되풀이는 서버가 살아 있는 동안만 돈다.
     */
    private static final String TETHER = "ulimit -v 4000000; \"$@\" </dev/null & c=$!; trap 'kill $c 2>/dev/null' TERM; "
            + "while kill -0 $c 2>/dev/null; do read -r -t 1 _; r=$?; [ $r -eq 0 ] || [ $r -gt 128 ] || break; "
            + "done; kill $c 2>/dev/null; wait $c";

    /** {@code command} 를 이 JVM 에 묶어 띄울 {@link ProcessBuilder} 의 명령 줄. 표준 입력은 파이프로 두어야 한다. */
    public static List<String> tethered(List<String> command) {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", TETHER, "tether"));
        cmd.addAll(command);
        return cmd;
    }

    /** {@link #tethered} 로 띄운 서버를 끝낸다. */
    public static void stopTethered(Process p) {
        try {
            p.getOutputStream().close();
        } catch (IOException e) {
            // 이미 끝남
        }
        try {
            if (!p.waitFor(10, TimeUnit.SECONDS)) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
        }
    }

    /**
     * {@code hg serve -p 0 --print-url} 의 출력에서 hg 가 실제로 잡은 포트를 읽는다(최대 60초). 포트를 미리 골라 접속이 되는지
     * 보는 방식은 그 사이에 다른 프로세스가 포트를 가져가면 남의 서버를 hg 로 여긴다. 읽은 뒤의 출력은 버린다.
     */
    public static int printedPort(Process p) throws InterruptedException {
        java.util.concurrent.CompletableFuture<Integer> port = new java.util.concurrent.CompletableFuture<>();
        StringBuilder said = new StringBuilder();
        Thread t = new Thread(() -> {
            try (var r = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String l;
                while ((l = r.readLine()) != null) {
                    if (port.isDone()) {
                        continue;
                    }
                    if (l.startsWith("http://")) {
                        port.complete(URI.create(l.strip()).getPort());
                    } else {
                        said.append(l).append('\n');
                    }
                }
                port.completeExceptionally(new IllegalStateException("hg serve 가 뜨지 않았다: " + said));
            } catch (IOException e) {
                port.completeExceptionally(e);
            }
        }, "hg-serve-output");
        t.setDaemon(true);
        t.start();
        try {
            return port.get(60, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            stopTethered(p);
            throw new IllegalStateException("hg serve 가 뜨지 않았다", e);
        }
    }

    static ProcessBuilder hgProcess(Path cwd, List<String> args) {
        return hgProcess(HG, cwd, args);
    }

    static ProcessBuilder hgProcess(String hgBinary, Path cwd, List<String> args) {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$@\"", "hg", hgBinary,
                "--config", "storage.revlog.persistent-nodemap.slow-path=allow"));
        cmd.addAll(args);
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(cwd.toFile());
        pb.environment().clear();
        pb.environment().putAll(Map.of("PATH", "/usr/bin:/bin", "HGRCPATH", "", "HGPLAIN", "1", "HGUSER", "t", "TZ", "UTC",
                "LC_ALL", "C.UTF-8", "HOME", cwd.toString()));
        return pb;
    }

    /** {@code hg serve} 프로세스(HTTP). */
    public static final class HgServe implements AutoCloseable {
        public final int port;
        private final Process process;

        public HgServe(Path work, Path repo, List<String> config) throws Exception {
            this(HG, work, repo, config);
        }

        /** 실행 파일을 고른다(V28: 표준판과 Rust 판). */
        public HgServe(String hgBinary, Path work, Path repo, List<String> config) throws Exception {
            List<String> args = new ArrayList<>(List.of("-R", repo.toString(), "serve", "-a", "127.0.0.1", "-p", "0",
                    "--print-url", "--config", "web.push_ssl=false"));
            for (String c : config) {
                args.add("--config");
                args.add(c);
            }
            ProcessBuilder pb = hgProcess(hgBinary, work, args);
            // hgProcess 의 ulimit 껍데기 자리에 같은 ulimit 을 거는 묶음 껍데기를 둔다
            pb.command(tethered(pb.command().subList(4, pb.command().size())));
            process = pb.redirectErrorStream(true).start();
            port = printedPort(process);
        }

        Process process() {
            return process;
        }

        @Override
        public void close() {
            stopTethered(process);
        }
    }

    /** 프록시가 기록한 요청 하나. */
    record Entry(String method, String path, String cmd, List<String[]> args, boolean auth, int status) {}

    /** 기록 프록시. 옵션은 정답 장면의 {@code proxy} 칸과 같다. */
    public static final class Proxy implements AutoCloseable {
        final HttpServer srv;
        public final int port;
        final List<Entry> log = new CopyOnWriteArrayList<>();
        private final int upstream;
        private final Map<String, Object> opts;
        private final Map<String, byte[]> staticFiles;
        private final HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

        public Proxy(int upstream, Map<String, Object> opts, Map<String, byte[]> staticFiles) throws IOException {
            this.upstream = upstream;
            this.opts = opts;
            this.staticFiles = staticFiles;
            srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            srv.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r);
                t.setDaemon(true);
                return t;
            }));
            srv.createContext("/", this::handle);
            srv.start();
            port = srv.getAddress().getPort();
        }

        private static void reply(HttpExchange h, int code, byte[] body, Map<String, String> headers) throws IOException {
            headers.forEach((k, v) -> h.getResponseHeaders().add(k, v));
            h.sendResponseHeaders(code, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                try (OutputStream o = h.getResponseBody()) {
                    o.write(body);
                }
            }
            h.close();
        }

        private static List<String[]> parseForm(String s) {
            List<String[]> out = new ArrayList<>();
            if (s == null || s.isEmpty()) {
                return out;
            }
            for (String part : s.split("&")) {
                int eq = part.indexOf('=');
                String k = URLDecoder.decode(eq < 0 ? part : part.substring(0, eq), StandardCharsets.ISO_8859_1);
                String v = eq < 0 ? "" : URLDecoder.decode(part.substring(eq + 1), StandardCharsets.ISO_8859_1);
                out.add(new String[] {k, v});
            }
            return out;
        }

        @SuppressWarnings("unchecked")
        private void handle(HttpExchange h) throws IOException {
            byte[] body = h.getRequestBody().readAllBytes();
            URI u = h.getRequestURI();
            String query = u.getRawQuery() == null ? "" : u.getRawQuery();
            String cmd = "";
            for (String[] kv : parseForm(query)) {
                if (kv[0].equals("cmd")) {
                    cmd = kv[1];
                    break;
                }
            }
            StringBuilder argText = new StringBuilder();
            for (int i = 1; h.getRequestHeaders().getFirst("X-HgArg-" + i) != null; i++) {
                argText.append(h.getRequestHeaders().getFirst("X-HgArg-" + i));
            }
            String post = h.getRequestHeaders().getFirst("X-HgArgs-Post");
            if (post != null && Integer.parseInt(post) > 0) {
                argText = new StringBuilder(new String(body, 0, Integer.parseInt(post), StandardCharsets.ISO_8859_1));
            } else if (argText.length() == 0) {
                List<String> rest = new ArrayList<>();
                for (String p : query.split("&")) {
                    if (!p.isEmpty() && !p.startsWith("cmd=")) {
                        rest.add(p);
                    }
                }
                argText.append(String.join("&", rest));
            }
            String path = u.getRawPath();
            List<String[]> args = parseForm(argText.toString());
            boolean hasAuth = h.getRequestHeaders().getFirst("Authorization") != null;
            String finalCmd = cmd;
            java.util.function.IntConsumer rec = st -> log.add(new Entry(h.getRequestMethod(), path, finalCmd, args, hasAuth, st));
            if (path.startsWith("/static/")) {
                byte[] data = staticFiles.get(path.substring("/static/".length()));
                rec.accept(data != null ? 200 : 404);
                reply(h, data != null ? 200 : 404, data == null ? new byte[0] : data, Map.of("Content-Type", "application/octet-stream"));
                return;
            }
            if (opts.get("auth") != null) {
                List<Object> au = (List<Object>) opts.get("auth");
                String want = "Basic " + Base64.getEncoder().encodeToString((au.get(0) + ":" + au.get(1)).getBytes(StandardCharsets.UTF_8));
                if (!want.equals(h.getRequestHeaders().getFirst("Authorization"))) {
                    rec.accept(401);
                    reply(h, 401, new byte[0], Map.of("WWW-Authenticate", "Basic realm=\"yona\""));
                    return;
                }
            }
            if (opts.get("status") != null && (opts.get("status_cmd") == null || opts.get("status_cmd").equals(cmd))) {
                int st = ((Number) opts.get("status")).intValue();
                rec.accept(st);
                reply(h, st, "no\n".getBytes(StandardCharsets.UTF_8), Map.of("Content-Type", "text/plain"));
                return;
            }
            if (opts.get("redirect") != null) {
                String q = opts.get("redirect_query") != null ? (String) opts.get("redirect_query") : query;
                rec.accept(302);
                reply(h, 302, new byte[0], Map.of("Location", opts.get("redirect") + (q.isEmpty() ? "" : "?" + q)));
                return;
            }
            if (opts.get("delay_ms") != null && (opts.get("delay_cmd") == null || opts.get("delay_cmd").equals(cmd))) {
                try {
                    Thread.sleep(((Number) opts.get("delay_ms")).longValue()); // 느린 원격
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            String fwd = path + (query.isEmpty() ? "" : "?" + query);
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + upstream + fwd))
                    .timeout(Duration.ofSeconds(60));
            for (Map.Entry<String, List<String>> e : h.getRequestHeaders().entrySet()) {
                String k = e.getKey().toLowerCase(java.util.Locale.ROOT);
                if (Set.of("connection", "content-length", "authorization", "host", "expect", "upgrade").contains(k)) {
                    continue;
                }
                for (String v : e.getValue()) {
                    rb.header(e.getKey(), v);
                }
            }
            rb.method(h.getRequestMethod(), body.length > 0 || h.getRequestMethod().equals("POST")
                    ? HttpRequest.BodyPublishers.ofByteArray(body) : HttpRequest.BodyPublishers.noBody());
            HttpResponse<byte[]> r;
            try {
                r = client.send(rb.build(), HttpResponse.BodyHandlers.ofByteArray());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            } catch (IOException e) {
                // 클라이언트에는 끊긴 연결로만 보이므로 까닭을 시험 출력에 남긴다
                System.err.println("test proxy: upstream request failed for cmd=" + cmd + ": " + e);
                throw e;
            }
            byte[] data = r.body();
            if ((cmd.equals("capabilities") || cmd.equals("hello")) && opts.get("drop") != null) {
                List<Object> drop = (List<Object>) opts.get("drop");
                List<String> kept = new ArrayList<>();
                for (String w : new String(data, StandardCharsets.ISO_8859_1).split(" ", -1)) {
                    String name = w.split("=", 2)[0];
                    if (!drop.contains(name)) {
                        kept.add(w);
                    }
                }
                data = String.join(" ", kept).getBytes(StandardCharsets.ISO_8859_1);
            }
            if (cmd.equals("capabilities") && opts.get("capsadd") != null) {
                data = (new String(data, StandardCharsets.ISO_8859_1) + " " + String.join(" ", (List<String>) opts.get("capsadd")))
                        .getBytes(StandardCharsets.ISO_8859_1);
            }
            if (opts.get("truncate") != null) {
                List<Object> t = (List<Object>) opts.get("truncate");
                if (t.get(0).equals(cmd)) {
                    int n = ((Number) t.get(1)).intValue();
                    // 음수는 비율(백분율)이다: -50 이면 응답의 절반에서 끊는다
                    int keep = n < 0 ? (int) ((long) data.length * -n / 100) : n;
                    data = java.util.Arrays.copyOf(data, Math.min(data.length, keep));
                }
            }
            if (opts.get("replace") != null) {
                // [명령, byte[]]: 그 명령의 답을 만들어 둔 bundle2 바이트로 바꾼다(압축 없는 0.2 틀)
                List<Object> t = (List<Object>) opts.get("replace");
                if (t.get(0).equals(cmd)) {
                    byte[] repl = (byte[]) t.get(1);
                    byte[] framed = new byte[repl.length + 5];
                    framed[0] = 4;
                    System.arraycopy("none".getBytes(StandardCharsets.ISO_8859_1), 0, framed, 1, 4);
                    System.arraycopy(repl, 0, framed, 5, repl.length);
                    data = framed;
                    rec.accept(200);
                    reply(h, 200, data, Map.of("Content-Type", "application/mercurial-0.2"));
                    return;
                }
            }
            Map<String, String> keep = new LinkedHashMap<>();
            r.headers().firstValue("content-type").ifPresent(v -> keep.put("Content-Type", v));
            rec.accept(r.statusCode());
            reply(h, r.statusCode(), data, keep);
        }

        @Override
        public void close() {
            srv.stop(0);
        }
    }

    /** hg 프로세스를 띄우는 대신 접속마다 명령을 넘겨 받아 처리하는 서버(우리 라이브러리의 {@code HgSshServer} 등). */
    public interface Backend {
        void serve(String command, InputStream in, OutputStream out, OutputStream err) throws IOException;
    }

    /** 시험용 SSH 서버: 접속마다 {@code hg -R <경로> serve --stdio} 를 시험 폴더에서 실행하거나, {@link Backend} 가 있으면 그것으로 처리한다. */
    public static final class SshHg implements AutoCloseable {
        final SshServer sshd;
        public final int port;
        final KeyPair clientKey;
        public final String hostFingerprint;
        public final Path clientKeyFile;
        volatile Backend backend;
        final List<byte[]> received = Collections.synchronizedList(new ArrayList<>());
        final java.util.concurrent.atomic.AtomicInteger connections = new java.util.concurrent.atomic.AtomicInteger();
        volatile String mode = "";
        volatile String hgBinary = HG;

        public SshHg(Path work) throws Exception {
            this(work, null);
        }

        public SshHg(Path work, Backend backend) throws Exception {
            this(work, backend, 0);
        }

        /** @param window 0 이 아니면 서버가 알리는 채널 창 크기(명령이 읽지 않으면 클라이언트의 쓰기가 막힌다). */
        SshHg(Path work, Backend backend, long window) throws Exception {
            this.backend = backend;
            sshd = SshServer.setUpDefaultServer();
            if (window > 0) {
                org.apache.sshd.core.CoreModuleProperties.WINDOW_SIZE.set(sshd, window);
            }
            sshd.setHost("127.0.0.1");
            sshd.setPort(0);
            SimpleGeneratorHostKeyProvider hk = new SimpleGeneratorHostKeyProvider(work.resolve("hostkey.ser"));
            hk.setAlgorithm("EC");
            hk.setKeySize(256);
            sshd.setKeyPairProvider(hk);
            hostFingerprint = KeyUtils.getFingerPrint(hk.loadKeys(null).iterator().next().getPublic());
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(256);
            clientKey = g.generateKeyPair();
            clientKeyFile = work.resolve("client_key");
            try (OutputStream o = Files.newOutputStream(clientKeyFile)) {
                OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(clientKey, "test", null, o);
            }
            sshd.setPublickeyAuthenticator((user, key, session) -> {
                connections.incrementAndGet();
                return !mode.equals("denied");
            });
            sshd.setCommandFactory((channel, command) -> new HgCommand(work, command, this));
            sshd.start();
            port = sshd.getPort();
        }

        @Override
        public void close() {
            try {
                sshd.stop(true);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
    }

    /** 한 접속의 명령 실행. */
    static final class HgCommand implements Command {
        private final Path cwd;
        private final String command;
        private final SshHg owner;
        private InputStream in;
        private OutputStream out;
        private OutputStream err;
        private org.apache.sshd.server.ExitCallback exit;
        private Process proc;

        HgCommand(Path cwd, String command, SshHg owner) {
            this.cwd = cwd;
            this.command = command;
            this.owner = owner;
        }

        @Override
        public void setInputStream(InputStream in) {
            this.in = in;
        }

        @Override
        public void setOutputStream(OutputStream out) {
            this.out = out;
        }

        @Override
        public void setErrorStream(OutputStream err) {
            this.err = err;
        }

        @Override
        public void setExitCallback(org.apache.sshd.server.ExitCallback callback) {
            this.exit = callback;
        }

        @Override
        public void start(ChannelSession channel, org.apache.sshd.server.Environment env) throws IOException {
            if (owner.mode.equals("nohg")) {
                err.write("bash: hg: command not found\n".getBytes(StandardCharsets.UTF_8));
                err.flush();
                exit.onExit(127);
                return;
            }
            if (owner.backend != null) {
                Thread t = new Thread(() -> {
                    int rc = 0;
                    try {
                        owner.backend.serve(command, in, out, err);
                    } catch (IOException | RuntimeException e) {
                        rc = 255;
                    }
                    exit.onExit(rc);
                });
                t.setDaemon(true);
                t.start();
                return;
            }
            String[] w = command.split(" ");
            if (w.length < 5 || !w[0].equals("hg") || !w[1].equals("-R") || !w[w.length - 2].equals("serve")
                    || !w[w.length - 1].equals("--stdio")) {
                err.write("unsupported command\n".getBytes(StandardCharsets.UTF_8));
                err.flush();
                exit.onExit(1);
                return;
            }
            String repo = w[2].startsWith("'") ? w[2].substring(1, w[2].length() - 1) : w[2];
            // hg 는 인자가 정확히 `-R 경로 serve --stdio` 일 때만 받는다: 설정은 HGRCPATH 파일로 준다
            Path rcFile = cwd.resolve("ssh.hgrc");
            Files.writeString(rcFile, "[storage]\nrevlog.persistent-nodemap.slow-path=allow\n");
            ProcessBuilder pb = new ProcessBuilder(List.of("bash", "-c", "ulimit -v 4000000; exec \"$@\"", "hg", owner.hgBinary, "-R", repo,
                    "serve", "--stdio")).directory(cwd.toFile());
            pb.environment().clear();
            pb.environment().putAll(Map.of("PATH", "/usr/bin:/bin", "HGRCPATH", rcFile.toString(), "HGPLAIN", "1", "HGUSER", "t",
                    "TZ", "UTC", "LC_ALL", "C.UTF-8", "HOME", cwd.toString()));
            proc = pb.start();
            Thread up = new Thread(() -> {
                try (OutputStream pin = proc.getOutputStream()) {
                    byte[] b = new byte[65536];
                    int n;
                    while ((n = in.read(b)) >= 0) {
                        if (System.getenv("S08R_DEBUG") != null) {
                            System.out.println("SSHD got " + n + " bytes");
                        }
                        owner.received.add(java.util.Arrays.copyOf(b, n));
                        pin.write(b, 0, n);
                        pin.flush();
                    }
                } catch (IOException e) {
                    if (System.getenv("S08R_DEBUG") != null) {
                        System.out.println("SSHD up ioe " + e);
                    }
                }
            });
            up.setDaemon(true);
            up.start();
            Thread er = new Thread(() -> {
                try {
                    byte[] all = proc.getErrorStream().readAllBytes();
                    if (System.getenv("S08R_DEBUG") != null && all.length > 0) {
                        System.out.println("SSHD hg stderr: " + new String(all, StandardCharsets.UTF_8));
                    }
                    err.write(all);
                    err.flush();
                } catch (IOException e) {
                    // 무시
                }
            });
            er.setDaemon(true);
            er.start();
            Thread down = new Thread(() -> {
                try {
                    byte[] b = new byte[65536];
                    InputStream po = proc.getInputStream();
                    int n;
                    while ((n = po.read(b)) >= 0) {
                        out.write(b, 0, n);
                        out.flush();
                    }
                    int rc = proc.waitFor();
                    er.join(2000);
                    if (System.getenv("S08R_DEBUG") != null) {
                        System.out.println("SSHD hg exit " + rc + " for " + command);
                    }
                    exit.onExit(rc);
                } catch (IOException | InterruptedException e) {
                    exit.onExit(255);
                }
            });
            down.setDaemon(true);
            down.start();
        }

        @Override
        public void destroy(ChannelSession channel) {
            if (proc != null) {
                proc.destroyForcibly();
            }
        }
    }

    /** 클라이언트가 SSH 로 보낸 바이트를 명령 목록으로 해석한다(선언 인자 틀). */
    static List<String> parseSshCommands(byte[] data) {
        Map<String, List<String>> decl = new LinkedHashMap<>();
        decl.put("hello", List.of());
        decl.put("between", List.of("pairs"));
        decl.put("capabilities", List.of());
        decl.put("batch", List.of("*", "cmds"));
        decl.put("getbundle", List.of("*"));
        decl.put("heads", List.of());
        decl.put("known", List.of("nodes", "*"));
        decl.put("lookup", List.of("key"));
        decl.put("listkeys", List.of("namespace"));
        decl.put("branchmap", List.of());
        decl.put("changegroup", List.of("roots"));
        decl.put("changegroupsubset", List.of("bases", "heads"));
        decl.put("branches", List.of("nodes"));
        decl.put("stream_out", List.of());
        decl.put("protocaps", List.of("caps"));
        decl.put("clonebundles", List.of());
        decl.put("clonebundles_manifest", List.of("*"));
        decl.put("get_cached_bundle_inline", List.of("path"));
        decl.put("pushkey", List.of("namespace", "key", "old", "new"));
        decl.put("getlfile", List.of("sha"));
        decl.put("statlfile", List.of("sha"));
        List<String> out = new ArrayList<>();
        int[] pos = {0};
        while (pos[0] < data.length) {
            String cmd = line(data, pos);
            if (cmd == null) {
                break;
            }
            if (cmd.isEmpty()) {
                continue;
            }
            List<String> d = decl.get(cmd);
            if (d == null) {
                out.add("?" + cmd);
                continue;
            }
            out.add(cmd);
            for (String ignored : d) {
                String l = line(data, pos);
                if (l == null) {
                    return out;
                }
                String[] kv = l.split(" ");
                int n = Integer.parseInt(kv[1]);
                if (kv[0].equals("*")) {
                    for (int i = 0; i < n; i++) {
                        String l2 = line(data, pos);
                        if (l2 == null) {
                            return out;
                        }
                        pos[0] += Integer.parseInt(l2.split(" ")[1]);
                    }
                } else {
                    pos[0] += n;
                }
            }
        }
        return out;
    }

    private static String line(byte[] data, int[] pos) {
        for (int i = pos[0]; i < data.length; i++) {
            if (data[i] == '\n') {
                String s = new String(data, pos[0], i - pos[0], StandardCharsets.ISO_8859_1);
                pos[0] = i + 1;
                return s;
            }
        }
        return null;
    }

    static byte[] joined(List<byte[]> parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        synchronized (parts) {
            parts.forEach(o::writeBytes);
        }
        return o.toByteArray();
    }
}
