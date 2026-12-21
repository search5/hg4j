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
 * How real servlet containers (Jetty 12, Tomcat 11) surface an {@code OutOfMemoryError} that occurs while writing a response after it has been committed.
 * A separate JVM with a small {@code -Xmx} (64 MiB), as in {@link LfsRealHeapTest}, hosts the server on a real container, and the test checks that (1) if the heap runs out
 * while building a response (a {@code listkeys} of 900,000 bookmarks) before it is committed, the answer is 503 + {@code Retry-After: 1} + {@code 0\nserver busy\n}, (2) if the servlet
 * writes part of the body and commits, and then either the heap is exhausted ({@code OutOfMemoryError}, the same situation as another request using up the heap) or it aborts with an I/O error ({@code IOException}), the connection is cut or the body ends shorter than declared,
 * so it never looks like a normal end, and (3) in every case the same JVM keeps answering normal requests.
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
     * A response that hit heap exhaustion while writing after part of the body was sent: either the connection is cut and an exception results, or the response ends without a normal end marker (or shorter than declared). The request is an HTTP/1.1
     * keep-alive request: with {@code Connection: close} the container ends a response of unknown length by closing the connection (Jetty), so a truncated
     * response would be indistinguishable to the client. hg clients send keep-alive requests.
     */
    private static void assertCut(int port, String path) {
        try {
            RawHttp.Response r = keepAliveGet(port, path);
            assertThat(r.truncated()).as(path + " 는 정상 끝으로 보이면 안 된다(" + r.status() + ", " + r.body().length + " 바이트)").isTrue();
        } catch (IOException e) {
            // the connection was cut (including a reset): not a normal end
        }
    }

    /** A keep-alive GET. If the container ends the response normally the connection stays open, so it waits briefly and then parses what was received. */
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
                // the server keeps the connection open and waits: the response either completed or stalled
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
            // skip the log lines the container prints at startup (Tomcat init, the Jetty SLF4J warning and so on) and look for the PORT line
            String first = out.readLine();
            for (int skipped = 0; first != null && !first.startsWith("PORT ") && skipped < 200; skipped++) {
                first = out.readLine();
            }
            assertThat(first).as("PORT 줄").isNotNull().startsWith("PORT ");
            int port = Integer.parseInt(first.substring(5));
            assertThat(RawHttp.get(port, "/?cmd=heads").status()).as("고갈 전").isEqualTo(200);
            // (2) exhaustion after commit: a response of unknown length (chunked) and a response with a declared length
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
            // (1) exhaustion before commit: a text response built by the server
            Files.move(work.resolve("bookmarks"), repo.resolve(".hg/bookmarks"));
            for (int round = 0; round < 3; round++) {
                RawHttp.Response r = RawHttp.get(port, "/?cmd=listkeys&namespace=bookmarks");
                assertThat(r.status()).as("커밋 전 고갈 " + round).isEqualTo(503);
                assertThat(r.header("retry-after")).isEqualTo("1");
                assertThat(r.text()).isEqualTo("0\nserver busy\n");
            }
            // the open handle re-reads the changed bookmarks file, so other commands are rejected for the same reason while the file exists; once it is deleted the same JVM works normally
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

    /** Runs in a separate JVM: hosts the server on a real container, announces its port, and lives until standard input receives a line. */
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
                        o.flush(); // the response is committed here
                        if (path.endsWith("_io")) {
                            // the way the production code ({@code HttpWire.service}) reports an error on a committed response to the container: an IOException
                            throw new IOException("response aborted");
                        }
                        hogHeap(); // heap exhaustion in the middle of writing the body (as if another request had used up the heap): an OutOfMemoryError reaches the container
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
