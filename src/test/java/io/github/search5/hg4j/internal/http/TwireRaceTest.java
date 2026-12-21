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

import io.github.search5.hg4j.internal.txn.RepoLock;
import io.github.search5.hg4j.server.HgServerPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * T-WIRE: interruption of a server request thread that is waiting for the repository lock, and concurrent pushes
 * crossing SSH and {@code hg serve} (item 419). The tests measure time and use an external daemon, so they run
 * serially.
 */
@Tag("serial")
@SuppressWarnings("try")
class TwireRaceTest {
    private static final String BIN = S06Scenes.HG;

    private static S06Scenes.Run hg(Path dir, Path cwd, List<String> cfg, String... args) throws Exception {
        List<String> a = new ArrayList<>(cfg);
        a.addAll(List.of(args));
        return ContainerFx.hg(BIN, dir, cwd, a.toArray(String[]::new));
    }

    private static void ok(S06Scenes.Run r, String what) {
        assertThat(r.code()).as(what + "\n" + r.out() + r.err()).isZero();
    }

    private static List<String> log(Path dir, Path repo) throws Exception {
        S06Scenes.Run r = S06Scenes.hg(BIN, dir, null, List.of("-R", repo.toString(), "log", "-T", "{node}\\n"), 60);
        ok(r, "log");
        return r.out().lines().toList();
    }

    private static Path commits(Path dir, Path repo, String name, int bytes, long seed) throws Exception {
        byte[] b = new byte[bytes];
        new Random(seed).nextBytes(b);
        Files.write(repo.resolve(name), b);
        ok(hg(dir, repo, List.of(), "-R", repo.toString(), "commit", "-Am", name, "-d", seed + " 0"), "commit " + name);
        return repo;
    }

    // ------------------------------------------------------------------ 400: interruption

    /** Holds the repository lock from another thread. */
    private static final class Holder implements AutoCloseable {
        private final CountDownLatch have = new CountDownLatch(1);
        private final CountDownLatch go = new CountDownLatch(1);
        private final Thread thread;

        Holder(Path file) throws InterruptedException {
            thread = new Thread(() -> {
                try (RepoLock l = RepoLock.acquire(file, 5000)) {
                    have.countDown();
                    go.await();
                } catch (Exception e) {
                    have.countDown();
                }
            }, "twire-holder");
            thread.start();
            assertThat(have.await(10, TimeUnit.SECONDS)).isTrue();
        }

        @Override
        public void close() throws InterruptedException {
            go.countDown();
            thread.join(10_000);
        }
    }

