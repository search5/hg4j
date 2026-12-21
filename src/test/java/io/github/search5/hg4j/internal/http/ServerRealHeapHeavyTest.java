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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Exhausts the heap for real rather than by fault injection: a server running with a small {@code -Xmx} is hit with
 * large getbundle and push requests. After exhaustion the same JVM must still answer the next requests (read and
 * write) normally, no {@code OutOfMemoryError} may escape into the servlet, and no lock, journal or write permit may
 * be left behind.
 */
@Tag("heavy")
class ServerRealHeapHeavyTest {
    private static String run(Path work, String name, String xmx, Path repo, Path big, Path small) throws Exception {
        Path log = work.resolve(name + ".log");
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx" + xmx,
                "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp", System.getProperty("java.class.path"),
                ServerRealHeapHeavyTest.class.getName(), repo.toString(), big.toString(), small.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        boolean done = p.waitFor(4, TimeUnit.MINUTES);
        p.destroyForcibly();
        String out = Files.readString(log);
        assertThat(done).as(name + ": " + out).isTrue();
        assertThat(p.exitValue()).as(name + ": " + out).isZero();
        return out;
    }

    @Test
    void theServerKeepsAnsweringAfterARealHeapExhaustion() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("srh-");
        try {
            Path src = work.resolve("src");
            assertThat(TestHg.run(work, "init", src.toString()).rc()).isZero();
            Files.writeString(src.resolve("small"), "s\n");
            assertThat(TestHg.run(src, "commit", "-A", "-q", "-m", "0", "-u", "t", "-d", "0 0").rc()).isZero();
            Path small = work.resolve("small.hg");
            assertThat(TestHg.run(src, "bundle", "--all", "-t", "none-v1", small.toString()).rc()).isZero();
            byte[] content = new byte[24 << 20];
            new Random(1).nextBytes(content);
            for (int i = 1; i <= 2; i++) {
                content[i] = (byte) i;
                Files.write(src.resolve("big"), content);
                assertThat(TestHg.run(src, "commit", "-A", "-q", "-m", "" + i, "-u", "t", "-d", "0 0").rc()).isZero();
            }
            Path big = work.resolve("big.hg");
            assertThat(TestHg.run(src, "bundle", "--all", "-t", "none-v1", big.toString()).rc()).isZero();

            List<String> seen = new ArrayList<>();
            boolean pushFailed = false;
            for (String xmx : new String[] {"20m", "32m", "64m", "96m", "160m"}) {
                Path served = work.resolve("served" + xmx);
                assertThat(TestHg.run(work, "clone", "-q", "-U", src.toString(), served.toString()).rc()).isZero();
                String read = run(work, "read" + xmx, xmx, served, big, small);
                Path empty = work.resolve("empty" + xmx);
                assertThat(TestHg.run(work, "init", empty.toString()).rc()).isZero();
                Files.writeString(empty.resolve(".hg/hgrc"), ServerFixture.BASE_RC);
                String push = run(work, "push" + xmx, xmx, empty, big, small);
                seen.add(xmx + " read[" + read.strip() + "] push[" + push.strip() + "]");
                pushFailed |= push.contains("big=failed");
                for (Path repo : List.of(served, empty)) {
                    assertThat(TestHg.run(repo, "verify", "-q").rc()).as(seen.toString()).isZero();
                    assertThat(repo.resolve(".hg/store/journal")).doesNotExist();
                    assertThat(Files.exists(repo.resolve(".hg/store/lock"), java.nio.file.LinkOption.NOFOLLOW_LINKS)).isFalse();
                }
            }
            System.out.println(String.join("\n", seen));
            // A read (getbundle) is streamed and often succeeds even on a small heap; exhaustion under concurrent requests varies from run to run, so it is not asserted
            assertThat(pushFailed).as(seen.toString()).isTrue();
            assertThat(seen.get(seen.size() - 1)).contains("read[big=ok").contains("big=ok smallPush=ok");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    record Reply(int status, long bytes, String head) {}

    /** Sends an HTTP/1.0 request without collecting the body in memory, so the client side does not use heap. */
    static Reply send(int port, String query, List<String> headers, Path body) throws IOException {
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
            s.setSoTimeout(120_000);
            StringBuilder h = new StringBuilder(body == null ? "GET" : "POST").append(" /?cmd=").append(query).append(" HTTP/1.1\r\nHost: x\r\nConnection: close\r\n");
            headers.forEach(x -> h.append(x).append("\r\n"));
            if (body != null) {
                h.append("Content-Type: application/mercurial-0.1\r\nContent-Length: ").append(Files.size(body)).append("\r\n");
            }
            OutputStream out = s.getOutputStream();
            try {
                out.write(h.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1));
                if (body != null) {
                    Files.copy(body, out);
                }
                out.flush();
            } catch (IOException e) {
                // The server may answer before it has received the whole body
            }
            byte[] buf = new byte[8192];
            StringBuilder head = new StringBuilder();
            long total = 0;
            InputStream in = s.getInputStream();
            try {
                for (int n; (n = in.read(buf)) >= 0; total += n) {
                    if (head.length() < 600) {
                        head.append(new String(buf, 0, Math.min(n, 600), StandardCharsets.ISO_8859_1));
                    }
                }
            } catch (IOException e) {
                // Connection dropped; the status line parsed so far (if any) is used
            }
            int status = head.length() > 12 ? Integer.parseInt(head.substring(9, 12)) : 0;
            return new Reply(status, total, head.toString());
        }
    }

    /** Entry point of the separate JVM; the arguments are the repository, the large bundle and the small bundle. An empty repository is exercised with repeated pushes, otherwise with repeated getbundle requests. */
    public static void main(String[] args) throws Exception {
        Path repo = Path.of(args[0]);
        boolean push = !Files.exists(repo.resolve(".hg/store/00changelog.i"));
        AtomicReference<Throwable> escaped = new AtomicReference<>();
        StringBuilder result = new StringBuilder();
        try (Hg hg = Hg.open(repo)) {
            HgHttpServer server = HgHttpServer.builder(hg, HgServerPolicy.defaults()).allowAnonymousPush(true).build();
            try (MiniContainer c = new MiniContainer((req, res) -> {
                try {
                    server.service(req, res);
                } catch (Error e) {
                    escaped.set(e);
                    throw e;
                }
            })) {
                List<String> force = List.of("X-HgArg-1: heads=666f726365");
                String zstd = "X-HgProto-1: 0.1 0.2 comp=zstd";
                boolean failed = false;
                // Repeat more often than the number of write permits (16) so that a leaked permit would show up
                for (int i = 0; i < 20; i++) {
                    Reply r = push ? send(c.port(), "unbundle", force, Path.of(args[1])) : send(c.port(), "getbundle", List.of(zstd), null);
                    boolean ok = r.status() == 200 && (push ? !r.head().contains("not enough memory") && !r.head().contains("abort")
                            : r.bytes() > 20 << 20);
                    failed |= !ok;
                    if (!ok && i == 0) {
                        result.append("first=").append(r.status()).append('/').append(r.bytes()).append(' ');
                    }
                    Reply next = send(c.port(), "heads", List.of(), null);
                    if (next.status() != 200) {
                        throw new AssertionError("heads after request " + i + ": " + next);
                    }
                    if (ok) {
                        break;
                    }
                }
                result.append(failed ? "big=failed" : "big=ok");
                if (!push) {
                    // Exhaust the heap on the read side too with concurrent requests; a failing client thread is not counted, only whether the server answers again afterwards
                    var pool = java.util.concurrent.Executors.newFixedThreadPool(24);
                    var replies = new ArrayList<java.util.concurrent.Future<Reply>>();
                    for (int i = 0; i < 24; i++) {
                        replies.add(pool.submit(() -> send(c.port(), "getbundle", List.of(zstd), null)));
                    }
                    int cut = 0;
                    for (var f : replies) {
                        try {
                            Reply r = f.get();
                            cut += r.status() == 200 && r.bytes() > 20 << 20 ? 0 : 1;
                        } catch (java.util.concurrent.ExecutionException e) {
                            cut++;
                        }
                    }
                    pool.shutdown();
                    result.append(" concurrentFailed=").append(cut);
                    Reply again = send(c.port(), "getbundle", List.of(zstd), null);
                    if (again.status() != 200 || again.bytes() <= 20 << 20) {
                        throw new AssertionError("getbundle after the burst: " + again.status() + " " + again.bytes());
                    }
                }
                if (push) {
                    // Even when more large pushes than write permits (16) arrive at once, the JVM keeps answering
                    var burst = java.util.concurrent.Executors.newFixedThreadPool(20);
                    var pushes = new ArrayList<java.util.concurrent.Future<Reply>>();
                    for (int i = 0; i < 20; i++) {
                        pushes.add(burst.submit(() -> send(c.port(), "unbundle", force, Path.of(args[1]))));
                    }
                    for (var f : pushes) {
                        try {
                            f.get();
                        } catch (java.util.concurrent.ExecutionException e) {
                            result.append(" burstClientFailed");
                        }
                    }
                    burst.shutdown();
                    Reply after = send(c.port(), "unbundle", force, Path.of(args[2]));
                    if (after.status() != 200 || after.head().contains("abort") || after.head().contains("not enough memory")) {
                        throw new AssertionError("small push after: " + after);
                    }
                    result.append(" smallPush=ok");
                } else if (send(c.port(), "capabilities", List.of(), null).status() != 200) {
                    throw new AssertionError("capabilities");
                }
            }
        }
        if (escaped.get() != null) {
            throw new AssertionError("escaped", escaped.get());
        }
        System.out.println(result);
        System.exit(0);
    }
}
