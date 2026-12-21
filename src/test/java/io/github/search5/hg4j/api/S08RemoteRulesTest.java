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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgAddressRejectedException;
import io.github.search5.hg4j.errors.HgAuthException;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgTransportException;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.Credentials;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S08 원격 pull 의 구현 시험 항목(정답 없음, 명세 문장에서 만든 시험): R-115(마감, 취소, 읽기 제한), R-116(끝없는 응답), R-30, R-31,
 * R-31a(주소 검사와 redirect), R-23, R-24(자격). 가짜 원격은 JDK 서버로 시험 안에서 만든다.
 */
class S08RemoteRulesTest {
    private static RepoBundle repos;
    private Path work;
    private final List<HttpServer> servers = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        synchronized (S08RemoteRulesTest.class) {
            if (repos == null) {
                repos = Vectors.bundle("S08", "repos.tar.xz");
            }
        }
        work = SafeFiles.newTempDir("s08rr-");
        S08VectorTest.copyTree(repos.master().resolve("empty"), work.resolve("dst"));
    }

    @AfterEach
    void tearDown() throws IOException {
        servers.forEach(s -> s.stop(0));
        SafeFiles.deleteTree(work);
    }

    private interface Handler {
        void handle(HttpExchange h, String cmd) throws IOException;
    }

    private HttpServer serve(Handler handler) throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        }));
        s.createContext("/", h -> {
            String q = h.getRequestURI().getRawQuery();
            String cmd = q == null ? "" : q.replaceFirst("^cmd=", "").replaceFirst("&.*", "");
            try {
                handler.handle(h, cmd);
            } catch (IOException e) {
                // 클라이언트가 끊음
            } finally {
                h.close();
            }
        });
        s.start();
        servers.add(s);
        return s;
    }

    private static final String CAPS = "batch branchmap getbundle known lookup pushkey bundle2=HG20%0Alistkeys";

    private static void text(HttpExchange h, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.ISO_8859_1);
        h.getResponseHeaders().add("Content-Type", "application/mercurial-0.1");
        h.sendResponseHeaders(200, b.length == 0 ? -1 : b.length);
        if (b.length > 0) {
            h.getResponseBody().write(b);
        }
    }

    private static String url(HttpServer s) {
        return "http://127.0.0.1:" + s.getAddress().getPort() + "/";
    }

    private Hg open(AddressPolicy policy, HgLimits limits) throws Exception {
        HgEnvironment.Builder eb = HgEnvironment.builder().addressPolicy(policy);
        if (limits != null) {
            eb.limits(limits);
        }
        return Hg.open(work.resolve("dst"), OpenOptions.defaults().environment(eb.build()));
    }

    private static AddressPolicy allowLoopback() {
        return AddressPolicy.builder().allow("127.0.0.1").build();
    }

    private void assertUntouched() throws IOException {
        assertThat(work.resolve("dst/.hg/store/00changelog.i")).satisfiesAnyOf(p -> assertThat(p).doesNotExist(),
                p -> assertThat(Files.size(p)).isZero());
        try (var s = Files.list(work.resolve("dst/.hg"))) {
            assertThat(s.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("pull-") || n.equals("journal")).toList())
                    .isEmpty();
        }
    }

    // ---- R-116: 끝없는 응답에는 상한이 있다
    @Test
    void anEndlessAnswerStopsAtTheResponseLimit() throws Exception {
        HttpServer s = serve((h, cmd) -> {
            if (cmd.equals("capabilities")) {
                text(h, CAPS);
                return;
            }
            h.getResponseHeaders().add("Content-Type", "application/mercurial-0.1");
            h.sendResponseHeaders(200, 0); // 길이를 모르는 흐름
            OutputStream o = h.getResponseBody();
            byte[] chunk = "0000000000000000000000000000000000000000 ".repeat(1000).getBytes(StandardCharsets.ISO_8859_1);
            while (true) {
                o.write(chunk);
            }
        });
        HgLimits limits = HgLimits.builder().remoteResponseBufferMaxBytes(64 * 1024).build();
        long t0 = System.nanoTime();
        try (Hg h = open(allowLoopback(), limits)) {
            assertThatThrownBy(() -> h.pull().setSource(url(s)).call()).isInstanceOf(HgLimitException.class);
        }
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(20));
        assertUntouched();
    }

    // ---- R-30, R-87: 원격이 정한 clone bundle 주소도 검사한다
    @Test
    void aCloneBundleUrlToAMetadataAddressIsRefused() throws Exception {
        AtomicInteger bundleRequests = new AtomicInteger();
        HttpServer s = serve((h, cmd) -> {
            if (cmd.equals("capabilities")) {
                text(h, CAPS + " clonebundles_manifest");
            } else if (cmd.equals("clonebundles_manifest")) {
                text(h, "http://169.254.169.254/latest/x.hg BUNDLESPEC=gzip-v2\n");
            } else {
                bundleRequests.incrementAndGet();
                text(h, "");
            }
        });
        long t0 = System.nanoTime();
        try (Hg h = open(allowLoopback(), null)) {
            assertThatThrownBy(() -> h.pull().setSource(url(s)).call()).isInstanceOf(HgAddressRejectedException.class);
        }
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(10));
        assertUntouched();
    }

    @Test
    void cloneBundlesCanBeSwitchedOff() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer s = serve((h, cmd) -> {
            seen.add(cmd);
            if (cmd.equals("capabilities")) {
                text(h, CAPS + " clonebundles_manifest");
            } else {
                text(h, "");
            }
        });
        try (Hg h = open(allowLoopback(), null)) {
            try {
                h.pull().setSource(url(s)).setUseCloneBundles(false).call();
            } catch (Exception expected) {
                // 이어지는 요청에는 이 가짜 서버가 답하지 못한다
            }
        }
        assertThat(seen).doesNotContain("clonebundles_manifest");
    }

    // ---- R-114: 응용이 받는 총 바이트 상한을 줄 수 있다
    @Test
    void theTotalReceiveLimitStopsTheTransfer() throws Exception {
        HttpServer s = serve((h, cmd) -> {
            if (cmd.equals("capabilities")) {
                text(h, CAPS);
                return;
            }
            h.getResponseHeaders().add("Content-Type", "application/mercurial-0.1");
            h.sendResponseHeaders(200, 0);
            OutputStream o = h.getResponseBody();
            byte[] chunk = new byte[8192];
            java.util.Arrays.fill(chunk, (byte) '0');
            while (true) {
                o.write(chunk);
            }
        });
        try (Hg h = open(allowLoopback(), null)) {
            assertThatThrownBy(() -> h.pull().setSource(url(s)).setMaxReceiveBytes(100_000L).call())
                    .isInstanceOf(HgLimitException.class);
        }
        assertUntouched();
    }

    // ---- HgLimits.receiveMaxBytes 는 명령의 setMaxReceiveBytes 를 안 줬을 때의 기본이다
    @Test
    void theEnvironmentReceiveLimitIsTheDefaultAndTheCommandSetterWins() throws Exception {
        HttpServer s = serve((h, cmd) -> {
            if (cmd.equals("capabilities")) {
                text(h, CAPS);
                return;
            }
            h.getResponseHeaders().add("Content-Type", "application/mercurial-0.1");
            h.sendResponseHeaders(200, 0);
            OutputStream o = h.getResponseBody();
            byte[] chunk = new byte[8192];
            java.util.Arrays.fill(chunk, (byte) '0');
            try {
                for (int i = 0; i < 400; i++) { // 약 3 MB 에서 끝난다
                    o.write(chunk);
                }
            } catch (IOException closed) {
                // 받는 쪽이 끊었다
            }
        });
        HgLimits limits = HgLimits.builder().receiveMaxBytes(100_000L).build();
        try (Hg h = open(allowLoopback(), limits)) {
            assertThatThrownBy(() -> h.pull().setSource(url(s)).call()).isInstanceOf(HgLimitException.class);
            // 명령에 준 값이 환경의 값을 이긴다: 넉넉히 주면 한도 예외가 아니다
            try {
                h.pull().setSource(url(s)).setMaxReceiveBytes(1L << 30).call();
            } catch (HgLimitException tooSmall) {
                throw new AssertionError("명령의 값이 환경의 값을 이겨야 한다", tooSmall);
            } catch (Exception other) {
                // 가짜 서버의 본문은 형식이 아니므로 다른 오류로 끝나도 된다
            }
        }
        assertUntouched();
    }

    // ---- HgLimits.connectTimeout 은 연결이 안 되는 원격을 그 시간 안에 끝낸다
    @Test
    void theConnectTimeoutEndsAConnectionThatNeverCompletes() throws Exception {
        try (java.net.ServerSocket full = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            List<java.net.Socket> fillers = new java.util.ArrayList<>();
            try {
                // 받는 줄(backlog)을 채워 다음 연결이 SYN 단계에서 멈추게 한다
                for (int i = 0; i < 4; i++) {
                    java.net.Socket f = new java.net.Socket();
                    try {
                        f.connect(new java.net.InetSocketAddress("127.0.0.1", full.getLocalPort()), 300);
                        fillers.add(f);
                    } catch (IOException filled) {
                        f.close();
                        break;
                    }
                }
                HgLimits limits = HgLimits.builder().connectTimeout(Duration.ofSeconds(1)).readTimeout(Duration.ofSeconds(30)).build();
                long t0 = System.nanoTime();
                try (Hg h = open(allowLoopback(), limits)) {
                    assertThatThrownBy(() -> h.pull().setSource("http://127.0.0.1:" + full.getLocalPort() + "/").call())
                            .isInstanceOf(io.github.search5.hg4j.errors.HgException.class);
                }
                assertThat(Duration.ofNanos(System.nanoTime() - t0)).as("연결 시간 제한(1초) 안에 끝난다").isLessThan(Duration.ofSeconds(15));
                assertUntouched();
            } finally {
                for (java.net.Socket f : fillers) {
                    f.close();
                }
            }
        }
    }

    // ---- R-116 (D-25): 원격의 오류 글(application/hg-error)은 상한(기본 64 MiB)까지 전부 읽어 글에 담는다(hg 는 200 KB 를 끝까지 출력함)
    @Test
    void aLargeRemoteErrorTextIsReadInFullUpToTheLimit() throws Exception {
        HttpServer s = serve((h, cmd) -> {
            h.getResponseHeaders().add("Content-Type", "application/hg-error");
            byte[] big = "e".repeat(200_000).getBytes(StandardCharsets.US_ASCII);
            h.sendResponseHeaders(200, big.length);
            try (OutputStream o = h.getResponseBody()) {
                o.write(big);
            }
        });
        try (Hg h = open(allowLoopback(), null)) {
            assertThatThrownBy(() -> h.pull().setSource(url(s)).call()).isInstanceOf(HgTransportException.class)
                    .satisfies(e -> assertThat(e.getMessage()).contains("e".repeat(200_000)));
        }
        assertUntouched();
    }

    @Test
    void aRemoteErrorTextBeyondTheLimitEndsWithALimitErrorInsteadOfBeingBuffered() throws Exception {
        HttpServer s = serve((h, cmd) -> {
            h.getResponseHeaders().add("Content-Type", "application/hg-error");
            byte[] big = "e".repeat(300_000).getBytes(StandardCharsets.US_ASCII);
            h.sendResponseHeaders(200, big.length);
            try (OutputStream o = h.getResponseBody()) {
                o.write(big);
            } catch (IOException closed) {
                // 받는 쪽이 일부만 읽고 끊었다
            }
        });
        HgLimits limits = HgLimits.builder().remoteResponseBufferMaxBytes(64 * 1024).build();
        try (Hg h = open(allowLoopback(), limits)) {
            assertThatThrownBy(() -> h.pull().setSource(url(s)).call()).isInstanceOf(HgLimitException.class)
                    .satisfies(e -> assertThat(e.getMessage().length()).isLessThan(1024));
        }
        assertUntouched();
    }

    // ---- R-115: 조금씩 보내는 원격은 작업 전체의 마감 시간으로 끝낸다
    @Test
    void aTrickleIsEndedByTheDeadline() throws Exception {
        AtomicBoolean stop = new AtomicBoolean();
        HttpServer s = serve((h, cmd) -> {
            h.getResponseHeaders().add("Content-Type", "application/mercurial-0.1");
            h.sendResponseHeaders(200, 0);
            OutputStream o = h.getResponseBody();
            while (!stop.get()) {
                o.write('x'); // 한 바이트씩
                o.flush();
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        long t0 = System.nanoTime();
        try (Hg h = open(allowLoopback(), HgLimits.builder().readTimeout(Duration.ofSeconds(30)).build())) {
            assertThatThrownBy(() -> h.pull().setSource(url(s)).setTimeout(Duration.ofSeconds(2)).call())
                    .isInstanceOf(HgCancelledException.class).satisfies(e -> assertThat(((HgCancelledException) e).kind())
                            .isEqualTo(HgErrorKind.TIMEOUT));
        } finally {
            stop.set(true);
        }
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(10));
        assertUntouched();
    }

    // ---- R-115: 읽기 하나의 제한(연결은 되나 답이 없음)
    @Test
    void aStalledReadHitsTheReadTimeout() throws Exception {
        AtomicBoolean stop = new AtomicBoolean();
        HttpServer s = serve((h, cmd) -> {
            h.getResponseHeaders().add("Content-Type", "application/mercurial-0.1");
            h.sendResponseHeaders(200, 0);
            h.getResponseBody().write("x".getBytes(StandardCharsets.ISO_8859_1));
            h.getResponseBody().flush();
            while (!stop.get()) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        long t0 = System.nanoTime();
        try (Hg h = open(allowLoopback(), HgLimits.builder().readTimeout(Duration.ofSeconds(1)).build())) {
            assertThatThrownBy(() -> h.pull().setSource(url(s)).call()).isInstanceOf(HgCancelledException.class);
        } finally {
            stop.set(true);
        }
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(15));
    }

    // ---- R-16a: 시간 제한 0 이나 음수는 무한이 아니라 거절, 아주 짧은 값은 곧 실패
    @Test
    void zeroOrNegativeTimeoutsAreRejectedBeforeConnecting() throws Exception {
        AtomicBoolean asked = new AtomicBoolean();
        HttpServer s = serve((h, cmd) -> asked.set(true));
        for (Duration d : new Duration[] {Duration.ZERO, Duration.ofSeconds(-1)}) {
            try (Hg h = open(allowLoopback(), null)) {
                assertThatThrownBy(() -> h.pull().setSource(url(s)).setTimeout(d)).isInstanceOf(IllegalArgumentException.class);
            }
            assertThatThrownBy(() -> HgLimits.builder().readTimeout(d).build()).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> HgLimits.builder().connectTimeout(d).build()).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(asked).isFalse();
        assertUntouched();
    }

    @Test
    void aSubMillisecondReadTimeoutIsNotUnlimited() throws Exception {
        AtomicBoolean stop = new AtomicBoolean();
        HttpServer s = serve((h, cmd) -> {
            h.getResponseHeaders().add("Content-Type", "application/mercurial-0.1");
            h.sendResponseHeaders(200, 0);
            h.getResponseBody().flush();
            while (!stop.get()) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        long t0 = System.nanoTime();
        try (Hg h = open(allowLoopback(), HgLimits.builder().readTimeout(Duration.ofNanos(1)).build())) {
            assertThatThrownBy(() -> h.pull().setSource(url(s)).call()).isInstanceOf(io.github.search5.hg4j.errors.HgException.class);
        } finally {
            stop.set(true);
        }
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(15));
        assertUntouched();
    }

    // ---- R-115: 취소는 읽기에 막혀 있는 중에도 듣는다
    @Test
    void cancellationIsHeardWhileBlockedOnARead() throws Exception {
        AtomicBoolean stop = new AtomicBoolean();
        AtomicBoolean cancel = new AtomicBoolean();
        HttpServer s = serve((h, cmd) -> {
            h.getResponseHeaders().add("Content-Type", "application/mercurial-0.1");
            h.sendResponseHeaders(200, 0);
            h.getResponseBody().flush();
            while (!stop.get()) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
            cancel.set(true);
        });
        t.start();
        long t0 = System.nanoTime();
        try (Hg h = open(allowLoopback(), HgLimits.builder().readTimeout(Duration.ofSeconds(60)).build())) {
            HgProgressMonitor mon = cancel::get;
            assertThatThrownBy(() -> h.pull().setSource(url(s)).setProgressMonitor(mon).call())
                    .isInstanceOf(HgCancelledException.class).satisfies(e -> assertThat(((HgCancelledException) e).kind())
                            .isEqualTo(HgErrorKind.CANCELLED));
        } finally {
            stop.set(true);
        }
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(10));
        assertUntouched();
    }

    // ---- R-30: 응용이 아무 설정도 하지 않으면 loopback 에 접속하지 않는다
    @Test
    void loopbackIsNotContactedByDefault() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer s = serve((h, cmd) -> {
            hits.incrementAndGet();
            text(h, CAPS);
        });
        try (Hg h = open(AddressPolicy.defaults(), null)) {
            assertThatThrownBy(() -> h.pull().setSource(url(s)).call()).isInstanceOf(HgAddressRejectedException.class);
        }
        assertThat(hits.get()).isZero();
    }

    // ---- R-30, R-31: 허용한 첫 주소에서 거절 대상으로 가는 redirect 도 막는다
    @Test
    void aRedirectToAMetadataAddressIsRefusedBeforeConnecting() throws Exception {
        HttpServer s = serve((h, cmd) -> {
            h.getResponseHeaders().add("Location", "http://169.254.169.254/latest/meta-data/?cmd=" + cmd);
            h.sendResponseHeaders(302, -1);
        });
        try (Hg h = open(allowLoopback(), null)) {
            assertThatThrownBy(() -> h.pull().setSource(url(s)).call()).isInstanceOf(HgAddressRejectedException.class);
        }
        assertUntouched();
    }

    @Test
    void redirectsToFileAndOtherSchemesAreRefused() throws Exception {
        for (String loc : new String[] {"file:///etc/passwd", "ssh://127.0.0.1/x", "ftp://127.0.0.1/x", "/etc/passwd"}) {
            HttpServer s = serve((h, cmd) -> {
                h.getResponseHeaders().add("Location", loc);
                h.sendResponseHeaders(302, -1);
            });
            try (Hg h = open(allowLoopback(), null)) {
                assertThatThrownBy(() -> h.pull().setSource(url(s)).call()).as(loc).isInstanceOf(HgTransportException.class);
            }
        }
    }

    @Test
    void anEndlessRedirectLoopStopsAtTen() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer s = serve((h, cmd) -> {
            hits.incrementAndGet();
            h.getResponseHeaders().add("Location", "/x/?cmd=" + cmd);
            h.sendResponseHeaders(302, -1);
        });
        try (Hg h = open(allowLoopback(), null)) {
            assertThatThrownBy(() -> h.pull().setSource(url(s)).call()).isInstanceOf(HgTransportException.class)
                    .hasMessageContaining("redirect");
        }
        assertThat(hits.get()).isLessThanOrEqualTo(11);
    }

    @Test
    void aRedirectWithADifferentQueryIsNotFollowed() throws Exception {
        AtomicInteger second = new AtomicInteger();
        HttpServer b = serve((h, cmd) -> {
            second.incrementAndGet();
            text(h, CAPS);
        });
        HttpServer a = serve((h, cmd) -> {
            h.getResponseHeaders().add("Location", url(b) + "?cmd=listkeys&namespace=bookmarks");
            h.sendResponseHeaders(302, -1);
        });
        try (Hg h = open(allowLoopback(), null)) {
            assertThatThrownBy(() -> h.pull().setSource(url(a)).call()).isInstanceOf(HgTransportException.class);
        }
        assertThat(second.get()).isZero();
    }

    // ---- R-24: 다른 origin 으로 자격을 옮기지 않는다
    @Test
    void credentialsAreNotSentToAnotherOrigin() throws Exception {
        List<String> seenAtB = new CopyOnWriteArrayList<>();
        HttpServer b = serve((h, cmd) -> {
            seenAtB.add(String.valueOf(h.getRequestHeaders().getFirst("Authorization")));
            h.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"b\"");
            h.sendResponseHeaders(401, -1);
        });
        HttpServer a = serve((h, cmd) -> {
            if (h.getRequestHeaders().getFirst("Authorization") == null) {
                h.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"a\"");
                h.sendResponseHeaders(401, -1);
                return;
            }
            h.getResponseHeaders().add("Location", url(b) + "?cmd=" + cmd);
            h.sendResponseHeaders(302, -1);
        });
        try (Hg h = open(allowLoopback(), null)) {
            assertThatThrownBy(() -> h.pull().setSource(url(a))
                    .setCredentials(Credentials.password("u", "s3cret-Pw!x".toCharArray())).call())
                    .isInstanceOf(HgAuthException.class).satisfies(e -> assertThat(e.getMessage()).doesNotContain("s3cret"));
        }
        assertThat(seenAtB).isNotEmpty().allMatch(v -> v.equals("null"));
    }

    // ---- R3b2-04: 실제 hg 7.2 는 301, 302, 303, 307, 308 만 따르고 300, 304, 305, 306 은 HTTP 오류로 끝낸다(2026-12-04 관찰)
    @Test
    void onlyTheFiveRedirectCodesAreFollowedLikeHg() throws Exception {
        for (int code : new int[] {300, 301, 302, 303, 304, 305, 306, 307, 308}) {
            AtomicInteger target = new AtomicInteger();
            HttpServer t = serve((h, cmd) -> {
                target.incrementAndGet();
                h.sendResponseHeaders(404, -1);
            });
            HttpServer s = serve((h, cmd) -> {
                h.getResponseHeaders().add("Location", url(t) + "?cmd=" + cmd);
                h.sendResponseHeaders(code, -1);
            });
            try (Hg h = open(allowLoopback(), null)) {
                assertThatThrownBy(() -> h.pull().setSource(url(s)).call()).as("status " + code).isInstanceOf(HgTransportException.class)
                        .hasMessageContaining("HTTP Error " + (List.of(301, 302, 303, 307, 308).contains(code) ? 404 : code));
            }
            assertThat(target.get()).as("status " + code).isEqualTo(List.of(301, 302, 303, 307, 308).contains(code) ? 1 : 0);
        }
    }

    // ---- R3b2-04, 05: Location 의 모양. 여럿이면 첫째, 비어 있으면 같은 주소 고리, 없으면 오류, 대문자 scheme 은 같은 origin
    @Test
    void locationShapesFollowHgOrStopSafely() throws Exception {
        AtomicInteger first = new AtomicInteger();
        AtomicInteger second = new AtomicInteger();
        HttpServer t = serve((h, cmd) -> {
            if (h.getRequestURI().getPath().equals("/one/")) {
                first.incrementAndGet();
            } else {
                second.incrementAndGet();
            }
            h.sendResponseHeaders(404, -1);
        });
        HttpServer s = serve((h, cmd) -> {
            h.getResponseHeaders().add("Location", "HTTP://127.0.0.1:" + t.getAddress().getPort() + "/one/?cmd=" + cmd);
            h.getResponseHeaders().add("Location", url(t) + "two/?cmd=" + cmd);
            h.sendResponseHeaders(302, -1);
        });
        try (Hg h = open(allowLoopback(), null)) {
            assertThatThrownBy(() -> h.pull().setSource(url(s)).call()).hasMessageContaining("HTTP Error 404");
        }
        assertThat(first.get()).isEqualTo(1);
        assertThat(second.get()).isZero();
        HttpServer none = serve((h, cmd) -> h.sendResponseHeaders(302, -1));
        try (Hg h = open(allowLoopback(), null)) {
            assertThatThrownBy(() -> h.pull().setSource(url(none)).call()).isInstanceOf(HgTransportException.class)
                    .hasMessageContaining("HTTP Error 302: Found");
        }
        AtomicInteger loop = new AtomicInteger();
        HttpServer empty = serve((h, cmd) -> {
            loop.incrementAndGet();
            h.getResponseHeaders().add("Location", "");
            h.sendResponseHeaders(302, -1);
        });
        try (Hg h = open(allowLoopback(), null)) {
            assertThatThrownBy(() -> h.pull().setSource(url(empty)).call()).isInstanceOf(HgTransportException.class);
        }
        assertThat(loop.get()).isBetween(2, 12);
    }

    // ---- R3b2-03: 응답 content-type 과 상태 코드의 분류(실제 hg 7.2 관찰, 2026-12-04)
    @Test
    void contentTypeAndStatusAreClassifiedLikeHg() throws Exception {
        String[][] cases = {
            {"application/mercurial-0.1; charset=x", "broken Content-Type"},
            {"application/mercurial-0.1;", "broken Content-Type"},
            {"application/mercurial-0.x", "broken Content-Type"},
            {"application/mercurial-0.", "broken Content-Type"},
            {"application/mercurial-.1", "broken Content-Type"},
            {"application/mercurial-0.9", "uses newer protocol 0.9"},
            {"application/mercurial-1.0", "uses newer protocol 1.0"},
            {"application/mercurial-0", "uses newer protocol 0"},
            {"application/mercurial-0.3", "uses newer protocol 0.3"},
            {"application/mercurial-0.1.1", "uses newer protocol 0.1.1"},
            {"APPLICATION/MERCURIAL-0.1", "does not appear to be an hg repository"},
            {"text/plain", "does not appear to be an hg repository"},
            {"application/hg-error; x", "remote error"},
        };
        for (String[] c : cases) {
            HttpServer s = serve((h, cmd) -> {
                h.getResponseHeaders().add("Content-Type", c[0]);
                byte[] b = "batch branchmap".getBytes(StandardCharsets.ISO_8859_1);
                h.sendResponseHeaders(200, b.length);
                h.getResponseBody().write(b);
            });
            try (Hg h = open(allowLoopback(), null)) {
                assertThatThrownBy(() -> h.pull().setSource(url(s)).call()).as(c[0]).hasMessageContaining(c[1]);
            }
        }
        // 2xx 는 모두 성공으로 보고(본문이 틀려 다른 오류로 끝남), 3xx 와 4xx 와 5xx 는 HTTP 오류
        for (int code : new int[] {201, 204, 206}) {
            HttpServer s = serve((h, cmd) -> {
                h.getResponseHeaders().add("Content-Type", "application/mercurial-0.1");
                h.sendResponseHeaders(code, -1);
            });
            try (Hg h = open(allowLoopback(), null)) {
                try {
                    h.pull().setSource(url(s)).call();
                } catch (RuntimeException | io.github.search5.hg4j.errors.HgException e) {
                    assertThat(String.valueOf(e.getMessage())).as("status " + code).doesNotContain("HTTP Error");
                }
            }
        }
        for (int code : new int[] {400, 405, 410, 502, 503, 504}) {
            HttpServer s = serve((h, cmd) -> h.sendResponseHeaders(code, -1));
            try (Hg h = open(allowLoopback(), null)) {
                assertThatThrownBy(() -> h.pull().setSource(url(s)).call()).as("status " + code).hasMessageContaining("HTTP Error " + code);
            }
        }
        assertUntouched();
    }

    // ---- [auth] 설정의 자격은 401 뒤에 붙고, 조건이 안 맞으면 붙지 않는다(실제 hg 7.2 관찰과 같은 규칙)
    @Test
    void theAuthSectionSuppliesCredentialsAfterA401OnlyWhenTheEntryApplies() throws Exception {
        String basic = "Basic " + java.util.Base64.getEncoder().encodeToString("cu:cpw-Zq1".getBytes(StandardCharsets.UTF_8));
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer s = serve((h, cmd) -> {
            String a = h.getRequestHeaders().getFirst("Authorization");
            seen.add(String.valueOf(a));
            if (!basic.equals(a)) {
                h.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"r\"");
                h.sendResponseHeaders(401, -1);
                return;
            }
            text(h, CAPS);
        });
        int port = s.getAddress().getPort();
        String[][] cases = {
            // 항목, 쓰이는가
            {"http://127.0.0.1:" + port, "yes"},
            {"127.0.0.1:" + port + "|http", "yes"},
            {"127.0.0.1:" + port, "no"}, // schemes 의 기본은 https
            {"127.0.0.1:" + port + "|https", "no"},
            {"*|http", "yes"},
            {"*", "no"},
            {"http://127.0.0.1", "no"}, // scheme 이 있으면 host 와 port 가 같아야 한다
            {"http://127.0.0.1:" + (port + 1), "no"},
        };
        for (String[] c : cases) {
            seen.clear();
            String[] pp = c[0].split("\\|");
            HgEnvironment.Builder eb = HgEnvironment.builder().addressPolicy(allowLoopback()).configOverride("auth", "x.prefix", pp[0])
                    .configOverride("auth", "x.username", "cu").configOverride("auth", "x.password", "cpw-Zq1");
            if (pp.length > 1) {
                eb.configOverride("auth", "x.schemes", pp[1]);
            }
            try (Hg h = Hg.open(work.resolve("dst"), OpenOptions.defaults().environment(eb.build()))) {
                try {
                    h.pull().setSource(url(s)).call();
                } catch (HgAuthException e) {
                    assertThat(c[1]).as(c[0]).isEqualTo("no");
                    assertThat(seen).as(c[0]).allMatch(v -> v.equals("null"));
                    continue;
                } catch (Exception other) {
                    // 인증 뒤에 이 가짜 서버가 못 답함
                }
                assertThat(c[1]).as(c[0]).isEqualTo("yes");
                assertThat(seen).as(c[0]).contains(basic);
            }
        }
    }

    // ---- CredentialsProvider 는 401 뒤에만 불리고 응용이 준 자격이 있으면 부르지 않는다
    @Test
    void theCredentialsProviderIsAskedOnlyAfterA401AndNotWhenCredentialsAreGiven() throws Exception {
        String basic = "Basic " + java.util.Base64.getEncoder().encodeToString("pu:ppw".getBytes(StandardCharsets.UTF_8));
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer s = serve((h, cmd) -> {
            String a = h.getRequestHeaders().getFirst("Authorization");
            seen.add(String.valueOf(a));
            if (!basic.equals(a)) {
                h.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"r\"");
                h.sendResponseHeaders(401, -1);
                return;
            }
            text(h, CAPS);
        });
        List<io.github.search5.hg4j.transport.RemoteAddress> asked = new CopyOnWriteArrayList<>();
        try (Hg h = open(allowLoopback(), null)) {
            try {
                h.pull().setSource(url(s)).setCredentialsProvider(addr -> {
                    asked.add(addr);
                    return Credentials.password("pu", "ppw".toCharArray());
                }).call();
            } catch (Exception afterAuth) {
                // 인증 뒤에 이 가짜 서버가 못 답함
            }
            assertThat(asked).isNotEmpty();
            assertThat(asked.get(0).host()).isEqualTo("127.0.0.1");
            assertThat(asked.get(0).port()).isEqualTo(s.getAddress().getPort());
            assertThat(asked.get(0).scheme()).isEqualTo("http");
            assertThat(seen.get(0)).as("첫 요청은 인증 없이").isEqualTo("null");
            assertThat(seen).contains(basic);
            // 공급자가 null 을 주면 인증 실패
            asked.clear();
            assertThatThrownBy(() -> h.pull().setSource(url(s)).setCredentialsProvider(addr -> {
                asked.add(addr);
                return null;
            }).call()).isInstanceOf(HgAuthException.class);
            assertThat(asked).isNotEmpty();
            // 고정 자격이 있으면 공급자는 부르지 않는다
            asked.clear();
            try {
                h.pull().setSource(url(s)).setCredentials(Credentials.password("pu", "ppw".toCharArray()))
                        .setCredentialsProvider(addr -> {
                            asked.add(addr);
                            return Credentials.password("other", "x".toCharArray());
                        }).call();
            } catch (Exception afterAuth) {
                // 인증 뒤에 이 가짜 서버가 못 답함
            }
            assertThat(asked).isEmpty();
        }
    }

    // ---- [auth] username 의 환경 변수는 HgEnvironment 의 환경 맵으로 펼친다(password 는 펼치지 않는다; 실제 hg 7.2 관찰)
    @Test
    void theAuthUsernameExpandsVariablesFromTheEnvironmentMap() throws Exception {
        String basic = "Basic " + java.util.Base64.getEncoder().encodeToString("env-user:$AUTHPW".getBytes(StandardCharsets.UTF_8));
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer s = serve((h, cmd) -> {
            String a = h.getRequestHeaders().getFirst("Authorization");
            seen.add(String.valueOf(a));
            if (!basic.equals(a)) {
                h.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"r\"");
                h.sendResponseHeaders(401, -1);
                return;
            }
            text(h, CAPS);
        });
        HgEnvironment env = HgEnvironment.builder().addressPolicy(allowLoopback())
                .environmentVariables(java.util.Map.of("AUTHU", "env-user", "AUTHPW", "must-not-be-used"))
                .configOverride("auth", "x.prefix", "http://127.0.0.1:" + s.getAddress().getPort())
                .configOverride("auth", "x.username", "${AUTHU}").configOverride("auth", "x.password", "$AUTHPW").build();
        try (Hg h = Hg.open(work.resolve("dst"), OpenOptions.defaults().environment(env))) {
            try {
                h.pull().setSource(url(s)).call();
            } catch (Exception afterAuth) {
                // 인증 뒤에 이 가짜 서버가 못 답함
            }
            assertThat(seen).contains(basic);
        }
    }

    // ---- R3b2-07: 401 과 407 머리의 이상한 모양은 멈추지 않고 안전하게 끝난다(실제 hg 7.2 는 Bearer, Negotiate, nonce 없는 Digest 에서 예외로 죽음)
    @Test
    void oddChallengeHeadersEndAsAuthOrTransportFailuresAndNeverLeakTheSecret() throws Exception {
        String[][] challenges = {
            {}, {"Bearer x"}, {"Negotiate"}, {"Basic"}, {"basic realm=\"r\""}, {"Digest realm=\"r\""},
            {"Digest realm=\"r\", nonce=\"abc\", algorithm=FOO, qop=\"auth\""}, {"Digest realm=\"r\", nonce=\"abc\", qop=\"weird\""},
            {"Bearer x", "Basic realm=\"r\""}, {"Basic realm=\"r\"", "Digest realm=\"r\", nonce=\"abc\", qop=\"auth\""},
        };
        for (String[] ch : challenges) {
            AtomicInteger hits = new AtomicInteger();
            HttpServer s = serve((h, cmd) -> {
                hits.incrementAndGet();
                for (String c : ch) {
                    h.getResponseHeaders().add("WWW-Authenticate", c);
                }
                h.sendResponseHeaders(401, -1);
            });
            try (Hg h = open(allowLoopback(), null)) {
                assertThatThrownBy(() -> h.pull().setSource(url(s))
                        .setCredentials(Credentials.password("u", "s3cret-Pw!x".toCharArray())).call())
                        .as(String.join(" | ", ch)).isInstanceOfAny(HgAuthException.class, HgTransportException.class)
                        .satisfies(e -> assertThat(e.getMessage()).doesNotContain("s3cret"));
            }
            assertThat(hits.get()).as(String.join(" | ", ch)).isBetween(1, 4);
        }
        HttpServer proxyAuth = serve((h, cmd) -> {
            h.getResponseHeaders().add("Proxy-Authenticate", "Basic realm=\"p\"");
            h.sendResponseHeaders(407, -1);
        });
        try (Hg h = open(allowLoopback(), null)) {
            assertThatThrownBy(() -> h.pull().setSource(url(proxyAuth)).call()).isInstanceOf(HgTransportException.class)
                    .hasMessageContaining("proxy");
        }
    }

    // ---- R3b2-21: scheme 대소문자와 앞뒤 공백. 실제 hg 7.2 는 대문자 scheme(HTTP://, FILE:), 앞 공백, 빈 주소를 URL 이 아닌 경로로 본다
    @Test
    void addressEdgesAreNotUrlsAndNeverConnectNorEscapeTheRemoteOnlySwitch() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer s = serve((h, cmd) -> {
            hits.incrementAndGet();
            h.sendResponseHeaders(404, -1);
        });
        String base = url(s);
        String[] odd = {"HTTP" + base.substring(4), "Http" + base.substring(4), " " + base, "FILE:///etc", "File:///etc", " /etc", "", "   ",
            "\t" + base};
        for (String src : odd) {
            try (Hg h = open(allowLoopback(), null)) {
                assertThatThrownBy(() -> h.pull().setSource(src).call()).as("[" + src + "]").isInstanceOfAny(HgAddressRejectedException.class,
                        HgTransportException.class, io.github.search5.hg4j.errors.HgRejectedException.class,
                        io.github.search5.hg4j.errors.HgRepositoryException.class, IllegalArgumentException.class);
            }
        }
        assertThat(hits.get()).as("대문자 scheme 과 공백 주소는 연결하지 않는다").isZero();
        assertUntouched();
    }

    // ---- R3b2-05: 같은 IP 라도 이름이 다르거나 표기가 다르면 다른 origin 이다(hg 7.2 는 이때도 자격을 보내지만 우리는 보내지 않는다)
    @Test
    void credentialsStayWithTheExactOriginEvenForTheSameAddressInAnotherSpelling() throws Exception {
        for (String host : new String[] {"localhost", "[::ffff:127.0.0.1]", "127.1"}) {
            List<String> seen = new CopyOnWriteArrayList<>();
            HttpServer t = serve((h, cmd) -> {
                seen.add(String.valueOf(h.getRequestHeaders().getFirst("Authorization")));
                h.sendResponseHeaders(404, -1);
            });
            HttpServer a = serve((h, cmd) -> {
                if (h.getRequestHeaders().getFirst("Authorization") == null) {
                    h.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"a\"");
                    h.sendResponseHeaders(401, -1);
                    return;
                }
                h.getResponseHeaders().add("Location", "http://" + host + ":" + t.getAddress().getPort() + "/?cmd=" + cmd);
                h.sendResponseHeaders(302, -1);
            });
            AddressPolicy any = AddressPolicy.builder().allow("127.0.0.1").allow("::ffff:127.0.0.1").build();
            try (Hg h = open(any, null)) {
                try {
                    h.pull().setSource(url(a)).setCredentials(Credentials.password("u", "pw1".toCharArray())).call();
                } catch (Exception expected) {
                    // 404 나 주소 거절: 이 시험은 자격이 새지 않는지만 본다
                }
            }
            assertThat(seen).as(host).allMatch(v -> v.equals("null"));
        }
    }

    // ---- R-23: 비밀번호는 오류 글과 저장소 파일 어디에도 남지 않는다
    @Test
    void thePasswordLeavesNoTrace() throws Exception {
        HttpServer s = serve((h, cmd) -> {
            h.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"a\"");
            h.sendResponseHeaders(401, -1);
        });
        String u = "http://usr:p%40ssw0rd-QQ@127.0.0.1:" + s.getAddress().getPort() + "/";
        try (Hg h = open(allowLoopback(), null)) {
            assertThatThrownBy(() -> h.pull().setSource(u).call()).isInstanceOf(HgAuthException.class)
                    .satisfies(e -> assertThat(e.toString()).doesNotContain("p@ssw0rd").doesNotContain("p%40ssw0rd"));
        }
        try (var walk = Files.walk(work.resolve("dst/.hg"))) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                assertThat(new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1)).doesNotContain("p@ssw0rd-QQ")
                        .doesNotContain("p%40ssw0rd-QQ");
            }
        }
        assertThat(Credentials.password("u", "s3cret".toCharArray()).toString()).doesNotContain("s3cret");
    }

    // ---- R-21: Digest 인증
    @Test
    void digestAuthenticationIsAnswered() throws Exception {
        AtomicInteger good = new AtomicInteger();
        AtomicInteger bad = new AtomicInteger();
        String nonce = "dcd98b7102dd2f0e8b11d0f600bfb0c093";
        HttpServer s = serve((h, cmd) -> {
            String a = h.getRequestHeaders().getFirst("Authorization");
            if (a != null && a.startsWith("Digest ") && digestOk(a, h.getRequestMethod(), h.getRequestURI().toString(), nonce)) {
                good.incrementAndGet();
                text(h, CAPS);
                return;
            }
            if (a != null) {
                bad.incrementAndGet();
            }
            h.getResponseHeaders().add("WWW-Authenticate", "Digest realm=\"r\", qop=\"auth\", nonce=\"" + nonce + "\", opaque=\"op\", algorithm=MD5");
            h.sendResponseHeaders(401, -1);
        });
        try (Hg h = open(allowLoopback(), null)) {
            try {
                h.pull().setSource(url(s)).setCredentials(Credentials.password("Mufasa", "Circle Of Life".toCharArray())).call();
            } catch (Exception expected) {
                // 이어지는 요청에는 이 가짜 서버가 답하지 못한다: 이 시험은 인증만 본다
            }
        }
        assertThat(good.get()).isGreaterThanOrEqualTo(1);
        assertThat(bad.get()).isZero();
    }

    private static boolean digestOk(String header, String method, String uri, String nonce) {
        java.util.Map<String, String> m = new java.util.HashMap<>();
        java.util.regex.Matcher mt = java.util.regex.Pattern.compile("([a-z]+)=(\"([^\"]*)\"|[^,\\s]*)").matcher(header.substring(7));
        while (mt.find()) {
            m.put(mt.group(1), mt.group(3) != null ? mt.group(3) : mt.group(2));
        }
        java.security.MessageDigest md;
        try {
            md = java.security.MessageDigest.getInstance("MD5");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        java.util.function.Function<String, String> h = x -> java.util.HexFormat.of().formatHex(md.digest(x.getBytes(StandardCharsets.UTF_8)));
        String ha1 = h.apply("Mufasa:r:Circle Of Life");
        String ha2 = h.apply(method + ":" + m.get("uri"));
        String want = h.apply(ha1 + ":" + nonce + ":" + m.get("nc") + ":" + m.get("cnonce") + ":auth:" + ha2);
        return want.equals(m.get("response")) && m.get("nonce").equals(nonce) && "Mufasa".equals(m.get("username"))
                && uri.endsWith(m.get("uri"));
    }

    // ---- R-88: stream 은 기본으로 쓰지 않는다
    @Test
    void streamIsNotUsedUnlessAsked() throws Exception {
        HttpServer s = serve((h, cmd) -> text(h, CAPS + " stream-preferred"));
        try (Hg h = open(allowLoopback(), null)) {
            assertThatThrownBy(() -> h.pull().setSource(url(s)).setStream(true).call()).isNotNull();
        }
    }
}
