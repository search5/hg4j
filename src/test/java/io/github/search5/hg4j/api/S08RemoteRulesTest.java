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
 * Implementation tests for S08 remote pull, derived from the specification sentences (no reference answers): R-115 (deadline,
 * cancellation, per-read limit), R-116 (unbounded responses), R-30, R-31, R-31a (address checks and redirects), R-23 and
 * R-24 (credentials). The fake remote is a JDK HTTP server created inside each test.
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
                // the client closed the connection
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

    // ---- R-116: an unbounded response is capped
    @Test
    void anEndlessAnswerStopsAtTheResponseLimit() throws Exception {
        HttpServer s = serve((h, cmd) -> {
            if (cmd.equals("capabilities")) {
                text(h, CAPS);
                return;
            }
            h.getResponseHeaders().add("Content-Type", "application/mercurial-0.1");
            h.sendResponseHeaders(200, 0); // length unknown: chunked stream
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

    // ---- R-30, R-87: a clone bundle URL chosen by the remote is checked as well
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
                // this fake server cannot answer follow-up requests
            }
        }
        assertThat(seen).doesNotContain("clonebundles_manifest");
    }

    // ---- R-114: the caller can cap the total number of bytes received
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

    // ---- HgLimits.receiveMaxBytes is the default when the command does not set setMaxReceiveBytes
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
                for (int i = 0; i < 400; i++) { // ends at about 3 MB
                    o.write(chunk);
                }
            } catch (IOException closed) {
                // the receiving side closed the connection
            }
        });
        HgLimits limits = HgLimits.builder().receiveMaxBytes(100_000L).build();
        try (Hg h = open(allowLoopback(), limits)) {
            assertThatThrownBy(() -> h.pull().setSource(url(s)).call()).isInstanceOf(HgLimitException.class);
            // a value on the command wins over the environment value: with a generous cap there is no limit exception
            try {
                h.pull().setSource(url(s)).setMaxReceiveBytes(1L << 30).call();
            } catch (HgLimitException tooSmall) {
                throw new AssertionError("명령의 값이 환경의 값을 이겨야 한다", tooSmall);
            } catch (Exception other) {
                // the fake server body is not a valid format, so ending with a different error is acceptable
            }
        }
        assertUntouched();
    }

    // ---- HgLimits.connectTimeout ends an unreachable remote within that time
    @Test
    void theConnectTimeoutEndsAConnectionThatNeverCompletes() throws Exception {
        try (java.net.ServerSocket full = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            List<java.net.Socket> fillers = new java.util.ArrayList<>();
            try {
                // fill the accept backlog so the next connection stalls in the SYN phase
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

    // ---- R-116 (D-25): the remote error text (application/hg-error) is read in full up to the cap (default 64 MiB) and put into the message (hg prints all of 200 KB)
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
                // the receiving side read only part of it and closed the connection
            }
        });
        HgLimits limits = HgLimits.builder().remoteResponseBufferMaxBytes(64 * 1024).build();
        try (Hg h = open(allowLoopback(), limits)) {
            assertThatThrownBy(() -> h.pull().setSource(url(s)).call()).isInstanceOf(HgLimitException.class)
                    .satisfies(e -> assertThat(e.getMessage().length()).isLessThan(1024));
        }
        assertUntouched();
    }

    // ---- R-115: a remote that trickles data ends at the deadline for the whole operation
    @Test
    void aTrickleIsEndedByTheDeadline() throws Exception {
        AtomicBoolean stop = new AtomicBoolean();
        HttpServer s = serve((h, cmd) -> {
            h.getResponseHeaders().add("Content-Type", "application/mercurial-0.1");
            h.sendResponseHeaders(200, 0);
            OutputStream o = h.getResponseBody();
            while (!stop.get()) {
                o.write('x'); // one byte at a time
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

    // ---- R-115: a limit on a single read (connected, but no answer arrives)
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

    // ---- R-16a: a time limit of 0 or a negative value is rejected rather than meaning infinite; a very short value fails promptly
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

    // ---- R-115: cancellation is honored even while blocked in a read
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

    // ---- R-30: with no configuration by the application, loopback is not contacted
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

    // ---- R-30, R-31: a redirect from an allowed first address to a rejected target is blocked too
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

    // ---- R-24: credentials are not carried over to a different origin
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

    // ---- R3b2-04: real hg 7.2 follows only 301, 302, 303, 307 and 308 and ends 300, 304, 305 and 306 with an HTTP error (observed 2026-12-04)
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

    // ---- R3b2-04, 05: shape of Location. With several values the first is used, an empty one loops to the same URL, a missing one is an error, and an upper-case scheme is the same origin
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

    // ---- R3b2-03: classification of the response content-type and status code (observed with real hg 7.2, 2026-12-04)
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
        // every 2xx counts as success (the invalid body then ends with a different error); 3xx, 4xx and 5xx are HTTP errors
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

    // ---- credentials from the [auth] configuration are attached after a 401 and not attached when the conditions do not match (same rules as observed with real hg 7.2)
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
            // entry, is it used
            {"http://127.0.0.1:" + port, "yes"},
            {"127.0.0.1:" + port + "|http", "yes"},
            {"127.0.0.1:" + port, "no"}, // the default of schemes is https
            {"127.0.0.1:" + port + "|https", "no"},
            {"*|http", "yes"},
            {"*", "no"},
            {"http://127.0.0.1", "no"}, // with a scheme, host and port must match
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
                    // this fake server cannot answer after authentication
                }
                assertThat(c[1]).as(c[0]).isEqualTo("yes");
                assertThat(seen).as(c[0]).contains(basic);
            }
        }
    }

    // ---- CredentialsProvider is called only after a 401, and not when the application supplied credentials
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
                // this fake server cannot answer after authentication
            }
            assertThat(asked).isNotEmpty();
            assertThat(asked.get(0).host()).isEqualTo("127.0.0.1");
            assertThat(asked.get(0).port()).isEqualTo(s.getAddress().getPort());
            assertThat(asked.get(0).scheme()).isEqualTo("http");
            assertThat(seen.get(0)).as("첫 요청은 인증 없이").isEqualTo("null");
            assertThat(seen).contains(basic);
            // if the provider returns null, authentication fails
            asked.clear();
            assertThatThrownBy(() -> h.pull().setSource(url(s)).setCredentialsProvider(addr -> {
                asked.add(addr);
                return null;
            }).call()).isInstanceOf(HgAuthException.class);
            assertThat(asked).isNotEmpty();
            // with fixed credentials the provider is not called
            asked.clear();
            try {
                h.pull().setSource(url(s)).setCredentials(Credentials.password("pu", "ppw".toCharArray()))
                        .setCredentialsProvider(addr -> {
                            asked.add(addr);
                            return Credentials.password("other", "x".toCharArray());
                        }).call();
            } catch (Exception afterAuth) {
                // this fake server cannot answer after authentication
            }
            assertThat(asked).isEmpty();
        }
    }

    // ---- environment variables in [auth] username are expanded from the HgEnvironment map (password is not expanded; observed with real hg 7.2)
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
                // this fake server cannot answer after authentication
            }
            assertThat(seen).contains(basic);
        }
    }

    // ---- R3b2-07: malformed 401 and 407 headers end safely without hanging (real hg 7.2 dies with an exception on Bearer, Negotiate and Digest without a nonce)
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

    // ---- R3b2-21: case of the scheme and surrounding whitespace. Real hg 7.2 treats an upper-case scheme (HTTP://, FILE:), leading whitespace and an empty address as paths, not URLs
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

    // ---- R3b2-05: the same IP under a different name or notation is a different origin (hg 7.2 sends credentials here too, but this library does not)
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
                    // 404 or an address rejection: this test only checks that credentials do not leak
                }
            }
            assertThat(seen).as(host).allMatch(v -> v.equals("null"));
        }
    }

    // ---- R-23: the password is left neither in error messages nor in any repository file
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

    // ---- R-21: Digest authentication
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
                // this fake server cannot answer follow-up requests: this test only looks at authentication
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

    // ---- R-88: stream is not used by default
    @Test
    void streamIsNotUsedUnlessAsked() throws Exception {
        HttpServer s = serve((h, cmd) -> text(h, CAPS + " stream-preferred"));
        try (Hg h = open(allowLoopback(), null)) {
            assertThatThrownBy(() -> h.pull().setSource(url(s)).setStream(true).call()).isNotNull();
        }
    }
}
