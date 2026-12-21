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

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.server.HgHttpServer;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 실제 서블릿 컨테이너(Jetty 12, Tomcat 11)가 응답을 커밋한 뒤 쓰기 도중 {@code OutOfMemoryError} 를 어떻게 내보내는지.
 * 작은 {@code -Xmx}(64 MiB)의 별도 JVM({@link LfsRealHeapTest} 와 같은 방식)에서 실제 컨테이너 위에 서버를 올리고 (1) 응답을 만들다 힙이
 * 모자라면(책갈피 90만 개의 {@code listkeys}) 커밋 전이므로 503 + {@code Retry-After: 1} + {@code 0\nserver busy\n}, (2) 서블릿이
 * 본문을 일부 내보내고 커밋한 뒤 힙이 고갈되거나({@code OutOfMemoryError}; 다른 요청이 힙을 다 쓴 것과 같은 장면) 입출력 오류({@code IOException})로 중단되면 연결이 끊기거나 본문이 선언보다 짧게
 * 끝나 정상 끝으로 보이지 않고, (3) 어느 경우에도 같은 JVM 이 이어서 정상 요청에 답함을 본다.
 */
class ContainerRealHeapTest {
    private static final int BOOKMARKS = 900_000;

    @Test
    void jettyKeepsAnsweringAfterRealHeapExhaustion() throws Exception {
        run("jetty");
    }

    @Test
    void tomcatKeepsAnsweringAfterRealHeapExhaustion() throws Exception {
        run("tomcat");
    }

    /**
     * 본문을 내보낸 뒤 쓰기 도중 힙 고갈을 만난 응답: 연결이 끊겨 예외이거나, 정상 끝 표지 없이(또는 선언보다 짧게) 끝난다. 요청은 연결을
     * 유지하는(keep-alive) HTTP/1.1 이다: {@code Connection: close} 요청이면 컨테이너가 길이 없는 응답을 연결 끊김으로 끝내므로(Jetty) 잘린
     * 응답을 클라이언트가 알아볼 수 없다. hg 클라이언트는 연결을 유지하는 요청을 보낸다.
     */
    private static void assertCut(int port, String path) {
        try {
            RawHttp.Response r = keepAliveGet(port, path);
            assertThat(r.truncated()).as(path + " 는 정상 끝으로 보이면 안 된다(" + r.status() + ", " + r.body().length + " 바이트)").isTrue();
        } catch (IOException e) {
            // 연결이 끊김(재설정 포함): 정상 끝이 아니다
        }
    }

    /** 연결을 유지하는 GET. 컨테이너가 응답을 정상으로 끝내면 연결이 열려 있으므로 잠시 기다린 뒤 받은 것을 푼다. */
    private static RawHttp.Response keepAliveGet(int port, String path) throws IOException {
        try (java.net.Socket s = new java.net.Socket(java.net.InetAddress.getLoopbackAddress(), port)) {
            s.setSoTimeout(2000);
            s.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            s.getOutputStream().flush();
            java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[1 << 16];
            try {
                for (int n; (n = s.getInputStream().read(buf)) >= 0;) {
                    all.write(buf, 0, n);
                }
            } catch (java.net.SocketTimeoutException done) {
                // 서버가 연결을 닫지 않고 기다린다: 응답이 끝났거나 멈춘 것
            }
            return RawHttp.parse(all.toByteArray());
        }
    }

