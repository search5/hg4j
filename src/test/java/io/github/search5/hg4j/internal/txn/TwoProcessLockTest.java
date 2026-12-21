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
package io.github.search5.hg4j.internal.txn;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 두 프로세스 경쟁(S02 A-4~A-18, A-43, A-87; V05): 실제 hg 7.2 프로세스와 이 라이브러리(다른 JVM 이거나 이 시험 JVM)가 같은 저장소의
 * 잠금을 다툰다. 잠금 파일 형식의 상호 인식, 기다림과 시간 초과, 죽은 쪽의 낡은 잠금과 {@code journal} 의 서로 읽기.
 */
@Tag("serial")
class TwoProcessLockTest {
    private static final Pattern OWNER = Pattern.compile("[^/:]+/[0-9a-f]+:\\d+");
    private Path root;
    private Path repo;
    private int runs;

    private static OpenOptions waiting(Duration lockTimeout) {
        return OpenOptions.defaults().environment(HgEnvironment.builder().limits(HgLimits.builder().lockTimeout(lockTimeout).build())
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    @BeforeEach
    void setUp() throws Exception {
        assumeThat(ProcSupport.hgAvailable()).isTrue();
        root = SafeFiles.newTempDir("tpl");
        repo = root.resolve("r");
        Files.createDirectories(repo);
        assertThat(ProcSupport.hg(repo, "init").rc()).isZero();
        Files.writeString(repo.resolve("a"), "a\n");
        assertThat(ProcSupport.hg(repo, "commit", "-A", "-m", "one").rc()).isZero();
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(root);
    }

    private Process hgHolding(String hookName, Path mark, Path go, String... args) throws Exception {
        Files.writeString(repo.resolve("a"), Files.readString(repo.resolve("a")) + "x\n");
        String hook = ProcSupport.holdHook(root.resolve("hold.sh"), mark, go);
        String[] full = new String[args.length + 2];
        System.arraycopy(args, 0, full, 0, args.length);
        full[args.length] = "--config";
        full[args.length + 1] = "hooks." + hookName + ".hold=" + hook;
        return ProcSupport.hgBackground(repo, root.resolve("hg-bg.log"), full);
    }

    private String hgLog() throws Exception {
        return ProcSupport.hg(repo, "log", "-T", "{desc}\\n").out();
    }

    private void assertCleanAndNoResidue() throws Exception {
        ProcSupport.Out v = ProcSupport.hg(repo, "verify", "-q");
        assertThat(v.rc()).as(v.out()).isZero();
        for (String f : new String[] {".hg/wlock", ".hg/store/lock", ".hg/wlock.break", ".hg/store/lock.break", ".hg/store/journal"}) {
            assertThat(Files.exists(repo.resolve(f), LinkOption.NOFOLLOW_LINKS)).as(f).isFalse();
        }
    }

    @Test
    void hgHoldsBothLocksInTheFormatWeReadAndWeWaitThenProceed() throws Exception {
        Path mark = root.resolve("mark");
        Path go = root.resolve("go");
        Process hg = hgHolding("pretxnclose", mark, go, "commit", "-m", "from-hg");
        ExecutorService ex = Executors.newSingleThreadExecutor();
        try {
            ProcSupport.await(mark, 20_000);
            String want = RepoLock.selfOwner().substring(0, RepoLock.selfOwner().lastIndexOf(':')) + ":" + hg.pid();
            for (String f : new String[] {".hg/wlock", ".hg/store/lock"}) {
                Path lock = repo.resolve(f);
                assertThat(Files.isSymbolicLink(lock)).as(f + " 은 심볼릭 링크").isTrue();
                assertThat(Files.readSymbolicLink(lock).toString()).as(f).isEqualTo(want).matches(OWNER);
                assertThat(RepoLock.ownerOf(lock)).contains(want);
                assertThat(RepoLock.isStale(want)).as("살아 있는 hg 의 잠금은 낡지 않음").isFalse();
            }
            // 기다리지 않는 쪽은 LOCKED, 소유자 문자열은 hg 의 것
            assertThatThrownBy(() -> RepoLock.acquire(repo.resolve(".hg/store/lock"), 0)).isInstanceOfSatisfying(TxnException.class,
                    e -> {
                        assertThat(e.kind()).isEqualTo(HgErrorKind.LOCKED);
                        assertThat(e.owner()).isEqualTo(want);
                    });
            try (Hg lib = Hg.open(repo, waiting(Duration.ZERO))) {
                NodeId tip = lib.tip().call();
                assertThatThrownBy(() -> ProcSupport.libCommit(lib, tip, "lib.txt", "lib\n", null)).isInstanceOfSatisfying(HgException.class,
                        e -> assertThat(e.kind()).isEqualTo(HgErrorKind.LOCKED));
            }
            assertThat(hg.isAlive()).as("거절당한 쪽이 hg 의 잠금을 건드리지 않음").isTrue();
            assertThat(Files.readSymbolicLink(repo.resolve(".hg/store/lock")).toString()).isEqualTo(want);
            // 기다리는 쪽은 hg 가 끝나면 이어서 성공한다(A-12)
            Future<NodeId> f = ex.submit(() -> {
                try (Hg lib = Hg.open(repo, waiting(Duration.ofSeconds(60)))) {
                    return ProcSupport.libCommit(lib, lib.tip().call(), "lib.txt", "lib\n", null);
                }
            });
            Thread.sleep(500);
            assertThat(f.isDone()).as("hg 가 쥐고 있는 동안 기다림").isFalse();
            Files.createFile(go);
            assertThat(hg.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(hg.exitValue()).as(Files.readString(root.resolve("hg-bg.log"))).isZero();
            assertThat(f.get(30, TimeUnit.SECONDS)).isNotNull();
        } finally {
            ex.shutdownNow();
            hg.destroyForcibly();
        }
        assertThat(hgLog()).contains("from-hg").contains("lib");
        assertCleanAndNoResidue();
    }

    private java.util.List<io.github.search5.hg4j.spi.HgEvent> eventsWhileWaitingOnHg(String warnSetting, long releaseAfterMillis) throws Exception {
        if (warnSetting != null) {
            Files.writeString(repo.resolve(".hg/hgrc"), "[ui]\ntimeout.warn = " + warnSetting + "\n");
        } else {
            Files.deleteIfExists(repo.resolve(".hg/hgrc"));
        }
        int n = ++runs;
        Path mark = root.resolve("mark" + n);
        Path go = root.resolve("go" + n);
        Process hg = hgHolding("pretxnclose", mark, go, "commit", "-m", "from-hg" + n);
        java.util.List<io.github.search5.hg4j.spi.HgEvent> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        ExecutorService ex = Executors.newSingleThreadExecutor();
        try {
            ProcSupport.await(mark, 20_000);
            OpenOptions o = OpenOptions.defaults().environment(HgEnvironment.builder().eventListener(e -> {
                if (e.kind() == io.github.search5.hg4j.spi.HgEvent.Kind.WARNING) {
                    events.add(e);
                }
            })
                    .limits(HgLimits.builder().lockTimeout(Duration.ofSeconds(60)).build())
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            Future<NodeId> f = ex.submit(() -> {
                try (Hg lib = Hg.open(repo, o)) {
                    return ProcSupport.libCommit(lib, lib.tip().call(), "lib" + n + ".txt", "lib" + n + "\n", null);
                }
            });
            Thread.sleep(releaseAfterMillis);
            Files.createFile(go);
            assertThat(hg.waitFor(30, TimeUnit.SECONDS)).isTrue();
            f.get(30, TimeUnit.SECONDS);
        } finally {
            ex.shutdownNow();
            hg.destroyForcibly();
        }
        return events;
    }

    @Test
    void libraryWaitingOnHgsLockSaysSoAfterUiTimeoutWarnSecondsAndWhenItGotTheLock() throws Exception {
        var events = eventsWhileWaitingOnHg("1", 2500);
        assertThat(events).extracting(e -> e.attributes().get("lock.kind") + ":" + e.message().split(" ")[0]).containsExactly("wlock:waiting", "wlock:got");
        assertThat(events.get(0).attributes().get("lock.seconds")).isEqualTo("1");
        assertThat(events.get(1).message()).matches("got lock after [2-3] seconds");
        for (var e : events) {
            assertThat(e.kind()).isEqualTo(io.github.search5.hg4j.spi.HgEvent.Kind.WARNING);
            assertThat(e.message() + e.attributes()).as("경로, 호스트, 프로세스 번호를 싣지 않음").doesNotContain(root.toString())
                    .doesNotContainPattern("\\d{4,}");
            for (String secret : environmentIdentifiers()) {
                assertThat(e.message() + e.attributes()).as("실행 환경의 식별 값 '%s' 를 싣지 않음", secret).doesNotContain(secret);
            }
        }
    }

    /**
     * 경고에 실리면 안 되는 실행 환경의 값: 호스트 이름(소유자 문자열의 호스트 부분과 호스트 이름 조회 결과), 사용자 이름, 프로세스 번호.
     * 우연히 일치할 수 있도록 세 글자보다 짧은 값은 뺀다.
     */
    private static java.util.Set<String> environmentIdentifiers() {
        java.util.Set<String> values = new java.util.LinkedHashSet<>();
        String owner = RepoLock.selfOwner();
        values.add(owner.substring(0, owner.indexOf('/')));
        try {
            values.add(java.net.InetAddress.getLocalHost().getHostName());
        } catch (java.net.UnknownHostException ignored) {
            // 호스트 이름을 얻지 못하면 소유자 문자열의 호스트 부분만 쓴다
        }
        values.add(System.getProperty("user.name"));
        values.add(Long.toString(ProcessHandle.current().pid()));
        values.removeIf(v -> v == null || v.strip().length() < 3);
        return values;
    }

    @Test
    void libraryWaitingOnHgsLockIsSilentWhenUiTimeoutWarnIsNegativeAndTalksAtOnceByDefault() throws Exception {
        assertThat(eventsWhileWaitingOnHg("-1", 1200)).isEmpty();
        // 기본(0)은 기다리기 시작하자마자 알린다(실제 hg 도 첫 시도 직후 0.1초 안에 알림)
        var events = eventsWhileWaitingOnHg(null, 1200);
        assertThat(events).extracting(e -> e.attributes().get("lock.kind") + ":" + e.message().split(" ")[0]).containsExactly("wlock:waiting", "wlock:got");
        assertThat(events.get(0).attributes().get("lock.seconds")).isEqualTo("0");
    }

    @Test
    void libraryHoldsBothLocksHgTimesOutNamingOurOwnerThenWaitsAndProceeds() throws Exception {
        Path mark = root.resolve("mark");
        Path go = root.resolve("go");
        Process lib = ProcSupport.javaBackground(root.resolve("lib.log"), ProcSupport.Child.class, "hold", repo.toString(), mark.toString(),
                go.toString(), "close");
        Process waiter = null;
        try {
            ProcSupport.await(mark, 30_000);
            String owner = Files.readSymbolicLink(repo.resolve(".hg/store/lock")).toString();
            assertThat(owner).matches(OWNER).endsWith(":" + lib.pid());
            assertThat(Files.readSymbolicLink(repo.resolve(".hg/wlock")).toString()).isEqualTo(owner);
            Files.writeString(repo.resolve("a"), "a\nmore\n");
            ProcSupport.Out o = ProcSupport.hg(repo, "commit", "-m", "from-hg", "--config", "ui.timeout=1");
            assertThat(o.rc()).as(o.out()).isEqualTo(255);
            assertThat(o.out()).contains("timed out waiting for lock held by '" + owner + "'");
            // hg 가 보낸 경고: 호스트와 pid 를 우리 소유자 문자열에서 알아본다(ui.timeout.warn)
            ProcSupport.Out w = ProcSupport.hg(repo, "commit", "-m", "from-hg", "--config", "ui.timeout=3", "--config", "ui.timeout.warn=1");
            assertThat(w.rc()).isEqualTo(255);
            String host = owner.substring(0, owner.lastIndexOf(':'));
            assertThat(w.out()).contains("waiting for lock on").contains("held by process '" + lib.pid() + "' on host '" + host + "'");
            // 기다리는 hg 는 우리가 닫으면 이어서 성공한다
            waiter = ProcSupport.hgBackground(repo, root.resolve("waiter.log"), "commit", "-m", "from-hg", "--config", "ui.timeout=60");
            Thread.sleep(800);
            assertThat(waiter.isAlive()).isTrue();
            Files.createFile(go);
            assertThat(lib.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(lib.exitValue()).as(Files.readString(root.resolve("lib.log"))).isZero();
            assertThat(waiter.waitFor(60, TimeUnit.SECONDS)).isTrue();
            assertThat(waiter.exitValue()).as(Files.readString(root.resolve("waiter.log"))).isZero();
        } finally {
            lib.destroyForcibly();
            if (waiter != null) {
                waiter.destroyForcibly();
            }
        }
        assertThat(hgLog()).contains("from-hg").contains("held");
        assertCleanAndNoResidue();
    }

    @Test
    void hgKilledWhileHoldingOnlyLocksLeavesStaleLocksWeBreakAndCommit() throws Exception {
        Path mark = root.resolve("mark");
        Process hg = hgHolding("precommit", mark, root.resolve("never"), "commit", "-m", "from-hg");
        ProcSupport.await(mark, 20_000);
        String owner = Files.readSymbolicLink(repo.resolve(".hg/wlock")).toString();
        assertThat(Files.exists(repo.resolve(".hg/store/journal"))).isFalse();
        hg.destroyForcibly().waitFor();
        assertThat(RepoLock.isStale(owner)).isTrue();
        try (Hg lib = Hg.open(repo, waiting(Duration.ZERO))) {
            ProcSupport.libCommit(lib, lib.tip().call(), "lib.txt", "lib\n", null);
        }
        assertThat(hgLog()).contains("lib");
        assertCleanAndNoResidue();
    }

    @Test
    void hgKilledInsideATransactionLeavesAJournalWeRefuseThenRecoverToHgsSameState() throws Exception {
        Path mark = root.resolve("mark");
        Map<String, byte[]> before = ProcSupport.files(repo);
        Process hg = hgHolding("pretxnclose", mark, root.resolve("never"), "commit", "-m", "from-hg");
        ProcSupport.await(mark, 20_000);
        assertThat(Files.exists(repo.resolve(".hg/store/journal"))).isTrue();
        hg.destroyForcibly().waitFor();
        Path copy = root.resolve("copy");
        ProcSupport.copyTree(repo, copy);
        try (Hg lib = Hg.open(repo, waiting(Duration.ZERO))) {
            NodeId tip = lib.tip().call();
            assertThatThrownBy(() -> ProcSupport.libCommit(lib, tip, "lib.txt", "lib\n", null)).isInstanceOfSatisfying(HgException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.ABANDONED));
            lib.recover().call();
        }
        assertThat(ProcSupport.hg(copy, "recover").rc()).isZero();
        assertThat(ProcSupport.diff(ProcSupport.files(copy), ProcSupport.files(repo))).isNull();
        assertThat(ProcSupport.diff(before, ProcSupport.files(repo))).isNull();
        assertCleanAndNoResidue();
    }

    @Test
    void libraryKilledHoldingOnlyTheStoreLockLeavesALockHgBreaks() throws Exception {
        Path mark = root.resolve("mark");
        Process lib = ProcSupport.javaBackground(root.resolve("lib.log"), ProcSupport.Child.class, "lockhalt", repo.toString(), mark.toString());
        assertThat(lib.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(lib.exitValue()).isEqualTo(9);
        String owner = Files.readSymbolicLink(repo.resolve(".hg/store/lock")).toString();
        assertThat(owner).endsWith(":" + lib.pid()).matches(OWNER);
        Files.writeString(repo.resolve("a"), "a\nmore\n");
        ProcSupport.Out o = ProcSupport.hg(repo, "commit", "-m", "from-hg", "--config", "ui.timeout=5");
        assertThat(o.rc()).as(o.out()).isZero();
        assertCleanAndNoResidue();
    }

    @Test
    void libraryKilledInsideATransactionLeavesAJournalHgRefusesAndRecovers() throws Exception {
        Path mark = root.resolve("mark");
        Map<String, byte[]> before = ProcSupport.files(repo);
        Process lib = ProcSupport.javaBackground(root.resolve("lib.log"), ProcSupport.Child.class, "hold", repo.toString(), mark.toString(),
                root.resolve("never").toString(), "halt");
        assertThat(lib.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(lib.exitValue()).isEqualTo(7);
        Files.writeString(repo.resolve("a"), "a\nmore\n");
        ProcSupport.Out o = ProcSupport.hg(repo, "commit", "-m", "from-hg", "--config", "ui.timeout=5");
        assertThat(o.rc()).isEqualTo(255);
        assertThat(o.out()).contains("abandoned transaction found");
        ProcSupport.Out r = ProcSupport.hg(repo, "recover");
        assertThat(r.rc()).as(r.out()).isZero();
        assertThat(ProcSupport.diff(before, ProcSupport.files(repo))).isNull();
        ProcSupport.Out c = ProcSupport.hg(repo, "commit", "-m", "from-hg");
        assertThat(c.rc()).as(c.out()).isZero();
        assertCleanAndNoResidue();
    }

    @Test
    void deadBreakFilesAndRegularFileLocksAreHandledTheSameByBoth() throws Exception {
        String dead = deadOwner();
        String self = RepoLock.selfOwner();
        Path lock = repo.resolve(".hg/store/lock");
        Path brk = repo.resolve(".hg/store/lock.break");
        // 죽은 소유자의 잠금과 죽은 소유자의 .break: 둘 다 정리하고 진행
        for (String who : new String[] {"hg", "lib"}) {
            Files.createSymbolicLink(lock, Path.of(dead));
            Files.createSymbolicLink(brk, Path.of(dead));
            commitBy(who, "dead-break-" + who);
            assertThat(Files.exists(lock, LinkOption.NOFOLLOW_LINKS)).isFalse();
            assertThat(Files.exists(brk, LinkOption.NOFOLLOW_LINKS)).as(who + " 가 .break 를 정리").isFalse();
        }
        // 일반 파일 잠금(A-6): 죽은 소유자는 낡은 것으로 깨고, 살아 있는 소유자(자기 JVM 의 부모가 아닌 별도 프로세스)는 기다린다
        for (String who : new String[] {"hg", "lib"}) {
            Files.writeString(lock, dead);
            commitBy(who, "dead-file-" + who);
            assertThat(Files.exists(lock, LinkOption.NOFOLLOW_LINKS)).isFalse();
        }
        Process sleeper = new ProcessBuilder("sleep", "60").start();
        try {
            String live = self.substring(0, self.lastIndexOf(':')) + ":" + sleeper.pid();
            Files.writeString(lock, live);
            ProcSupport.Out o = ProcSupport.hg(repo, "commit", "-m", "x", "-A", "--config", "ui.timeout=1");
            assertThat(o.rc()).as(o.out()).isEqualTo(255);
            assertThat(o.out()).contains("timed out waiting for lock held by '" + live + "'");
            assertThatThrownBy(() -> RepoLock.acquire(lock, 300)).isInstanceOfSatisfying(TxnException.class,
                    e -> assertThat(e.owner()).isEqualTo(live));
            // 낡은 잠금 + 살아 있는 소유자의 .break: 둘 다 깨지 않는다, 오류의 소유자는 대상 잠금의 것(A-9)
            Files.delete(lock);
            Files.createSymbolicLink(lock, Path.of(dead));
            Files.createSymbolicLink(brk, Path.of(live));
            Files.writeString(repo.resolve("a"), "a\nmore2\n");
            ProcSupport.Out o2 = ProcSupport.hg(repo, "commit", "-m", "x", "--config", "ui.timeout=1");
            assertThat(o2.rc()).as(o2.out()).isEqualTo(255);
            assertThat(o2.out()).contains("timed out waiting for lock held by '" + dead + "'");
            assertThatThrownBy(() -> RepoLock.acquire(lock, 300)).isInstanceOfSatisfying(TxnException.class,
                    e -> assertThat(e.owner()).isEqualTo(dead));
        } finally {
            sleeper.destroyForcibly();
        }
    }

    private void commitBy(String who, String name) throws Exception {
        if (who.equals("hg")) {
            Files.writeString(repo.resolve(name), name + "\n");
            ProcSupport.Out o = ProcSupport.hg(repo, "commit", "-A", "-m", name, "--config", "ui.timeout=5");
            assertThat(o.rc()).as(o.out()).isZero();
        } else {
            try (Hg lib = Hg.open(repo, waiting(Duration.ofSeconds(5)))) {
                ProcSupport.libCommit(lib, lib.tip().call(), name, name + "\n", null);
            }
        }
    }

    private static String deadOwner() throws Exception {
        Process p = new ProcessBuilder("true").start();
        p.waitFor();
        String self = RepoLock.selfOwner();
        return self.substring(0, self.lastIndexOf(':')) + ":" + p.pid();
    }

    @Test
    void hgAndLibraryCommitConcurrentlyAndEveryCommitLandsWithACleanVerify() throws Exception {
        int n = 25;
        Path bin = root.resolve("bin");
        Files.createDirectories(bin);
        Files.writeString(bin.resolve("hg"), "#!/bin/bash\nulimit -v 4000000\nexec " + ProcSupport.HG + " \"$@\"\n");
        bin.resolve("hg").toFile().setExecutable(true);
        ProcessBuilder pb = ProcSupport.env(new ProcessBuilder("bash", "-c",
                "for i in $(seq 1 " + n + "); do echo $i > h$i; hg commit -A -m h$i --config ui.timeout=120 || exit 1; done"), repo)
                .redirectOutput(root.resolve("loop.log").toFile());
        pb.environment().put("PATH", bin + ":/usr/bin:/bin");
        Process hgLoop = pb.start();
        Process libLoop = ProcSupport.javaBackground(root.resolve("lib.log"), ProcSupport.Child.class, "loop", repo.toString(), "L", Integer.toString(n));
        try {
            assertThat(hgLoop.waitFor(300, TimeUnit.SECONDS)).isTrue();
            assertThat(libLoop.waitFor(300, TimeUnit.SECONDS)).isTrue();
        } finally {
            hgLoop.destroyForcibly();
            libLoop.destroyForcibly();
        }
        assertThat(hgLoop.exitValue()).as(Files.readString(root.resolve("loop.log"))).isZero();
        assertThat(libLoop.exitValue()).as(Files.readString(root.resolve("lib.log"))).isZero();
        assertThat(ProcSupport.hg(repo, "log", "-T", "x").out()).hasSize(1 + 2 * n);
        assertCleanAndNoResidue();
    }
}
