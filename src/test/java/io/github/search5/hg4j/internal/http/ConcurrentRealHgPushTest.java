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

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 실제 hg 클라이언트 두 프로세스가 같은 {@code HgHttpServer}(임베디드 Tomcat)에 동시에 push 하는 경쟁. 둘 다 몇 MiB 의 무작위 파일을
 * 올려 서버의 받기와 잠금 구간이 확실히 겹치게 한다. 불변식: 성공한 push 만큼만 changeset 이 늘고, 거절된 쪽은 {@code abort: push failed:} 뒤의 {@code remote repository changed while pushing} 로 실패하거나
 * {@code push creates new remote head} 로 거절되며, 저장소는 실제 hg {@code verify} 를 통과하고, 서블릿에 예외가 새지 않는다. 표준 hg 7.2 와 Rust 7.2.4 클라이언트로 돈다.
 */
@Tag("serial")
class ConcurrentRealHgPushTest {
    private static final int MIB = 6;

    /** 서버의 로그(DEBUG 의 원인 포함)를 모아 실패 설명에 싣는다: 500 의 원인은 응답에 없다(W-3). */
    private static final class ServerLog extends Handler implements AutoCloseable {
        private final Logger logger = Logger.getLogger("io.github.search5.hg4j");
        private final Level before = logger.getLevel();
        private final StringBuffer text = new StringBuffer();

        ServerLog() {
            setLevel(Level.ALL);
            logger.setLevel(Level.ALL);
            logger.addHandler(this);
        }

        @Override
        public void publish(LogRecord record) {
            if (text.length() < 20_000) {
                text.append(record.getLoggerName()).append(' ').append(record.getMessage()).append('\n');
                if (record.getThrown() != null) {
                    StringWriter trace = new StringWriter();
                    record.getThrown().printStackTrace(new PrintWriter(trace));
                    text.append(trace);
                }
            }
        }

        @Override
        public void flush() {}

        @Override
        public void close() {
            logger.removeHandler(this);
            logger.setLevel(before);
        }

        @Override
        public String toString() {
            return "\n--- server log ---\n" + text;
        }
    }

    private static S06Scenes.Run hg(String bin, Path dir, Path cwd, String... args) throws Exception {
        return ContainerFx.hg(bin, dir, cwd, args);
    }

    private static void ok(S06Scenes.Run r, String what) {
        assertThat(r.code()).as(what + "\n" + r.out() + r.err()).isZero();
    }

    /** 서버에 첫 개정을 올리고 두 클라이언트 저장소({@code cA}, {@code cB})를 복제해 각각 큰 파일 개정을 커밋해 둔다. */
    private static Path[] prepare(String bin, ContainerFx fx, String branchA, String branchB, long seed) throws Exception {
        Path dir = fx.dir;
        Path seedRepo = dir.resolve("seed");
        ok(hg(bin, dir, dir, "init", seedRepo.toString()), "init");
        Files.writeString(seedRepo.resolve("base"), "base\n");
        ok(hg(bin, dir, seedRepo, "-R", seedRepo.toString(), "commit", "-Am", "base", "-d", "0 0", "-q"), "base commit");
        ok(hg(bin, dir, seedRepo, "-R", seedRepo.toString(), "push", fx.url("alice")), "seed push");
        Path[] c = {dir.resolve("cA"), dir.resolve("cB")};
        String[] branch = {branchA, branchB};
        for (int i = 0; i < 2; i++) {
            ok(hg(bin, dir, dir, "clone", fx.url("alice"), c[i].toString()), "clone " + i);
            if (branch[i] != null) {
                ok(hg(bin, dir, c[i], "-R", c[i].toString(), "branch", branch[i]), "branch " + i);
            }
            byte[] b = new byte[MIB << 20];
            new Random(seed + i).nextBytes(b);
            Files.write(c[i].resolve("big" + i), b);
            ok(hg(bin, dir, c[i], "-R", c[i].toString(), "commit", "-Am", "big" + i, "-d", (i + 1) + " 0", "-q"), "commit " + i);
        }
        return c;
    }

    private record Race(S06Scenes.Run a, S06Scenes.Run b) {
        int successes() {
            return (a.code() == 0 ? 1 : 0) + (b.code() == 0 ? 1 : 0);
        }
    }

