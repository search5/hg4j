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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Heavy test of 1 GiB object uploads that are cut off midway or arrive concurrently (the small-scale counterparts are
 * S06 T-57 and V14). An LFS object (PUT, sha256) and a largefile (putlfile, sha1) are streamed as a pseudo-random
 * sequence into a JVM running with {@code -Xmx256m}; the test itself never holds an object on the heap.
 *
 * <p>Rules: an interrupted upload leaves neither an object nor a temporary file, and uploading again succeeds. When two
 * connections upload the same object at once, exactly one intact object remains and no temporary file is left; two
 * different objects uploaded together are each intact.
 */
@Tag("heavy")
class S09GiBUploadHeavyTest {
    private static final long GIB = 1L << 30;
    private static final String RC = "[web]\nallow-push = *\npush_ssl = false\n[extensions]\nlfs =\nlargefiles =\n[format]\nuse-persistent-nodemap = false\n"
            + "[storage]\nrevlog.persistent-nodemap.slow-path = allow\n";

    /** Sends the request head and only the first {@code sendBytes} bytes of the body, then closes the socket to simulate a dropped upload. */
    private static void putAndDrop(int port, String path, String extra, S09HeavyTest.Gen body, long declared, long sendBytes, boolean reset) throws IOException {
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
            if (reset) {
                s.setSoLinger(true, 0);
            }
            OutputStream out = s.getOutputStream();
            out.write((path.startsWith("/.hg/lfs") ? "PUT " : "POST ").concat(path).concat(" HTTP/1.1\r\nHost: 127.0.0.1:" + port
                    + "\r\nConnection: close\r\n" + extra + "Content-Length: " + declared + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            byte[] buf = new byte[1 << 16];
            long sent = 0;
            while (sent < sendBytes) {
                int n = body.read(buf, 0, (int) Math.min(buf.length, sendBytes - sent));
                if (n < 0) {
                    break;
                }
                out.write(buf, 0, n);
                sent += n;
            }
            out.flush();
        }
    }

    private static List<String> waitForNoStrays(Path dir, boolean largefiles) throws Exception {
        List<String> strays = List.of();
        for (int i = 0; i < 300; i++) {
            strays = S09Support.strays(dir).stream().filter(n -> !largefiles || n.startsWith("tmp")).toList();
            if (strays.isEmpty()) {
                return strays;
            }
            Thread.sleep(100);
        }
        return strays;
    }

    private static String fileDigest(String alg, Path file) throws Exception {
        try (InputStream in = Files.newInputStream(file)) {
            return S09HeavyTest.digest(alg, in);
        }
    }

    @Test
    void anInterruptedGiBLfsPutLeavesNothingAndARetrySucceeds() throws Exception {
        String oid = S09HeavyTest.digest("SHA-256", new S09HeavyTest.Gen(GIB));
        try (S09Fx fx = S09Fx.start("lfs", RC)) {
            for (boolean reset : new boolean[] {false, true}) {
                putAndDrop(fx.port(), "/.hg/lfs/objects/" + oid, "", new S09HeavyTest.Gen(GIB), GIB, GIB / 2, reset);
                assertThat(waitForNoStrays(fx.repo.resolve(".hg/store/lfs/objects"), false)).as("끊긴 뒤 임시 파일 reset=" + reset).isEmpty();
                assertThat(Files.exists(S09Support.objectFile(fx.repo, oid))).as("온전하지 않은 객체가 남지 않음 reset=" + reset).isFalse();
            }
            S09HeavyTest.Reply put = S09HeavyTest.request(fx.port(), "PUT", "/.hg/lfs/objects/" + oid, "", new S09HeavyTest.Gen(GIB), GIB, false, false);
            assertThat(put.status()).isEqualTo(201);
            Path file = S09Support.objectFile(fx.repo, oid);
            assertThat(Files.size(file)).isEqualTo(GIB);
            assertThat(fileDigest("SHA-256", file)).isEqualTo(oid);
            assertThat(S09Support.strays(fx.repo.resolve(".hg/store/lfs/objects"))).isEmpty();
        }
    }

    @Test
    void anInterruptedGiBLargefilePutLeavesNothingAndARetrySucceeds() throws Exception {
        String sha = S09HeavyTest.digest("SHA-1", new S09HeavyTest.Gen(GIB));
        try (S09Fx fx = S09Fx.start("large", RC)) {
            for (boolean reset : new boolean[] {false, true}) {
                putAndDrop(fx.port(), "/?cmd=putlfile&sha=" + sha, "Content-Type: application/mercurial-0.1\r\n", new S09HeavyTest.Gen(GIB), GIB, GIB / 2, reset);
                assertThat(waitForNoStrays(fx.repo.resolve(".hg/largefiles"), true)).as("끊긴 뒤 임시 파일 reset=" + reset).isEmpty();
                assertThat(Files.exists(fx.repo.resolve(".hg/largefiles").resolve(sha))).as("온전하지 않은 객체가 남지 않음 reset=" + reset).isFalse();
            }
            S09HeavyTest.Reply put = S09HeavyTest.request(fx.port(), "POST", "/?cmd=putlfile&sha=" + sha, "Content-Type: application/mercurial-0.1\r\n",
                    new S09HeavyTest.Gen(GIB), GIB, false, false);
            assertThat(put.status()).isEqualTo(200);
            Path file = fx.repo.resolve(".hg/largefiles").resolve(sha);
            assertThat(Files.size(file)).isEqualTo(GIB);
            assertThat(fileDigest("SHA-1", file)).isEqualTo(sha);
        }
    }

    /** Two connections upload 1 GiB each at the same time; equal {@code seeds} mean the same object. */
    private static int[] concurrentLfs(S09Fx fx, long seedA, long seedB, String oidA, String oidB) throws Exception {
        ExecutorService ex = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch go = new CountDownLatch(1);
            Future<S09HeavyTest.Reply> a = ex.submit(() -> {
                go.await();
                return S09HeavyTest.request(fx.port(), "PUT", "/.hg/lfs/objects/" + oidA, "", new S09HeavyTest.Gen(GIB, seedA), GIB, false, false);
            });
            Future<S09HeavyTest.Reply> b = ex.submit(() -> {
                go.await();
                return S09HeavyTest.request(fx.port(), "PUT", "/.hg/lfs/objects/" + oidB, "", new S09HeavyTest.Gen(GIB, seedB), GIB, false, false);
            });
            go.countDown();
            return new int[] {a.get(900, TimeUnit.SECONDS).status(), b.get(900, TimeUnit.SECONDS).status()};
        } finally {
            ex.shutdownNow();
        }
    }

