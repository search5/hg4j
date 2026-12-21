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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgLimits;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Runs {@code HgHttpServer} on real servlet containers (S06 section 12: request body after a refusal, 100-continue and request header limits on real Tomcat and Jetty).
 * Subclasses choose the container. Every test uses a temporary directory and an ephemeral port on 127.0.0.1; some also drive real hg binaries (7.2 and Rust 7.2.4) as black boxes.
 */
abstract class ContainerRulesTest {
    abstract ContainerFx.Maker maker();

    private static final String ZERO = "0".repeat(40);

    /**
     * V09 request shapes on a real container: with two {@code X-HgProto-1} headers the first value wins (as observed in hg), a bad compression level setting yields
     * 500 (S06 4.2), and a {@code batch} of 100,000 commands is answered in full (hg answers all of them too).
     */
    @Test
    void duplicateProtoHeadersBadLevelAndALargeBatch() throws Exception {
        try (ContainerFx fx = ContainerFx.linear(maker(), null, 0)) {
            String get = "/?cmd=getbundle&common=" + ZERO + "&bundlecaps=HG20";
            String zlib = "0.1 0.2 comp=zlib";
            String zstd = "0.1 0.2 comp=zstd";
            for (String[] c : new String[][] {{zlib, zstd, "\4zlib"}, {zstd, zlib, "\4zstd"}, {"0.2", "comp=zstd", "\4zlib"}}) {
                RawHttp.Response r = RawHttp.send(fx.port(), "GET", get,
                        List.of(new String[] {"X-HgProto-1", c[0]}, new String[] {"X-HgProto-1", c[1]}), null);
                assertThat(r.status()).isEqualTo(200);
                assertThat(r.text()).as(c[0] + " / " + c[1]).startsWith(c[2]);
            }
            Files.writeString(fx.repo.resolve(".hg/hgrc"), "[server]\nzliblevel = 99\n", java.nio.file.StandardOpenOption.APPEND);
            assertThat(RawHttp.send(fx.port(), "GET", get, List.<String[]>of(new String[] {"X-HgProto-1", zlib}), null).status())
                    .isEqualTo(500);
            assertThat(RawHttp.send(fx.port(), "GET", get, List.<String[]>of(new String[] {"X-HgProto-1", zstd}), null).status())
                    .isEqualTo(200);
            int n = 100_001; // just over 100,000
            byte[] args = ("cmds=" + "heads+%3B".repeat(n - 1) + "heads+").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            RawHttp.Response r = RawHttp.send(fx.port(), "POST", "/?cmd=batch",
                    List.<String[]>of(new String[] {"X-HgArgs-Post", String.valueOf(args.length)}), args);
            assertThat(r.status()).isEqualTo(200);
            assertThat(r.text().chars().filter(ch -> ch == ';').count()).isEqualTo(n - 1);
        }
    }

    // ------------------------------------------------------------------ exchange with real hg clients

    private static void clean(S06Scenes.Run r, String what) {
        assertThat(r.code()).as(what + "\n" + r.out() + r.err()).isZero();
        String all = r.out() + r.err();
        assertThat(all).as(what).doesNotContain("Traceback").doesNotContain("abort:").doesNotContain("warning:");
    }

    private void exchange(String hgBinary) throws Exception {
        try (ContainerFx fx = ContainerFx.linear(maker(), null, 0)) {
            Path dir = fx.dir;
            String url = fx.url("alice");
            Path one = dir.resolve("one");
            Path two = dir.resolve("two");
            S06Scenes.Run r = ContainerFx.hg(hgBinary, dir, dir, "clone", url, one.toString());
            clean(r, "clone");
            assertThat(r.out() + r.err()).contains("added 5 changesets");
            clean(ContainerFx.hg(hgBinary, dir, dir, "clone", url, two.toString()), "second clone");
            Files.writeString(one.resolve("new1"), "new1\n");
            clean(ContainerFx.hg(hgBinary, dir, one, "-R", one.toString(), "commit", "-Am", "new1", "-d", "0 0", "-q"), "commit");
            r = ContainerFx.hg(hgBinary, dir, one, "-R", one.toString(), "push", "-f", url);
            clean(r, "push");
            assertThat(r.out() + r.err()).contains("added 1 changesets with 1 changes to 1 files");
            clean(ContainerFx.hg(hgBinary, dir, two, "-R", two.toString(), "pull", url), "pull");
            clean(ContainerFx.hg(hgBinary, dir, dir, "identify", url), "identify");
            r = ContainerFx.hg(hgBinary, dir, one, "-R", one.toString(), "incoming", url);
            assertThat(r.out()).contains("no changes found");
            S06Scenes.Run log = S06Scenes.hg(S06Scenes.HG, dir, null, List.of("-R", fx.repo.toString(), "log", "-T", "{desc} "), 60);
            assertThat(log.out()).contains("new1");
            for (Path p : List.of(fx.repo, one, two)) {
                S06Scenes.Run v = S06Scenes.hg(S06Scenes.HG, dir, null, List.of("-R", p.toString(), "verify", "-q"), 120);
                assertThat(v.code()).as(p + " verify\n" + v.out() + v.err()).isZero();
            }
            assertThat(fx.app.failures).isEmpty();
        }
    }