    /** Finds the server thread that is waiting for the lock (one with {@code RepoLock.acquire} on its stack) and interrupts it. */
    private static boolean interruptLockWaiter(Future<?> client) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < end && !client.isDone()) {
            for (Map.Entry<Thread, StackTraceElement[]> t : Thread.getAllStackTraces().entrySet()) {
                for (StackTraceElement e : t.getValue()) {
                    if (e.getClassName().equals(RepoLock.class.getName()) && e.getMethodName().startsWith("acquire")) {
                        t.getKey().interrupt();
                        return true;
                    }
                }
            }
            Thread.sleep(50);
        }
        return false;
    }

    private static void cancelledPush(Path dir, Path repo, Path client, List<String> cfg, String url, String tag) throws Exception {
        List<String> before = log(dir, repo);
        ExecutorService ex = Executors.newSingleThreadExecutor();
        try (Holder held = new Holder(repo.resolve(".hg/store/lock"))) {
            Future<S06Scenes.Run> push = ex.submit(() -> hg(dir, client, cfg, "-R", client.toString(), "push", url));
            assertThat(interruptLockWaiter(push)).as(tag + " 잠금을 기다리는 서버 스레드").isTrue();
            // The push ends promptly instead of waiting out the default 600 second lock timeout
            S06Scenes.Run r = push.get(60, TimeUnit.SECONDS);
            String all = r.out() + r.err();
            System.out.println("T-WIRE 400 " + tag + " code=" + r.code() + " " + all.lines().filter(l -> l.contains("abort") || l.contains("remote:"))
                    .toList());
            assertThat(r.code()).as(tag + "\n" + all).isNotZero().isNotEqualTo(-1);
            assertThat(all).as(tag).doesNotContain("added 1 changesets");
        } finally {
            ex.shutdownNow();
        }
        assertThat(log(dir, repo)).as(tag + " 저장소 불변").isEqualTo(before);
        // After the interruption the server still accepts the next push
        ok(hg(dir, client, cfg, "-R", client.toString(), "push", url), tag + " 다시 push");
        assertThat(log(dir, repo)).hasSize(before.size() + 1);
    }

    private static Path cloneAndCommit(Path dir, List<String> cfg, String url, String name, long seed) throws Exception {
        Path c = dir.resolve(name);
        ok(hg(dir, dir, cfg, "clone", url, c.toString()), "clone " + name);
        return commits(dir, c, name + ".bin", 100, seed);
    }

    @Test
    void interruptingTheRequestThreadOnTomcatAndJettyCancelsTheLockWait() throws Exception {
        assumeThat(Files.isExecutable(Path.of(BIN))).isTrue();
        for (ContainerFx.Maker maker : List.of(new TomcatContainerTest().maker(), new JettyContainerTest().maker())) {
            try (ContainerFx fx = ContainerFx.linear(maker, null, 0)) {
                Path c = cloneAndCommit(fx.dir, List.of(), fx.url("alice"), "c", 11);
                cancelledPush(fx.dir, fx.repo, c, List.of(), fx.url("alice"), "container");
            }
        }
    }

    @Test
    void interruptingTheSessionThreadOnSshdCancelsTheLockWait() throws Exception {
        assumeThat(Files.isExecutable(Path.of(BIN))).isTrue();
        try (MinaSshdFx fx = MinaSshdFx.linear(HgServerPolicy.defaults(), null)) {
            List<String> cfg = fx.sshConfig(fx.wrapper);
            String url = fx.url("writer", "repo");
            Path c = cloneAndCommit(fx.dir, cfg, url, "c", 12);
            cancelledPush(fx.dir, fx.repo, c, cfg, url, "sshd");
        }
    }

    // ------------------------------------------------------------------ 419: concurrent pushes

    private record Race(S06Scenes.Run a, S06Scenes.Run b) {
        int successes() {
            return (a.code() == 0 ? 1 : 0) + (b.code() == 0 ? 1 : 0);
        }

        String text() {
            return "A: " + a.code() + " " + a.out() + a.err() + "\nB: " + b.code() + " " + b.out() + b.err();
        }
    }

    private static Race race(Path dir, Path[] clients, List<List<String>> cfgs, String[] urls, String... extra) throws Exception {
        ExecutorService ex = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<S06Scenes.Run>> fs = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                int n = i;
                fs.add(ex.submit(() -> {
                    go.await();
                    List<String> a = new ArrayList<>(List.of("-R", clients[n].toString(), "push"));
                    a.addAll(List.of(extra));
                    a.add(urls[n]);
                    return hg(dir, clients[n], cfgs.get(n), a.toArray(String[]::new));
                }));
            }
            go.countDown();
            return new Race(fs.get(0).get(300, TimeUnit.SECONDS), fs.get(1).get(300, TimeUnit.SECONDS));
        } finally {
            ex.shutdownNow();
        }
    }

    /** The first round pushes without force (only one push wins); the next round uses {@code -f} (both pushes land). */
    private static void raceRounds(Path dir, Path repo, List<List<String>> cfgs, String[] urls, String tag) throws Exception {
        for (int round = 0; round < 4; round++) {
            boolean force = round % 2 == 1;
            List<String> before = log(dir, repo);
            Path[] c = new Path[2];
            for (int i = 0; i < 2; i++) {
                c[i] = dir.resolve(tag + round + "-" + i);
                ok(hg(dir, dir, cfgs.get(i), "clone", urls[i], c[i].toString()), "clone");
                ok(hg(dir, c[i], List.of(), "-R", c[i].toString(), "update", "-r", before.get(0)), "update");
                commits(dir, c[i], "f" + round + "-" + i, 4 << 20, 1000L + 10 * round + i);
            }
            Race r = race(dir, c, cfgs, urls, force ? new String[] {"-f"} : new String[0]);
            if (force) {
                assertThat(r.successes()).as(tag + " round " + round + "\n" + r.text()).isEqualTo(2);
            } else {
                assertThat(r.successes()).as(tag + " round " + round + "\n" + r.text()).isEqualTo(1);
                S06Scenes.Run lost = r.a().code() == 0 ? r.b() : r.a();
                String all = lost.out() + lost.err();
                assertThat(all.contains("remote repository changed while pushing") || all.contains("repository changed while")
                        || all.contains("push creates new remote head")).as("진 쪽의 거절\n" + all).isTrue();
                // The test's hg runs with --traceback, so even an ordinary abort prints a traceback; only an "unknown exception" is a failure
                assertThat(all).doesNotContain("unknown exception");
            }
            assertThat(log(dir, repo)).as(tag + " round " + round).hasSize(before.size() + r.successes());
            ok(S06Scenes.hg(BIN, dir, null, List.of("-R", repo.toString(), "verify", "-q"), 300), "verify " + tag + round);
            assertThat(Files.exists(repo.resolve(".hg/store/journal"))).isFalse();
        }
    }

    @Test
    void concurrentPushesOverSshd() throws Exception {
        assumeThat(Files.isExecutable(Path.of(BIN))).isTrue();
        try (MinaSshdFx fx = MinaSshdFx.linear(HgServerPolicy.defaults(), null)) {
            List<String> cfg = fx.sshConfig(fx.wrapper);
            String url = fx.url("writer", "repo");
            raceRounds(fx.dir, fx.repo, List.of(cfg, cfg), new String[] {url, url}, "ssh");
        }
    }

    /** A race where a real {@code hg serve} and this library's server use the same repository directory: the locks of the two implementations must exclude each other. */
    @Test
    void concurrentPushesThroughRealHgServeAndOurServerOnTheSameRepository() throws Exception {
        assumeThat(Files.isExecutable(Path.of(BIN))).isTrue();
        try (ContainerFx fx = ContainerFx.linear(new TomcatContainerTest().maker(), null, 0)) {
            ProcessBuilder pb = new ProcessBuilder(io.github.search5.hg4j.api.RemoteFixtures.tethered(List.of(BIN, "serve", "-R",
                    fx.repo.toString(), "-a", "127.0.0.1", "-p", "0", "--print-url", "--config", "web.allow-push=*", "--config",
                    "web.push_ssl=false", "-A", "/dev/null", "-E", fx.dir.resolve("serve.err").toString())));
            pb.environment().clear();
            pb.environment().putAll(Map.of("PATH", "/usr/bin:/bin", "HGRCPATH", "", "HGPLAIN", "1", "HOME", fx.dir.toString()));
            pb.redirectErrorStream(true);
            Process serve = pb.start();
            try {
                int port = io.github.search5.hg4j.api.RemoteFixtures.printedPort(serve);
                String real = "http://127.0.0.1:" + port + "/";
                raceRounds(fx.dir, fx.repo, List.of(List.of(), List.of()), new String[] {fx.url("alice"), real}, "cross");
                assertThat(fx.app.failures).isEmpty();
            } finally {
                io.github.search5.hg4j.api.RemoteFixtures.stopTethered(serve);
            }
        }
    }
}