    @Test
    void twoConnectionsPuttingTheSameGiBLfsObjectLeaveOneIntactObject() throws Exception {
        String oid = S09HeavyTest.digest("SHA-256", new S09HeavyTest.Gen(GIB, 5));
        try (S09Fx fx = S09Fx.start("lfs", RC)) {
            int[] st = concurrentLfs(fx, 5, 5, oid, oid);
            assertThat(st[0]).as("첫 연결").isIn(200, 201);
            assertThat(st[1]).as("둘째 연결").isIn(200, 201);
            Path file = S09Support.objectFile(fx.repo, oid);
            assertThat(Files.size(file)).isEqualTo(GIB);
            assertThat(fileDigest("SHA-256", file)).isEqualTo(oid);
            assertThat(waitForNoStrays(fx.repo.resolve(".hg/store/lfs/objects"), false)).isEmpty();
        }
    }

    private static Future<S09HeavyTest.Reply> putLargefile(ExecutorService ex, CountDownLatch go, int port, String sha, long seed) {
        return ex.submit(() -> {
            go.await();
            return S09HeavyTest.request(port, "POST", "/?cmd=putlfile&sha=" + sha, "Content-Type: application/mercurial-0.1\r\n",
                    new S09HeavyTest.Gen(GIB, seed), GIB, false, false);
        });
    }

    /** Concurrent largefile uploads with the same sha and with different shas. */
    @Test
    void concurrentGiBLargefilePutsLeaveIntactObjects() throws Exception {
        String a = S09HeavyTest.digest("SHA-1", new S09HeavyTest.Gen(GIB, 21));
        String b = S09HeavyTest.digest("SHA-1", new S09HeavyTest.Gen(GIB, 22));
        try (S09Fx fx = S09Fx.start("large", RC)) {
            for (Object[] pair : new Object[][] {{a, 21L, a, 21L}, {a, 21L, b, 22L}}) {
                Files.deleteIfExists(fx.repo.resolve(".hg/largefiles").resolve(a));
                ExecutorService ex = Executors.newFixedThreadPool(2);
                try {
                    CountDownLatch go = new CountDownLatch(1);
                    var x = putLargefile(ex, go, fx.port(), (String) pair[0], (Long) pair[1]);
                    var y = putLargefile(ex, go, fx.port(), (String) pair[2], (Long) pair[3]);
                    go.countDown();
                    assertThat(x.get(900, TimeUnit.SECONDS).status()).isEqualTo(200);
                    assertThat(y.get(900, TimeUnit.SECONDS).status()).isEqualTo(200);
                } finally {
                    ex.shutdownNow();
                }
                for (String sha : List.of((String) pair[0], (String) pair[2])) {
                    Path file = fx.repo.resolve(".hg/largefiles").resolve(sha);
                    assertThat(Files.size(file)).isEqualTo(GIB);
                    assertThat(fileDigest("SHA-1", file)).isEqualTo(sha);
                }
                assertThat(waitForNoStrays(fx.repo.resolve(".hg/largefiles"), true)).isEmpty();
            }
        }
    }

