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
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * V10: measures the default {@code RequestGate} numbers (32 concurrent, 8 anonymous, 2 s wait) under load on real containers (Tomcat, Jetty) and on MINA SSHD.
 * Excluded from the default {@code test} task (tag measure); run it with {@code gradlew measureTest --tests '*GateLoadMeasureTest' [-Pmeasure.xmx=256m]}.
 * Every line starts with {@code [GateLoad]} and goes to standard output. The server-side heap is measured in this JVM, so
 * the client discards the body as it reads it.
 */
@Tag("measure")
class GateLoadMeasureTest {
    static final String ZERO = "0".repeat(40);
    static final int MIB = Integer.getInteger("gate.mib", 16);

    /** Outcome of one request. */
    record Result(int status, String retryAfter, long bytes, long millis) {}

    /** Heap usage sampler (50 ms). The values include garbage, so only the upper bound is meaningful. */
    static final class HeapSampler implements AutoCloseable {
        final AtomicLong max = new AtomicLong();
        private final Thread t;
        private volatile boolean stop;

        HeapSampler() {
            Runtime rt = Runtime.getRuntime();
            t = Thread.ofPlatform().daemon().start(() -> {
                while (!stop) {
                    max.accumulateAndGet(rt.totalMemory() - rt.freeMemory(), Math::max);
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            });
        }

        long maxMib() {
            return max.get() >> 20;
        }

        @Override
        public void close() {
            stop = true;
            t.interrupt();
        }
    }

    static Result get(int port, String path, String user, long holdAfterFirstReadMillis) throws Exception {
        long t0 = System.nanoTime();
        try (Socket s = new Socket()) {
            s.setReceiveBufferSize(holdAfterFirstReadMillis > 0 ? 4096 : 1 << 16);
            s.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
            s.setSoTimeout(120_000);
            String auth = user == null ? "" : "Authorization: Basic " + Base64.getEncoder().encodeToString((user + ":pw").getBytes(StandardCharsets.UTF_8)) + "\r\n";
            s.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n" + auth + "Connection: close\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            s.getOutputStream().flush();
            InputStream in = s.getInputStream();
            StringBuilder head = new StringBuilder();
            int c;
            while (!head.toString().endsWith("\r\n\r\n") && (c = in.read()) >= 0) {
                head.append((char) c);
            }
            String h = head.toString();
            int status = Integer.parseInt(h.substring(9, 12));
            String retry = null;
            for (String line : h.split("\r\n")) {
                if (line.regionMatches(true, 0, "Retry-After:", 0, 12)) {
                    retry = line.substring(12).trim();
                }
            }
            long n = 0;
            byte[] buf = new byte[1 << 16];
            boolean held = holdAfterFirstReadMillis <= 0;
            int r;
            while ((r = in.read(buf, 0, held ? buf.length : 1024)) >= 0) {
                n += r;
                if (!held && status == 200) {
                    Thread.sleep(holdAfterFirstReadMillis); // keep the permit and stop reading (slow reader)
                    held = true;
                }
            }
            return new Result(status, retry, n, (System.nanoTime() - t0) / 1_000_000);
        }
    }

    interface Req {
        Result run(int i) throws Exception;
    }

