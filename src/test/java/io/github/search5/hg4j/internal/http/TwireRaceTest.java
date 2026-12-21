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
 * 시험 담당 T-WIRE: 잠금 대기 중 서버 요청 스레드 중단과 SSH 및 {@code hg serve} 교차 동시 push(419번). 시간을 재고 외부
 * 데몬을 쓰므로 직렬이다.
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

    // ------------------------------------------------------------------ 400: 중단

    /** 저장소 잠금을 다른 스레드에서 쥔다. */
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

    /** 잠금을 기다리는 서버 스레드(스택에 {@code RepoLock.acquire} 가 있는 것)를 찾아 중단한다. */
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
            // 기본 대기 한도 600초를 채우지 않고 곧 끝난다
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
        // 중단 뒤에도 서버는 다음 push 를 받는다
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

    // ------------------------------------------------------------------ 419: 동시 push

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

    /** 첫 라운드는 force 없이(하나만 이김), 다음 라운드는 {@code -f}(둘 다 반영). */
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
                // 시험의 hg 는 --traceback 이라 보통의 abort 도 역추적을 찍는다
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

    /** 실제 {@code hg serve} 와 우리 서버가 같은 저장소 폴더를 함께 쓰는 경쟁: 두 구현의 잠금이 서로를 막아야 한다. */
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