    private static void run(String kind) throws Exception {
        Path work = SafeFiles.newTempDir("contheap-" + kind + "-");
        Process p = null;
        try {
            Path repo = S06Scenes.unpack(Map.of("repo", "W1-linear", "hgrc", ServerFixture.BASE_RC), S06Scenes.repos());
            String tipHex;
            try (Hg hg = Hg.open(repo)) {
                tipHex = hg.tip().call().toString();
            }
            StringBuilder marks = new StringBuilder();
            for (int i = 0; i < BOOKMARKS; i++) {
                marks.append(tipHex).append(" bookmark-number-").append(i).append('\n');
            }
            Path bookmarks = repo.resolve(".hg/bookmarks");
            Files.writeString(bookmarks, marks, StandardCharsets.US_ASCII);
            marks = null;
            Files.move(bookmarks, work.resolve("bookmarks"));
            p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx64m", "-XX:-UsePerfData", "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp",
                    System.getProperty("java.class.path"), ContainerRealHeapTest.class.getName(), kind, repo.toString(), work.toString())
                    .redirectErrorStream(true).start();
            BufferedReader out = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            // 컨테이너가 시작하며 찍는 로그 줄(Tomcat 의 init, Jetty 의 SLF4J 경고 등)을 건너뛰고 PORT 줄을 찾는다
            String first = out.readLine();
            for (int skipped = 0; first != null && !first.startsWith("PORT ") && skipped < 200; skipped++) {
                first = out.readLine();
            }
            assertThat(first).as("PORT 줄").isNotNull().startsWith("PORT ");
            int port = Integer.parseInt(first.substring(5));
            assertThat(RawHttp.get(port, "/?cmd=heads").status()).as("고갈 전").isEqualTo(200);
            // (2) 커밋 뒤 고갈: 본문 길이를 모르는 응답(chunked)과 길이를 선언한 응답
            for (int round = 0; round < 3; round++) {
                assertCut(port, "/__oom_chunked_io");
                assertThat(RawHttp.get(port, "/?cmd=heads").status()).as("IOException 으로 끊은 뒤(chunked): " + round).isEqualTo(200);
                assertCut(port, "/__oom_declared_io");
                assertThat(RawHttp.get(port, "/?cmd=heads").status()).as("IOException 으로 끊은 뒤(길이 선언): " + round).isEqualTo(200);
                assertCut(port, "/__oom_chunked_io");
                assertThat(RawHttp.get(port, "/?cmd=heads").status()).as("IOException 으로 끊은 뒤(chunked): " + round).isEqualTo(200);
                assertCut(port, "/__oom_declared_io");
                assertThat(RawHttp.get(port, "/?cmd=heads").status()).as("IOException 으로 끊은 뒤(길이 선언): " + round).isEqualTo(200);
                assertCut(port, "/__oom_chunked");
                assertThat(RawHttp.get(port, "/?cmd=heads").status()).as("커밋 뒤 고갈(chunked) 뒤 같은 JVM 이 정상: " + round).isEqualTo(200);
                assertCut(port, "/__oom_declared");
                assertThat(RawHttp.get(port, "/?cmd=heads").status()).as("커밋 뒤 고갈(길이 선언) 뒤 같은 JVM 이 정상: " + round).isEqualTo(200);
            }
            // (1) 커밋 전 고갈: 서버가 만드는 글 응답
            Files.move(work.resolve("bookmarks"), repo.resolve(".hg/bookmarks"));
            for (int round = 0; round < 3; round++) {
                RawHttp.Response r = RawHttp.get(port, "/?cmd=listkeys&namespace=bookmarks");
                assertThat(r.status()).as("커밋 전 고갈 " + round).isEqualTo(503);
                assertThat(r.header("retry-after")).isEqualTo("1");
                assertThat(r.text()).isEqualTo("0\nserver busy\n");
            }
            // 열려 있는 핸들이 바뀐 책갈피를 다시 읽으므로 파일이 남아 있는 동안은 다른 명령도 같은 이유로 거절된다: 지우면 같은 JVM 이 정상
            Files.delete(repo.resolve(".hg/bookmarks"));
            assertThat(RawHttp.get(port, "/?cmd=heads").status()).as("커밋 전 고갈 뒤 같은 JVM 이 정상").isEqualTo(200);
            assertThat(RawHttp.get(port, "/?cmd=listkeys&namespace=bookmarks").status()).isEqualTo(200);
            try (BufferedWriter in = new BufferedWriter(new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8))) {
                in.write("done\n");
            }
            String last;
            String logged = "";
            while ((last = out.readLine()) != null && !last.startsWith("ESCAPED")) {
                logged += last + "\n";
            }
            assertThat(last).as("서버 코드(HgHttpServer.service)가 컨테이너로 내보낸 Error 가 없다: " + logged).isEqualTo("ESCAPED none");
            assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        } finally {
            if (p != null) {
                p.destroyForcibly();
            }
            SafeFiles.deleteTree(work);
        }
    }

    private static void hogHeap() {
        List<byte[]> keep = new ArrayList<>();
        while (true) {
            keep.add(new byte[1 << 20]);
        }
    }

    /** 별도 JVM: 실제 컨테이너 위에 서버를 올려 포트를 알리고 표준 입력이 올 때까지 산다. */
    public static void main(String[] args) throws Exception {
        AtomicReference<Throwable> escaped = new AtomicReference<>();
        try (Hg hg = Hg.open(Path.of(args[1]))) {
            HgHttpServer server = S06HttpVectorTest.buildServer(hg, Map.of("enforce", 1L, "anon", 1L));
            HttpServlet servlet = new HttpServlet() {
                private static final long serialVersionUID = 1L;

                @Override
                protected void service(HttpServletRequest req, HttpServletResponse res) throws IOException {
                    String path = req.getRequestURI();
                    if (path.startsWith("/__oom_")) {
                        res.setStatus(200);
                        res.setContentType("application/octet-stream");
                        if (path.startsWith("/__oom_declared")) {
                            res.setContentLength(8 << 20);
                        }
                        OutputStream o = res.getOutputStream();
                        o.write(new byte[256 << 10]);
                        o.flush(); // 여기서 응답이 커밋된다
                        if (path.endsWith("_io")) {
                            // 제품 코드(HttpWire.service)가 커밋된 응답의 오류를 컨테이너로 내보내는 방식: IOException
                            throw new IOException("response aborted");
                        }
                        if (path.endsWith("_io")) {
                            // 제품 코드(HttpWire.service)가 커밋된 응답의 오류를 컨테이너로 내보내는 방식: IOException
                            throw new IOException("response aborted");
                        }
                        hogHeap(); // 본문을 쓰는 도중 힙 고갈(다른 요청이 힙을 다 쓴 것과 같음): 컨테이너로 OutOfMemoryError 가 나간다
                        return;
                    }
                    try {
                        server.service(req, res);
                    } catch (Error e) {
                        escaped.set(e);
                        throw e;
                    }
                }
            };
            Path base = Path.of(args[2]);
            try (ContainerHost host = args[0].equals("tomcat") ? ContainerHost.tomcat(servlet, base, 0) : ContainerHost.jetty(servlet, 0)) {
                System.out.println("PORT " + host.port());
                System.out.flush();
                new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
            }
        }
        System.out.println(escaped.get() == null ? "ESCAPED none" : "ESCAPED " + escaped.get());
        System.out.flush();
        System.exit(0);
    }
}