    /** Starts n requests at the same moment. */
    static List<Result> burst(int n, Req req) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<Result>> fs = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                int k = i;
                fs.add(pool.submit(() -> {
                    go.await();
                    return req.run(k);
                }));
            }
            go.countDown();
            List<Result> out = new ArrayList<>();
            for (Future<Result> f : fs) {
                out.add(f.get(300, TimeUnit.SECONDS));
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    static String summary(String label, List<Result> rs, ContainerFx fx, HeapSampler heap) {
        int ok = 0;
        int busy = 0;
        int other = 0;
        List<Long> okMs = new ArrayList<>();
        List<Long> busyMs = new ArrayList<>();
        int retryOk = 0;
        for (Result r : rs) {
            if (r.status() == 200) {
                ok++;
                okMs.add(r.millis());
            } else if (r.status() == 503) {
                busy++;
                busyMs.add(r.millis());
                if ("1".equals(r.retryAfter())) {
                    retryOk++;
                }
            } else {
                other++;
            }
        }
        Collections.sort(okMs);
        Collections.sort(busyMs);
        return String.format("[GateLoad] %-44s 요청 %2d: 200 %2d, 503 %2d(Retry-After:1 %d), 그 밖 %d | 200 지연 ms 중앙 %s 최대 %s | 503 지연 ms 최소 %s 최대 %s"
                + " | 서블릿 동시 최대 %s | 힙 최대 %d MiB", label, rs.size(), ok, busy, retryOk, other,
                okMs.isEmpty() ? "-" : okMs.get(okMs.size() / 2), okMs.isEmpty() ? "-" : okMs.get(okMs.size() - 1),
                busyMs.isEmpty() ? "-" : busyMs.get(0), busyMs.isEmpty() ? "-" : busyMs.get(busyMs.size() - 1),
                fx == null ? "-" : fx.app.peakInFlight.get(), heap.maxMib());
    }

    private static String bundleUrl(Path dir, Path repo) throws Exception {
        String tip = S06Scenes.hg(S06Scenes.HG, dir, null, List.of("-R", repo.toString(), "log", "-r", "tip", "-T", "{node}"), 60).out();
        return "/?cmd=getbundle&heads=" + tip + "&common=" + ZERO;
    }

    private void http(String name, ContainerFx.Maker maker) throws Exception {
        assumeThat(S06Scenes.HG).isNotNull();
        System.out.println("[GateLoad] ===== " + name + " 저장소 " + MIB + " MiB 무작위(번들 약 " + MIB + " MiB), 기본 한도 32/8/2초, 최대 힙 "
                + (Runtime.getRuntime().maxMemory() >> 20) + " MiB");
        try (ContainerFx fx = ContainerFx.big(maker, null, MIB)) {
            String path = bundleUrl(fx.dir, fx.repo);
            try (HeapSampler heap = new HeapSampler()) {
                List<Result> one = burst(1, i -> get(fx.port(), path, "alice", 0));
                System.out.println(summary("혼자(기준)", one, fx, heap));
                assertThat(one.get(0).status()).isEqualTo(200);
                heap.max.set(0);
                fx.app.peakInFlight.set(0);
                List<Result> a = burst(40, i -> get(fx.port(), path, "u" + i, 0));
                System.out.println(summary("인증 40 동시 getbundle(빠른 독자)", a, fx, heap));
                heap.max.set(0);
                fx.app.peakInFlight.set(0);
                List<Result> b = burst(12, i -> get(fx.port(), path, null, 0));
                System.out.println(summary("익명 12 동시 getbundle(빠른 독자)", b, fx, heap));
                heap.max.set(0);
                fx.app.peakInFlight.set(0);
                List<Result> c = burst(40, i -> i < 12 ? get(fx.port(), path, null, 0) : get(fx.port(), path, "u" + i, 0));
                System.out.println(summary("익명 12 + 인증 28 동시(빠른 독자)", c, fx, heap));
                heap.max.set(0);
                fx.app.peakInFlight.set(0);
                List<Result> d = burst(40, i -> get(fx.port(), path, "u" + i, 4000));
                System.out.println(summary("인증 40 느린 독자(첫 읽기 뒤 4초 쥠)", d, fx, heap));
                heap.max.set(0);
                fx.app.peakInFlight.set(0);
                List<Result> e = burst(12, i -> get(fx.port(), path, null, 4000));
                System.out.println(summary("익명 12 느린 독자(첫 읽기 뒤 4초 쥠)", e, fx, heap));
                heap.max.set(0);
                fx.app.peakInFlight.set(0);
                List<Result> f = burst(20, i -> i < 8 ? get(fx.port(), path, null, 4000) : get(fx.port(), "/?cmd=heads", "u" + i, 0));
                System.out.println(summary("익명 8 느린 + 인증 12 heads(짧은 요청)", f, fx, heap));
            }
            assertThat(fx.app.failures.stream().filter(t -> !(t instanceof java.io.IOException)).toList()).isEmpty();
        }
    }

    @Test
    void tomcat() throws Exception {
        http("Tomcat 11.0.25", (app, base, hl) -> ContainerHost.tomcat(app, base, hl));
    }

    @Test
    void jetty() throws Exception {
        http("Jetty 12.1.12", (app, base, hl) -> ContainerHost.jetty(app, hl));
    }

    @Test
    void realHgClonesThroughTomcat() throws Exception {
        int n = Integer.getInteger("gate.hgclones", 6);
        try (ContainerFx fx = ContainerFx.big((app, base, hl) -> ContainerHost.tomcat(app, base, hl), null, MIB)) {
            long t0 = System.nanoTime();
            ExecutorService pool = Executors.newFixedThreadPool(n);
            List<Future<S06Scenes.Run>> fs = new ArrayList<>();
            try {
                for (int i = 0; i < n; i++) {
                    int k = i;
                    fs.add(pool.submit(() -> ContainerFx.hg(S06Scenes.HG, fx.dir, fx.dir, "clone", "-U", fx.url("u" + k), fx.dir.resolve("c" + k).toString())));
                }
                int ok = 0;
                for (Future<S06Scenes.Run> f : fs) {
                    S06Scenes.Run r = f.get(600, TimeUnit.SECONDS);
                    if (r.code() == 0) {
                        ok++;
                    } else {
                        System.out.println("[GateLoad] 실패한 clone: " + r.out().lines().filter(l -> l.contains("abort") || l.contains("503")).toList()
                                + r.err().lines().limit(3).toList());
                    }
                }
                System.out.println("[GateLoad] 실제 hg clone " + n + " 개 동시(" + MIB + " MiB): 성공 " + ok + ", 걸린 시간 " + (System.nanoTime() - t0) / 1_000_000
                        + " ms, 서블릿 동시 최대 " + fx.app.peakInFlight.get());
                assertThat(ok).isEqualTo(n);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void sshSlowReadersOverTheGate() throws Exception {
        HgLimits defaults = null;
        try (MinaSshdFx fx = MinaSshdFx.big(MIB, false, defaults)) {
            String tip = S06Scenes.hg(S06Scenes.HG, fx.dir, null, List.of("-R", fx.repo.toString(), "log", "-r", "tip", "-T", "{node}"), 60).out();
            String req = "getbundle\n* 2\nheads 40\n" + tip + "common 40\n" + ZERO;
            int n = 40;
            List<Process> holding = new ArrayList<>();
            int busy = 0;
            try (HeapSampler heap = new HeapSampler()) {
                long t0 = System.nanoTime();
                for (int i = 0; i < n; i++) {
                    ProcessBuilder pb = new ProcessBuilder(fx.wrapper.toString(), "-p", String.valueOf(fx.port), "writer@127.0.0.1", "hg -R repo serve --stdio");
                    pb.environment().put("HOME", fx.dir.toString());
                    Path err = fx.dir.resolve("err" + i);
                    pb.redirectError(err.toFile());
                    Process p = pb.start();
                    p.getOutputStream().write(req.getBytes(StandardCharsets.ISO_8859_1));
                    p.getOutputStream().flush();
                    holding.add(p);
                }
                // check whether each session received its first 64 KiB: if so it holds a permit, if it ended without data it was refused
                int held = 0;
                for (int i = 0; i < n; i++) {
                    Process p = holding.get(i);
                    byte[] first = p.getInputStream().readNBytes(64 * 1024);
                    if (first.length == 64 * 1024) {
                        held++;
                    } else {
                        p.waitFor(30, TimeUnit.SECONDS);
                        String e = java.nio.file.Files.readString(fx.dir.resolve("err" + i), StandardCharsets.ISO_8859_1);
                        if (e.contains("server busy")) {
                            busy++;
                        }
                    }
                }
                System.out.printf("[GateLoad] ===== MINA SSHD 2.20.1 느린 독자 %d 개 동시(번들 %d MiB, 기본 한도 32/-/2초): 허가를 쥔 세션 %d, server busy %d, 거절까지 걸린 시간 합계 %d ms, 힙 최대 %d MiB%n",
                        n, MIB, held, busy, (System.nanoTime() - t0) / 1_000_000, heap.maxMib());
            } finally {
                for (Process p : holding) {
                    p.destroyForcibly();
                }
            }
            assertThat(fx.adapter.finished.tryAcquire(n, 120, TimeUnit.SECONDS)).as("모든 접속이 끝남").isTrue();
            assertThat(fx.adapter.failures).isEmpty();
        }
    }
}