    /**
     * A 1 GiB LFS PUT on a real servlet container (Tomcat, Jetty). After a drop at the halfway point, and after the
     * container is closed mid-upload, neither an object nor a temporary file remains, and restarting the container and
     * uploading again succeeds.
     */
    @ParameterizedTest
    @ValueSource(strings = {"tomcat", "jetty"})
    void aRealContainerLeavesNothingAfterADropOrAServerStopAndAcceptsARetry(String kind) throws Exception {
        String oid = S09HeavyTest.digest("SHA-256", new S09HeavyTest.Gen(GIB, 31));
        try (S09Fx fx = S09Fx.start("lfs", RC)) {
            Path objects = fx.repo.resolve(".hg/store/lfs/objects");
            jakarta.servlet.http.HttpServlet servlet = servlet(fx);
            try (ContainerHost host = host(kind, servlet, fx.work)) {
                putAndDrop(host.port(), "/.hg/lfs/objects/" + oid, "", new S09HeavyTest.Gen(GIB, 31), GIB, GIB / 2, true);
                assertThat(waitForNoStrays(objects, false)).isEmpty();
                assertThat(Files.exists(S09Support.objectFile(fx.repo, oid))).isFalse();
            }
            // Close the server mid-upload: shut the container down while a half-sent connection is still open
            ContainerHost stopping = host(kind, servlet(fx), fx.work);
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), stopping.port())) {
                OutputStream out = s.getOutputStream();
                out.write(("PUT /.hg/lfs/objects/" + oid + " HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: " + GIB + "\r\n\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1));
                S09HeavyTest.Gen body = new S09HeavyTest.Gen(GIB, 31);
                byte[] buf = new byte[1 << 16];
                for (long sent = 0; sent < GIB / 2; ) {
                    int n = body.read(buf, 0, buf.length);
                    out.write(buf, 0, n);
                    sent += n;
                }
                out.flush();
                assertThat(S09Support.strays(objects)).as("올리는 중의 임시 파일").isNotEmpty();
                stopping.close();
                assertThat(waitForNoStrays(objects, false)).isEmpty();
                assertThat(Files.exists(S09Support.objectFile(fx.repo, oid))).isFalse();
            }
            try (ContainerHost host = host(kind, servlet(fx), fx.work)) {
                S09HeavyTest.Reply put = S09HeavyTest.request(host.port(), "PUT", "/.hg/lfs/objects/" + oid, "", new S09HeavyTest.Gen(GIB, 31),
                        GIB, false, false);
                assertThat(put.status()).isEqualTo(201);
                assertThat(Files.size(S09Support.objectFile(fx.repo, oid))).isEqualTo(GIB);
                assertThat(fileDigest("SHA-256", S09Support.objectFile(fx.repo, oid))).isEqualTo(oid);
            }
        }
    }

    private static jakarta.servlet.http.HttpServlet servlet(S09Fx fx) {
        io.github.search5.hg4j.server.HgHttpServer server = S06HttpVectorTest.buildServer(fx.hg, java.util.Map.of("enforce", 1L, "anon", 1L));
        return new jakarta.servlet.http.HttpServlet() {
            private static final long serialVersionUID = 1L;

            @Override
            protected void service(jakarta.servlet.http.HttpServletRequest req, jakarta.servlet.http.HttpServletResponse res)
                    throws IOException {
                server.service(req, res);
            }
        };
    }

    private static ContainerHost host(String kind, jakarta.servlet.http.HttpServlet servlet, Path work) throws Exception {
        return kind.equals("tomcat")
                ? ContainerHost.tomcat(servlet, Files.createTempDirectory(work, "tc"), ContainerHost.DEFAULT_HEADER_LIMIT)
                : ContainerHost.jetty(servlet, ContainerHost.DEFAULT_HEADER_LIMIT);
    }

    @Test
    void twoConnectionsPuttingDifferentGiBLfsObjectsLeaveTwoIntactObjects() throws Exception {
        String a = S09HeavyTest.digest("SHA-256", new S09HeavyTest.Gen(GIB, 11));
        String b = S09HeavyTest.digest("SHA-256", new S09HeavyTest.Gen(GIB, 12));
        assertThat(a).isNotEqualTo(b);
        try (S09Fx fx = S09Fx.start("lfs", RC)) {
            int[] st = concurrentLfs(fx, 11, 12, a, b);
            assertThat(st).containsExactly(201, 201);
            for (String oid : List.of(a, b)) {
                Path file = S09Support.objectFile(fx.repo, oid);
                assertThat(Files.size(file)).isEqualTo(GIB);
                assertThat(fileDigest("SHA-256", file)).isEqualTo(oid);
            }
            assertThat(waitForNoStrays(fx.repo.resolve(".hg/store/lfs/objects"), false)).isEmpty();
        }
    }
}