    @Test
    void realHg72ClonePullPushIdentifyIncomingThroughTheContainer() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        exchange(S06Scenes.HG);
    }

    @Test
    void rustHg724ClonePullPushIdentifyIncomingThroughTheContainer() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG_RUST))).isTrue();
        exchange(S06Scenes.HG_RUST);
    }

    // ------------------------------------------------------------------ request body after a refusal (T-23)

    private static void writeRandom(Path file, int bytes) throws IOException {
        byte[] b = new byte[bytes];
        new Random(3).nextBytes(b);
        Files.write(file, b);
    }

    private void rejectedBigPush(String hgBinary) throws Exception {
        try (ContainerFx fx = ContainerFx.linear(maker(), null, 0)) {
            Path dir = fx.dir;
            Path one = dir.resolve("one");
            clean(ContainerFx.hg(hgBinary, dir, dir, "clone", fx.url(), one.toString()), "clone");
            writeRandom(one.resolve("big"), 3 << 20);
            clean(ContainerFx.hg(hgBinary, dir, one, "-R", one.toString(), "commit", "-Am", "big", "-d", "0 0", "-q"), "commit");
            String before = S06Scenes.stateHash(fx.repo);
            // read-only user: refused with 403 without reading the body
            S06Scenes.Run r = ContainerFx.hg(hgBinary, dir, one, "-R", one.toString(), "push", "-f", fx.url("bob"));
            String all = r.out() + r.err();
            assertThat(r.code()).as(all).isNotZero();
            assertThat(all).as("상태가 클라이언트에 전달됨").contains("abort: HTTP Error 403").doesNotContain("Broken pipe")
                    .doesNotContain("reset");
            // anonymous user: refused with 401 and the client reports missing credentials
            r = ContainerFx.hg(hgBinary, dir, one, "-R", one.toString(), "push", "-f", fx.url());
            all = r.out() + r.err();
            assertThat(r.code()).as(all).isNotZero();
            assertThat(all.toLowerCase()).as("401 이 전달됨").containsAnyOf("authorization", "authenticat").doesNotContain("broken pipe").doesNotContain("reset by peer");
            assertThat(S06Scenes.stateHash(fx.repo)).as("거절된 쓰기 뒤 저장소 불변").isEqualTo(before);
            // the container keeps serving normally afterwards
            clean(ContainerFx.hg(hgBinary, dir, one, "-R", one.toString(), "push", "-f", fx.url("alice")), "정상 push");
            assertThat(fx.app.failures).isEmpty();
        }
    }

    @Test
    void rejectedWriteWithAMultiMiBBodyStillDeliversTheStatusToRealHg() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        rejectedBigPush(S06Scenes.HG);
    }

    @Test
    void rejectedWriteWithAMultiMiBBodyStillDeliversTheStatusToRustHg() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG_RUST))).isTrue();
        rejectedBigPush(S06Scenes.HG_RUST);
    }

    /** Large bodies of several sizes sent over a raw socket still let the client read the refusal status and leave the repository unchanged. */
    @Test
    void rawRejectedUnbundleBodiesOfManySizesStillAnswerWithTheStatus() throws Exception {
        try (ContainerFx fx = ContainerFx.linear(maker(), null, 0)) {
            String before = S06Scenes.stateHash(fx.repo);
            String bob = "Basic " + Base64.getEncoder().encodeToString("bob:pw".getBytes(StandardCharsets.UTF_8));
            for (int mib : new int[] {0, 1, 3, 9, 40}) {
                byte[] body = new byte[mib << 20];
                new Random(mib).nextBytes(body);
                RawHttp.Response r = RawHttp.send(fx.port(), "POST", "/?cmd=unbundle&heads=666f726365",
                        List.<String[]>of(new String[] {"Content-Type", "application/mercurial-0.1"}, new String[] {"Authorization", bob}), body);
                System.out.println("[" + getClass().getSimpleName() + "] 거절된 unbundle 몸통 " + mib + " MiB -> 상태 " + r.status());
                assertThat(r.status()).as(mib + " MiB, 읽기 전용 사용자").isEqualTo(403);
                r = RawHttp.send(fx.port(), "POST", "/?cmd=unbundle&heads=666f726365",
                        List.<String[]>of(new String[] {"Content-Type", "application/mercurial-0.1"}), body);
                System.out.println("[" + getClass().getSimpleName() + "] 익명 unbundle 몸통 " + mib + " MiB -> 상태 " + r.status());
                assertThat(r.status()).as(mib + " MiB, 익명").isEqualTo(401);
            }
            assertThat(S06Scenes.stateHash(fx.repo)).isEqualTo(before);
            assertThat(fx.app.failures).isEmpty();
        }
    }

    // ------------------------------------------------------------------ Expect: 100-continue

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            b.write(c);
            byte[] a = b.toByteArray();
            int n = a.length;
            if (n >= 4 && a[n - 4] == '\r' && a[n - 3] == '\n' && a[n - 2] == '\r' && a[n - 1] == '\n') {
                break;
            }
        }
        return b.toString(StandardCharsets.ISO_8859_1);
    }

    /** Sends only the headers ({@code Expect: 100-continue}) and, if the first response is 100, sends the body and reads the final response. Returns whether 100 was seen together with the final response. */
    private record Expect(boolean sawContinue, int status, byte[] body) {}

    private static Expect expectContinue(int port, String method, String path, String auth, byte[] body) throws IOException {
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
            s.setSoTimeout(15000);
            StringBuilder h = new StringBuilder(method).append(" ").append(path).append(" HTTP/1.1\r\nHost: 127.0.0.1:").append(port)
                    .append("\r\nConnection: close\r\nExpect: 100-continue\r\nContent-Type: application/octet-stream\r\nContent-Length: ")
                    .append(body.length).append("\r\n");
            if (auth != null) {
                h.append("Authorization: ").append(auth).append("\r\n");
            }
            h.append("\r\n");
            s.getOutputStream().write(h.toString().getBytes(StandardCharsets.ISO_8859_1));
            s.getOutputStream().flush();
            String first = readHead(s.getInputStream());
            boolean cont = first.startsWith("HTTP/1.1 100");
            byte[] rest;
            if (cont) {
                try {
                    s.getOutputStream().write(body);
                    s.getOutputStream().flush();
                } catch (IOException e) {
                    // the server may already have answered and closed
                }
                rest = s.getInputStream().readAllBytes();
            } else {
                rest = (first + new String(s.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1)).getBytes(StandardCharsets.ISO_8859_1);
            }
            RawHttp.Response r = RawHttp.parse(rest);
            return new Expect(cont, r.status(), r.body());
        }
    }

    @Test
    void expect100ContinueIsAnsweredForAcceptedUploadsAndRejectedOnesGetTheirStatus() throws Exception {
        try (ContainerFx fx = ContainerFx.lfs(maker())) {
            byte[] content = new byte[2 << 20];
            new Random(5).nextBytes(content);
            String oid = S09Support.oid(content);
            String path = "/.hg/lfs/objects/" + oid;
            String alice = "Basic " + Base64.getEncoder().encodeToString("alice:pw".getBytes(StandardCharsets.UTF_8));
            String bob = "Basic " + Base64.getEncoder().encodeToString("bob:pw".getBytes(StandardCharsets.UTF_8));
            // refusal (read-only, anonymous): the body is never read, so the final status may arrive without a 100 or after one
            Expect ro = expectContinue(fx.port(), "PUT", path, bob, content);
            System.out.println("[" + getClass().getSimpleName() + "] Expect 읽기 전용 PUT: 100 확인=" + ro.sawContinue + " 상태=" + ro.status);
            assertThat(ro.status).isEqualTo(403);
            Expect anon = expectContinue(fx.port(), "PUT", path, null, content);
            System.out.println("[" + getClass().getSimpleName() + "] Expect 익명 PUT: 100 확인=" + anon.sawContinue + " 상태=" + anon.status);
            assertThat(anon.status).isEqualTo(401);
            assertThat(Files.exists(S09Support.objectFile(fx.repo, oid))).isFalse();
            // acceptance: the server intends to read the body, so the container sends 100 and the client then sends the body
            Expect ok = expectContinue(fx.port(), "PUT", path, alice, content);
            System.out.println("[" + getClass().getSimpleName() + "] Expect 정상 PUT: 100 확인=" + ok.sawContinue + " 상태=" + ok.status);
            assertThat(ok.sawContinue).as("받아들일 요청에는 100 을 보낸다").isTrue();
            assertThat(ok.status).isIn(200, 201);
            assertThat(Files.readAllBytes(S09Support.objectFile(fx.repo, oid))).isEqualTo(content);
            assertThat(fx.app.failures).isEmpty();
        }
    }

    // ------------------------------------------------------------------ PUT with neither length nor chunked encoding (S09 L-35)

    @Test
    void aPutWithNeitherLengthNorChunkedIsRejectedAndNothingIsStored() throws Exception {
        try (ContainerFx fx = ContainerFx.lfs(maker())) {
            byte[] content = "hello without length\n".getBytes(StandardCharsets.UTF_8);
            String oid = S09Support.oid(content);
            String alice = "Basic " + Base64.getEncoder().encodeToString("alice:pw".getBytes(StandardCharsets.UTF_8));
            for (String version : new String[] {"HTTP/1.1", "HTTP/1.0"}) {
                try (Socket s = new Socket(InetAddress.getLoopbackAddress(), fx.port())) {
                    s.setSoTimeout(15000);
                    String head = "PUT /.hg/lfs/objects/" + oid + " " + version + "\r\nHost: 127.0.0.1:" + fx.port()
                            + "\r\nConnection: close\r\nAuthorization: " + alice + "\r\n\r\n";
                    s.getOutputStream().write(head.getBytes(StandardCharsets.ISO_8859_1));
                    s.getOutputStream().write(content);
                    s.getOutputStream().flush();
                    s.shutdownOutput();
                    RawHttp.Response r = RawHttp.parse(s.getInputStream().readAllBytes());
                    System.out.println("[" + getClass().getSimpleName() + "] 길이 없는 PUT " + version + " -> 상태 " + r.status());
                    assertThat(r.status()).as(version).isIn(400, 411, 422);
                }
                assertThat(Files.exists(S09Support.objectFile(fx.repo, oid))).as(version + ": 저장하지 않음").isFalse();
            }
            // the same container still accepts a PUT that has a length
            RawHttp.Response ok = RawHttp.send(fx.port(), "PUT", "/.hg/lfs/objects/" + oid,
                    List.<String[]>of(new String[] {"Authorization", alice}), content);
            assertThat(ok.status()).isIn(200, 201);
            assertThat(Files.readAllBytes(S09Support.objectFile(fx.repo, oid))).isEqualTo(content);
            assertThat(fx.app.failures).isEmpty();
        }
    }

    @Test
    void aChunkedPutIsAcceptedByTheContainer() throws Exception {
        try (ContainerFx fx = ContainerFx.lfs(maker())) {
            byte[] content = "chunked body through a real container\n".getBytes(StandardCharsets.UTF_8);
            String oid = S09Support.oid(content);
            String alice = "Basic " + Base64.getEncoder().encodeToString("alice:pw".getBytes(StandardCharsets.UTF_8));
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            body.writeBytes(("10\r\n").getBytes());
            body.writeBytes(java.util.Arrays.copyOfRange(content, 0, 16));
            body.writeBytes(("\r\n" + Integer.toHexString(content.length - 16) + "\r\n").getBytes());
            body.writeBytes(java.util.Arrays.copyOfRange(content, 16, content.length));
            body.writeBytes("\r\n0\r\n\r\n".getBytes());
            RawHttp.Response r = RawHttp.send(fx.port(), "PUT", "/.hg/lfs/objects/" + oid,
                    List.<String[]>of(new String[] {"Authorization", alice}, new String[] {"Transfer-Encoding", "chunked"}), body.toByteArray());
            assertThat(r.status()).isIn(200, 201);
            assertThat(Files.readAllBytes(S09Support.objectFile(fx.repo, oid))).isEqualTo(content);
        }
    }

    // ------------------------------------------------------------------ addresses behind a proxy (S09 L-28)

    @Test
    void lfsBatchHrefFollowsTheRequestSchemeAndHostAndIgnoresForwardedHeaders() throws Exception {
        try (ContainerFx fx = ContainerFx.lfs(maker())) {
            byte[] content = "href check\n".getBytes(StandardCharsets.UTF_8);
            String oid = S09Support.oid(content);
            String alice = "Basic " + Base64.getEncoder().encodeToString("alice:pw".getBytes(StandardCharsets.UTF_8));
            String json = "{\"operation\":\"upload\",\"objects\":[{\"oid\":\"" + oid + "\",\"size\":" + content.length + "}]}";
            // send over a raw socket to control the Host header
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), fx.port())) {
                s.setSoTimeout(15000);
                byte[] jb = json.getBytes(StandardCharsets.UTF_8);
                String head = "POST /.git/info/lfs/objects/batch HTTP/1.1\r\nHost: hg.example.org:8443\r\nConnection: close\r\n"
                        + "X-Forwarded-Host: proxy.example.net\r\nX-Forwarded-Proto: https\r\nX-Forwarded-Port: 443\r\nX-Forwarded-Prefix: /pfx\r\n"
                        + "Forwarded: host=proxy.example.net;proto=https\r\nAuthorization: " + alice
                        + "\r\nAccept: application/vnd.git-lfs+json\r\nContent-Type: application/vnd.git-lfs+json\r\nContent-Length: "
                        + jb.length + "\r\n\r\n";
                s.getOutputStream().write(head.getBytes(StandardCharsets.ISO_8859_1));
                s.getOutputStream().write(jb);
                s.getOutputStream().flush();
                RawHttp.Response r = RawHttp.parse(s.getInputStream().readAllBytes());
                assertThat(r.status()).isEqualTo(200);
                String body = r.text();
                System.out.println("[" + getClass().getSimpleName() + "] batch 응답: " + body);
                assertThat(body).contains("\"href\":\"http://hg.example.org:8443/.hg/lfs/objects/" + oid + "\"")
                        .doesNotContain("proxy.example.net").doesNotContain("https://").doesNotContain("/pfx");
            }
        }
    }

    // ------------------------------------------------------------------ request header limits (S06 section 13)

    private static RawHttp.Response manyArgHeaders(int port, int count, int size) throws IOException {
        List<String[]> h = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            h.add(new String[] {"X-HgArg-" + i, "x".repeat(size)});
        }
        return RawHttp.send(port, "GET", "/?cmd=heads", h, null);
    }

    @Test
    void manyArgumentHeadersPassOnlyWhenTheContainerHeaderLimitIsWidened() throws Exception {
        try (ContainerFx narrow = ContainerFx.linear(maker(), null, 0)) {
            RawHttp.Response r = manyArgHeaders(narrow.port(), 20, 1000);
            System.out.println("[" + getClass().getSimpleName() + "] 기본 머리 한도에서 합 20 KB: 상태 " + r.status());
            assertThat(r.status()).as("기본 한도(8 KiB)를 넘는 머리는 컨테이너가 거절").isBetween(400, 499);
            r = manyArgHeaders(narrow.port(), 150, 1);
            System.out.println("[" + getClass().getSimpleName() + "] 기본 한도에서 머리 150 개(합은 작음): 상태 " + r.status());
            RawHttp.Response small = manyArgHeaders(narrow.port(), 3, 1000);
            System.out.println("[" + getClass().getSimpleName() + "] 합 3 KB: 상태 " + small.status() + " " + small.text());
            assertThat(small.status()).as("한도 안").isEqualTo(200);
        }
        try (ContainerFx wide = ContainerFx.linear(maker(), null, 256 * 1024)) {
            for (int n : new int[] {8, 20, 100}) {
                RawHttp.Response w = manyArgHeaders(wide.port(), n, 1000);
                System.out.println("[" + getClass().getSimpleName() + "] 넓힌 한도 " + n + " KB: 상태 " + w.status() + " " + w.header("Content-Type")
                        + " " + (w.text().length() > 100 ? w.text().substring(0, 100) : w.text()));
                assertThat(w.status()).as(n + " KB").isEqualTo(200);
            }
        }
    }

    // ------------------------------------------------------------------ concurrent requests and RequestGate

    @Test
    void manyConcurrentRequestsAllSucceedUnderTheDefaultGate() throws Exception {
        try (ContainerFx fx = ContainerFx.linear(maker(), null, 0)) {
            int threads = 16;
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            try {
                List<Future<Integer>> fs = new ArrayList<>();
                for (int t = 0; t < threads; t++) {
                    fs.add(pool.submit(() -> {
                        int bad = 0;
                        for (int i = 0; i < 10; i++) {
                            if (RawHttp.get(fx.port(), i % 2 == 0 ? "/?cmd=heads" : "/?cmd=capabilities").status() != 200) {
                                bad++;
                            }
                        }
                        return bad;
                    }));
                }
                for (Future<Integer> f : fs) {
                    assertThat(f.get(120, TimeUnit.SECONDS)).isZero();
                }
            } finally {
                pool.shutdownNow();
            }
            assertThat(fx.app.failures).isEmpty();
            assertThat(fx.app.started.get()).isEqualTo(threads * 10);
        }
    }

    private static final class Slow implements AutoCloseable {
        final Socket socket;

        Slow(int port, String path) throws IOException {
            socket = new Socket();
            socket.setReceiveBufferSize(4096);
            socket.connect(new java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), port));
            socket.setSoTimeout(15000);
            String head = "GET " + path + " HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(head.getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
        }

        /** Reads the start of the response and then stops reading (the server blocks while writing). */
        int readSome(int bytes) throws IOException {
            return socket.getInputStream().readNBytes(bytes).length;
        }

        /** Closes the connection with an RST, as a client that hangs up mid-response. */
        void reset() throws IOException {
            socket.setSoLinger(true, 0);
            socket.close();
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private static String bundleUrl(Path dir, Path repo) throws Exception {
        String tip = S06Scenes.hg(S06Scenes.HG, dir, null, List.of("-R", repo.toString(), "log", "-r", "tip", "-T", "{node}"), 60).out();
        return "/?cmd=getbundle&heads=" + tip + "&common=" + ZERO;
    }

    /** A large push refused by the gate without reading its body still shows the client a 503 rather than a broken connection. */
    @Test
    void aLargePushRefusedByTheWriteGateStillSeesTheStatus() throws Exception {
        HgLimits limits = HgLimits.builder().maxConcurrentWriteRequests(1).requestGateWait(Duration.ofMillis(300)).build();
        try (ContainerFx fx = ContainerFx.linear(maker(), limits, 0)) {
            Path one = fx.dir.resolve("one");
            clean(ContainerFx.hg(S06Scenes.HG, fx.dir, fx.dir, "clone", fx.url(), one.toString()), "clone");
            byte[] big = new byte[40 << 20];
            new java.util.Random(7).nextBytes(big);
            Files.write(one.resolve("big"), big);
            clean(ContainerFx.hg(S06Scenes.HG, fx.dir, one, "-R", one.toString(), "commit", "-Am", "big", "-d", "0 0", "-q"), "commit");
            try (java.net.Socket holder = new java.net.Socket(java.net.InetAddress.getLoopbackAddress(), fx.port())) {
                holder.getOutputStream().write(("POST /?cmd=unbundle HTTP/1.1\r\nHost: x\r\nAuthorization: Basic "
                        + java.util.Base64.getEncoder().encodeToString("alice:pw".getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                        + "\r\nX-HgArg-1: heads=666f726365\r\nContent-Type: application/mercurial-0.1\r\nContent-Length: 1000\r\n\r\n")
                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                holder.getOutputStream().flush();
                for (long end = System.nanoTime() + 10_000_000_000L; fx.app.inFlight.get() == 0 && System.nanoTime() < end;) {
                    Thread.sleep(20);
                }
                Thread.sleep(300);
                S06Scenes.Run r = ContainerFx.hg(S06Scenes.HG, fx.dir, one, "-R", one.toString(), "push", "-f", fx.url("alice"));
                String all = r.out() + r.err();
                assertThat(r.code()).as(all).isNotZero();
                assertThat(all).contains("HTTP Error 503").doesNotContain("Broken pipe").doesNotContain("reset by peer");
            }
        }
    }

    @Test
    void theGateRefusesWithRetryAfterWhileSlowReadersHoldThePermitsAndRecoversAfterTheyHangUp() throws Exception {
        HgLimits limits = HgLimits.builder().maxConcurrentRequests(2).maxConcurrentAnonymousRequests(2).requestGateWait(Duration.ofMillis(300)).build();
        try (ContainerFx fx = ContainerFx.big(maker(), limits, 24)) {
            String path = bundleUrl(fx.dir, fx.repo);
            Slow a = new Slow(fx.port(), path);
            Slow b = new Slow(fx.port(), path);
            try {
                assertThat(a.readSome(1024)).isEqualTo(1024);
                assertThat(b.readSome(1024)).isEqualTo(1024);
                RawHttp.Response third = RawHttp.get(fx.port(), "/?cmd=heads");
                assertThat(third.status()).as("두 허가를 느린 독자가 쥐고 있음").isEqualTo(503);
                assertThat(third.header("Retry-After")).isEqualTo("1");
                a.reset();
                b.reset();
            } finally {
                a.close();
                b.close();
            }
            assertThat(fx.awaitFinished(2 + 1, 30_000)).as("끊긴 요청의 서블릿 호출이 끝남").isTrue();
            for (int i = 0; i < 4; i++) {
                assertThat(RawHttp.get(fx.port(), "/?cmd=heads").status()).as("허가가 풀림 " + i).isEqualTo(200);
            }
            for (Throwable t : fx.app.failures) {
                assertThat(t).as("끊김 외의 예외 없음").isInstanceOf(IOException.class);
            }
            S06Scenes.Run v = S06Scenes.hg(S06Scenes.HG, fx.dir, null, List.of("-R", fx.repo.toString(), "verify", "-q"), 300);
            assertThat(v.code()).as(v.out() + v.err()).isZero();
        }
    }

    @Test
    void aClientHangingUpMidResponseFreesTheRequestAndLeavesTheRepositoryIntact() throws Exception {
        HgLimits limits = HgLimits.builder().maxConcurrentRequests(2).maxConcurrentAnonymousRequests(2).requestGateWait(Duration.ofMillis(300)).build();
        try (ContainerFx fx = ContainerFx.big(maker(), limits, 24)) {
            String before = S06Scenes.stateHash(fx.repo);
            String path = bundleUrl(fx.dir, fx.repo);
            for (int i = 0; i < 5; i++) {
                Slow s = new Slow(fx.port(), path);
                assertThat(s.readSome(64 * 1024)).isEqualTo(64 * 1024);
                s.reset();
            }
            assertThat(fx.awaitFinished(5, 60_000)).as("다섯 번 끊긴 요청의 호출이 모두 끝남").isTrue();
            System.out.println("[" + getClass().getSimpleName() + "] 끊긴 응답 5 건에서 서블릿이 받은 예외: " + fx.app.failures);
            for (Throwable t : fx.app.failures) {
                assertThat(t).as("끊김은 IOException 으로만 알림").isInstanceOf(IOException.class);
                assertThat(String.valueOf(t.getMessage())).doesNotContain("/home/").doesNotContain(fx.dir.toString());
            }
            for (int i = 0; i < 4; i++) {
                assertThat(RawHttp.get(fx.port(), "/?cmd=heads").status()).as("허가가 풀림 " + i).isEqualTo(200);
            }
            assertThat(S06Scenes.stateHash(fx.repo)).as("읽기 요청이 끊겨도 저장소 불변").isEqualTo(before);
            Path clone = fx.dir.resolve("clone");
            clean(ContainerFx.hg(S06Scenes.HG, fx.dir, fx.dir, "clone", "-U", fx.url(), clone.toString()), "끊긴 뒤의 정상 clone");
            S06Scenes.Run v = S06Scenes.hg(S06Scenes.HG, fx.dir, null, List.of("-R", clone.toString(), "verify", "-q"), 300);
            assertThat(v.code()).as(v.out() + v.err()).isZero();
        }
    }

    @Test
    void anInterruptedPushUploadLeavesNothingBehind() throws Exception {
        try (ContainerFx fx = ContainerFx.linear(maker(), null, 0)) {
            String before = S06Scenes.stateHash(fx.repo);
            String alice = "Basic " + Base64.getEncoder().encodeToString("alice:pw".getBytes(StandardCharsets.UTF_8));
            byte[] some = new byte[300 * 1024];
            new Random(1).nextBytes(some);
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), fx.port())) {
                String head = "POST /?cmd=unbundle&heads=666f726365 HTTP/1.1\r\nHost: 127.0.0.1:" + fx.port()
                        + "\r\nContent-Type: application/mercurial-0.1\r\nAuthorization: " + alice + "\r\nContent-Length: " + (8 << 20) + "\r\n\r\n";
                s.getOutputStream().write(head.getBytes(StandardCharsets.ISO_8859_1));
                s.getOutputStream().write(some);
                s.getOutputStream().flush();
                s.setSoLinger(true, 0);
            }
            assertThat(fx.awaitFinished(1, 30_000)).isTrue();
            assertThat(S06Scenes.stateHash(fx.repo)).isEqualTo(before);
            assertThat(RawHttp.get(fx.port(), "/?cmd=heads").status()).isEqualTo(200);
        }
    }

    private static Socket stalledUpload(int port, String requestLine) throws IOException {
        String alice = "Basic " + Base64.getEncoder().encodeToString("alice:pw".getBytes(StandardCharsets.UTF_8));
        Socket s = new Socket(InetAddress.getLoopbackAddress(), port);
        s.setSoTimeout(15000);
        String head = requestLine + " HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nContent-Type: application/mercurial-0.1\r\n"
                + "Authorization: " + alice + "\r\nContent-Length: " + (1 << 20) + "\r\n\r\nHG20";
        s.getOutputStream().write(head.getBytes(StandardCharsets.ISO_8859_1));
        s.getOutputStream().flush();
        return s;
    }

    @Test
    void aRealPushIsRefusedWith503WhileAStalledPushHoldsTheOnlyWritePermit() throws Exception {
        HgLimits limits = HgLimits.builder().maxConcurrentWriteRequests(1).requestGateWait(Duration.ofMillis(300)).build();
        try (ContainerFx fx = ContainerFx.linear(maker(), limits, 0)) {
            Path clone = fx.dir.resolve("clone");
            clean(ContainerFx.hg(S06Scenes.HG, fx.dir, fx.dir, "clone", fx.url(), clone.toString()), "clone");
            Files.writeString(clone.resolve("pushed.txt"), "x\n");
            clean(ContainerFx.hg(S06Scenes.HG, fx.dir, clone, "commit", "-A", "-m", "p", "-u", "u"), "commit");
            Socket holder = stalledUpload(fx.port(), "POST /?cmd=unbundle&heads=666f726365");
            try {
                Thread.sleep(1000);
                String before = S06Scenes.stateHash(fx.repo); // taken after the held request has created its temporary file
                S06Scenes.Run r = ContainerFx.hg(S06Scenes.HG, fx.dir, clone, "push", fx.url("alice"));
                System.out.println("[PushGate] 거절된 push: " + r.code() + " " + r.out() + r.err());
                assertThat(r.code()).isNotZero();
                assertThat(r.out() + r.err()).containsAnyOf("503", "server busy");
                assertThat(S06Scenes.stateHash(fx.repo)).isEqualTo(before);
            } finally {
                holder.setSoLinger(true, 0);
                holder.close();
            }
            Thread.sleep(1000);
            clean(ContainerFx.hg(S06Scenes.HG, fx.dir, clone, "push", fx.url("alice")), "허가가 풀린 뒤의 push");
        }
    }

    /** When the gate refuses the object upload of a real hg LFS client, the push fails with 503 and the server repository (objects included) is unchanged; once permits are released the same push succeeds. */
    @Test
    void aRealLfsClientSeesThe503OfTheUploadGate() throws Exception {
        HgLimits limits = HgLimits.builder().maxConcurrentUploadRequests(1).requestGateWait(Duration.ofMillis(300)).build();
        try (ContainerFx fx = ContainerFx.lfs(maker(), limits)) {
            String[] lfs = {"--config", "extensions.lfs=", "--config", "lfs.track=all()", "--config", "experimental.lfs.disableusercache=true"};
            java.util.function.Function<List<String>, String[]> with = a -> {
                List<String> all = new java.util.ArrayList<>(List.of(lfs));
                all.addAll(a);
                return all.toArray(String[]::new);
            };
            Path clone = fx.dir.resolve("clone");
            clean(ContainerFx.hg(S06Scenes.HG, fx.dir, fx.dir, with.apply(List.of("clone", fx.url(), clone.toString()))), "clone");
            for (int i = 0; i < 4; i++) {
                Files.writeString(clone.resolve("o" + i + ".bin"), "object " + i + "\n");
            }
            clean(ContainerFx.hg(S06Scenes.HG, fx.dir, clone, with.apply(List.of("commit", "-A", "-m", "p", "-u", "u"))), "commit");
            String before = S06Scenes.stateHash(fx.repo);
            Socket holder = stalledUpload(fx.port(), "PUT /.hg/lfs/objects/" + "a".repeat(64));
            try {
                Thread.sleep(1000);
                String held = S06Scenes.stateHash(fx.repo); // baseline that includes the temporary file created by the held upload
                S06Scenes.Run r = ContainerFx.hg(S06Scenes.HG, fx.dir, clone, with.apply(List.of("push", fx.url("alice"))));
                System.out.println("[LfsGate] 거절된 push: " + r.code() + " " + r.out() + r.err());
                assertThat(r.code()).isNotZero();
                assertThat(r.out() + r.err()).contains("503"); // the hg worker ends with an exception
                assertThat(S06Scenes.stateHash(fx.repo)).as("거절된 push 뒤 서버 저장소와 객체 불변(붙잡힌 업로드 이후 기준)").isEqualTo(held);
            } finally {
                holder.setSoLinger(true, 0);
                holder.close();
            }
            Thread.sleep(1000);
            S06Scenes.Run again = ContainerFx.hg(S06Scenes.HG, fx.dir, clone, with.apply(List.of("push", fx.url("alice"))));
            System.out.println("[LfsGate] 다시: " + again.code() + " " + again.out() + again.err());
            assertThat(again.code()).as("허가가 풀린 뒤의 push\n" + again.out() + again.err()).isZero();
            assertThat(S06Scenes.stateHash(fx.repo)).as("성공한 push 는 서버 저장소를 바꾼다").isNotEqualTo(before);
        }
    }

    @Test
    void objectUploadsHaveTheirOwnLimit() throws Exception {
        HgLimits limits = HgLimits.builder().maxConcurrentUploadRequests(1).requestGateWait(Duration.ofMillis(300)).build();
        try (ContainerFx fx = ContainerFx.lfs(maker(), limits)) {
            String path = "PUT /.hg/lfs/objects/" + "a".repeat(64);
            Socket holder = stalledUpload(fx.port(), path);
            try {
                Thread.sleep(1000);
                try (Socket second = stalledUpload(fx.port(), path)) {
                    String status = new String(second.getInputStream().readNBytes(12), StandardCharsets.ISO_8859_1);
                    assertThat(status).isEqualTo("HTTP/1.1 503");
                }
                assertThat(RawHttp.get(fx.port(), "/?cmd=heads").status()).isEqualTo(200);
                // putlfile uses the same upload permit
                Files.writeString(fx.repo.resolve(".hg/requires"), "largefiles\n", java.nio.file.StandardOpenOption.APPEND);
                try (Socket putlfile = stalledUpload(fx.port(), "POST /?cmd=putlfile&sha=" + "1".repeat(40))) {
                    String status = new String(putlfile.getInputStream().readNBytes(12), StandardCharsets.ISO_8859_1);
                    assertThat(status).isEqualTo("HTTP/1.1 503");
                }
            } finally {
                holder.setSoLinger(true, 0);
                holder.close();
            }
        }
    }
}