    private static Race race(String bin, ContainerFx fx, Path[] c, String... extra) throws Exception {
        ExecutorService ex = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<S06Scenes.Run>> fs = new ArrayList<>();
            for (Path p : c) {
                List<String> args = new ArrayList<>(List.of("-R", p.toString(), "push"));
                args.addAll(List.of(extra));
                args.add(fx.url("alice"));
                fs.add(ex.submit(() -> {
                    go.await();
                    return hg(bin, fx.dir, p, args.toArray(new String[0]));
                }));
            }
            go.countDown();
            return new Race(fs.get(0).get(300, TimeUnit.SECONDS), fs.get(1).get(300, TimeUnit.SECONDS));
        } finally {
            ex.shutdownNow();
        }
    }

    private static void assertCleanFailure(S06Scenes.Run r, String what) {
        String all = r.out() + r.err();
        assertThat(r.code()).as(what + "\n" + all).isNotZero().isNotEqualTo(-1);
        // 실제 hg 서버에 같은 경쟁을 시켜 본 글(2026-12-05)과 같다: "abort: push failed:" 다음 줄 'remote repository changed while pushing - please try again'
        // 늦게 시작해 앞 push 가 끝난 뒤에 확인한 쪽은 클라이언트가 "push creates new remote head" 로 먼저 거절한다(같은 branch 일 때)
        assertThat(all).as(what).doesNotContain("unknown exception");
        boolean raced = all.contains("abort: push failed:") && all.contains("remote repository changed while pushing - please try again");
        assertThat(raced || all.contains("push creates new remote head") || all.contains("abort:")).as(what + "\n" + all).isTrue();
        assertThat(raced || all.contains("push creates new remote head")).as("경쟁 거절 또는 새 head 거절이어야 한다\n" + all).isTrue();
    }

    /** 서버 저장소의 head 개수. 실제 hg 로 읽고 verify 도 한다. */
    private static int headsAfter(ContainerFx fx) throws Exception {
        S06Scenes.Run h = S06Scenes.hg(S06Scenes.HG, fx.dir, null, List.of("-R", fx.repo.toString(), "heads", "-T", "{node}\\n"), 60);
        S06Scenes.Run v = S06Scenes.hg(S06Scenes.HG, fx.dir, null, List.of("-R", fx.repo.toString(), "verify", "-q"), 300);
        assertThat(v.code()).as("verify\n" + v.out() + v.err()).isZero();
        assertThat(fx.app.failures).as("서블릿에 새어 나온 예외").isEmpty();
        return (int) h.out().lines().filter(l -> l.length() == 40).count();
    }

    private static int changesetsAfter(ContainerFx fx) throws Exception {
        S06Scenes.Run l = S06Scenes.hg(S06Scenes.HG, fx.dir, null, List.of("-R", fx.repo.toString(), "log", "-T", "{node}\\n"), 60);
        return (int) l.out().lines().filter(x -> x.length() == 40).count();
    }

    private void sameBranchWithoutForce(String bin) throws Exception {
        for (int round = 0; round < 3; round++) {
            try (ServerLog log = new ServerLog(); ContainerFx fx = ContainerFx.empty(new TomcatContainerTest().maker())) {
                Path[] c = prepare(bin, fx, null, null, 100 + round);
                Race r = race(bin, fx, c);
                // 둘 다 base 의 자식(같은 branch)이라 하나만 이길 수 있다: 늦은 쪽은 거절(새 head 거절 또는 "repository changed while pushing")
                assertThat(r.successes()).as("round " + round + "\nA: " + r.a().out() + r.a().err() + "\nB: " + r.b().out() + r.b().err() + log).isEqualTo(1);
                assertCleanFailure(r.a().code() == 0 ? r.b() : r.a(), "round " + round + " 진 쪽" + log);
                assertThat(headsAfter(fx)).as("round " + round).isEqualTo(1);
                assertThat(changesetsAfter(fx)).isEqualTo(2);
            }
        }
    }

    private void differentBranches(String bin) throws Exception {
        for (int round = 0; round < 3; round++) {
            try (ServerLog log = new ServerLog(); ContainerFx fx = ContainerFx.empty(new TomcatContainerTest().maker())) {
                Path[] c = prepare(bin, fx, "bA", "bB", 200 + round);
                Race r = race(bin, fx, c, "--new-branch");
                String note = "round " + round + "\nA: " + r.a().out() + r.a().err() + "\nB: " + r.b().out() + r.b().err();
                assertThat(r.successes()).as(note + log).isBetween(1, 2);
                if (r.successes() == 1) {
                    assertCleanFailure(r.a().code() == 0 ? r.b() : r.a(), "round " + round + " 진 쪽" + log);
                }
                // 성공한 push 마다 새 branch 의 head 가 하나씩 는다(base 의 head 는 default 에 그대로 남는다)
                assertThat(headsAfter(fx)).as(note).isEqualTo(1 + r.successes());
                assertThat(changesetsAfter(fx)).as(note).isEqualTo(1 + r.successes());
            }
        }
    }

    private void forced(String bin) throws Exception {
        try (ServerLog log = new ServerLog(); ContainerFx fx = ContainerFx.empty(new TomcatContainerTest().maker())) {
            Path[] c = prepare(bin, fx, null, null, 300);
            Race r = race(bin, fx, c, "-f");
            String note = "A: " + r.a().out() + r.a().err() + "\nB: " + r.b().out() + r.b().err();
            assertThat(r.successes()).as("-f 는 heads 확인을 건너뛰므로 둘 다 성공\n" + note + log).isEqualTo(2);
            assertThat(headsAfter(fx)).as(note).isEqualTo(2);
            assertThat(changesetsAfter(fx)).isEqualTo(3);
        }
    }

    @Test
    void python72SameBranchOnlyOneWins() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        sameBranchWithoutForce(S06Scenes.HG);
    }

    @Test
    void python72DifferentBranchesLeaveOneOrTwoWinnersAndAConsistentRepository() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        differentBranches(S06Scenes.HG);
    }

    @Test
    void python72ForcedPushesBothLand() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        forced(S06Scenes.HG);
    }

    @Test
    void rust724SameBranchOnlyOneWins() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG_RUST))).isTrue();
        sameBranchWithoutForce(S06Scenes.HG_RUST);
    }

    @Test
    void rust724DifferentBranchesLeaveOneOrTwoWinnersAndAConsistentRepository() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG_RUST))).isTrue();
        differentBranches(S06Scenes.HG_RUST);
    }

    @Test
    void rust724ForcedPushesBothLand() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG_RUST))).isTrue();
        forced(S06Scenes.HG_RUST);
    }
}
