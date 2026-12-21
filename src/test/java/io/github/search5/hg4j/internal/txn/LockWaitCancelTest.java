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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.sig.SignCommit;
import io.github.search5.hg4j.spi.HgEvent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 잠금 대기 중의 취소와 마감, 안내(S02 A-11, A-13; N3): 다른 스레드가 잠금을 쥔 동안 기다리는 모든 획득 지점이 같은 통로로 취소와
 * 마감을 듣고, {@code ui.timeout.warn} 안내와 얻음 이벤트를 낸다. 시간을 재므로 직렬이다.
 */
@Tag("serial")
@SuppressWarnings("try") // 잠금을 쥔 스레드는 닫을 때 놓는 것이 목적이다
class LockWaitCancelTest {
    private Path root;
    private Path repo;
    private List<HgEvent> events;
    private Hg hg;
    private NodeId tip;

    /** 잠금을 다른 스레드에서 쥔다. {@link #release()} 하거나 닫으면 놓는다. */
    private static final class Holder implements AutoCloseable {
        private final CountDownLatch have = new CountDownLatch(1);
        private final CountDownLatch go = new CountDownLatch(1);
        private final Thread t;

        Holder(Path... files) {
            t = new Thread(() -> {
                java.util.ArrayList<RepoLock> locks = new java.util.ArrayList<>();
                try {
                    for (Path f : files) {
                        locks.add(RepoLock.acquire(f, 5000));
                    }
                    have.countDown();
                    go.await();
                } catch (Exception e) {
                    have.countDown();
                } finally {
                    for (int i = locks.size() - 1; i >= 0; i--) {
                        locks.get(i).close();
                    }
                }
            }, "lock-holder");
            t.start();
            try {
                assertThat(have.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }

        void release() {
            go.countDown();
        }

        @Override
        public void close() {
            join();
        }

        /** 놓고 스레드가 끝나기를 기다린다. */
        void join() {
            go.countDown();
            try {
                t.join(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** 얼마 뒤에 취소를 알리는 감시자. */
    private static final class Monitor implements HgProgressMonitor {
        final AtomicBoolean cancel = new AtomicBoolean();

        @Override
        public void beginTask(String title, long totalWork) {
        }

        @Override
        public void update(long completed) {
        }

        @Override
        public void endTask() {
        }

        @Override
        public boolean isCancelled() {
            return cancel.get();
        }

        void cancelLater(long millis) {
            Thread t = new Thread(() -> {
                try {
                    Thread.sleep(millis);
                } catch (InterruptedException e) {
                    return;
                }
                cancel.set(true);
            });
            t.setDaemon(true);
            t.start();
        }
    }

    private HgEnvironment.Builder env() {
        return HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).eventListener(e -> {
            if (e.kind() == HgEvent.Kind.WARNING) {
                events.add(e);
            }
        });
    }

    @BeforeEach
    void setUp() throws Exception {
        events = new CopyOnWriteArrayList<>();
        root = SafeFiles.newTempDir("lwc");
        repo = root.resolve("r");
        hg = Hg.init().setDirectory(repo).setOptions(OpenOptions.defaults().environment(env().build())).call();
        tip = ProcSupport.libCommit(hg, null, "a.txt", "a\n", null);
    }

    @AfterEach
    void tearDown() throws Exception {
        hg.close();
        SafeFiles.deleteTree(root);
    }

    private String phaseroots() throws java.io.IOException {
        Path p = repo.resolve(".hg/store/phaseroots");
        return Files.exists(p) ? Files.readString(p, java.nio.charset.StandardCharsets.ISO_8859_1) : "";
    }

    private Path wlock() {
        return repo.resolve(".hg/wlock");
    }

    private Path storeLock() {
        return repo.resolve(".hg/store/lock");
    }

    private static HgErrorKind kindOf(org.assertj.core.api.ThrowableAssert.ThrowingCallable c) {
        Throwable t = catchThrowable(c);
        assertThat(t).isInstanceOf(HgCancelledException.class);
        return ((HgCancelledException) t).kind();
    }

    private static Throwable catchThrowable(org.assertj.core.api.ThrowableAssert.ThrowingCallable c) {
        try {
            c.call();
            return null;
        } catch (Throwable t) {
            return t;
        }
    }

    private List<String> waitEvents() {
        return events.stream().map(e -> e.attributes().get("lock.kind") + ":" + e.message().split(" ")[0]).toList();
    }

    // ---- 가장 바닥: 잠금 한 개
    @Test
    void repoLockStopsWaitingAsSoonAsCancelledAndNeverBeforeAnyoneAsked() throws Exception {
        Path lock = root.resolve("l");
        try (Holder h = new Holder(lock)) {
            AtomicBoolean cancel = new AtomicBoolean();
            new Thread(() -> {
                try {
                    Thread.sleep(150);
                } catch (InterruptedException e) {
                    return;
                }
                cancel.set(true);
            }).start();
            long t0 = System.nanoTime();
            assertThatThrownBy(() -> RepoLock.acquire(lock, -1, -1, null, cancel::get)).isInstanceOfSatisfying(TxnException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CANCELLED));
            assertThat((System.nanoTime() - t0) / 1_000_000).isBetween(100L, 3000L);
            // 취소가 없으면 기다림 한도까지 기다리고 LOCKED
            assertThatThrownBy(() -> RepoLock.acquire(lock, 100, -1, null, () -> false)).isInstanceOfSatisfying(TxnException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.LOCKED));
            // 잠금이 비어 있으면 취소 요청이 이미 있어도 얻는다(기다림 중에만 듣는다)
            h.join();
            try (RepoLock l = RepoLock.acquire(lock, 0, -1, null, () -> true)) {
                assertThat(l).isNotNull();
            }
        }
    }

    // ---- phase, bookmark 가 잠금 대기 중에 듣는다
    @Test
    void phaseAndBookmarkHearCancelWhileWaitingForLocksAndLeaveTheRepositoryAlone() throws Exception {
        String before = phaseroots();
        for (Path held : List.of(wlock(), storeLock())) {
            try (Holder h = new Holder(held)) {
                Monitor m = new Monitor();
                m.cancelLater(200);
                long t0 = System.nanoTime();
                if (held.equals(storeLock())) { // 로컬 phase 명령은 작업 폴더 잠금을 얻지 않는다(S02 A-16a): 저장소 잠금을 쥐었을 때만 기다린다
                    assertThat(kindOf(() -> hg.phase().setRevisions(List.of(tip)).setPhase(Phase.SECRET).setProgressMonitor(m).call()))
                            .isEqualTo(HgErrorKind.CANCELLED);
                    assertThat((System.nanoTime() - t0) / 1_000_000).as("마감 600초를 기다리지 않고 취소가 닿는다").isLessThan(5000);
                }
                Monitor m2 = new Monitor();
                m2.cancelLater(200);
                assertThat(kindOf(() -> hg.bookmark().setName("x").setTarget(tip).setProgressMonitor(m2).call())).isEqualTo(HgErrorKind.CANCELLED);
            }
        }
        assertThat(phaseroots()).isEqualTo(before);
        assertThat(Files.exists(repo.resolve(".hg/bookmarks"))).isFalse();
        assertThat(Files.exists(repo.resolve(".hg/store/journal"))).isFalse();
        // 잠금은 새 쓰기를 막지 않는다
        hg.bookmark().setName("x").setTarget(tip).call();
    }

    @Test
    void phaseAndBookmarkDeadlinePassingWhileWaitingIsTimeoutNotLocked() throws Exception {
        try (Holder h = new Holder(storeLock())) { // 로컬 phase 명령은 저장소 잠금만 얻는다(S02 A-16a)
            assertThat(kindOf(() -> hg.phase().setRevisions(List.of(tip)).setPhase(Phase.SECRET).setTimeout(Duration.ofMillis(300)).call()))
                    .isEqualTo(HgErrorKind.TIMEOUT);
        }
        try (Holder h = new Holder(wlock())) {
            long t0 = System.nanoTime();
            assertThat(kindOf(() -> hg.bookmark().setName("x").setTarget(tip).setTimeout(Duration.ofMillis(300)).call()))
                    .isEqualTo(HgErrorKind.TIMEOUT);
            assertThat((System.nanoTime() - t0) / 1_000_000).isLessThan(5000);
        }
    }

    @Test
    void commitAndTagHearCancelWhileWaiting() throws Exception {
        try (Holder h = new Holder(storeLock())) {
            Monitor m = new Monitor();
            m.cancelLater(200);
            long t0 = System.nanoTime();
            assertThatThrownBy(() -> hg.commit().setParent(new io.github.search5.hg4j.write.ParentSpec.Node(tip)).setUser(ProcSupport.USER)
                    .setMessage("x").setDate(ProcSupport.WHEN).setProgressMonitor(m)
                    .addChange(new io.github.search5.hg4j.write.FileChange.Put("b", io.github.search5.hg4j.FileContent.of(new byte[] {1}), null))
                    .call()).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CANCELLED));
            assertThat((System.nanoTime() - t0) / 1_000_000).isLessThan(5000);
        }
        assertThat(hg.tip().call()).isEqualTo(tip);
    }

    @Test
    void commitDeadlinePassingWhileWaitingIsTimeout() throws Exception {
        try (Holder h = new Holder(wlock())) {
            assertThat(kindOf(() -> hg.commit().setParent(new io.github.search5.hg4j.write.ParentSpec.Node(tip)).setUser(ProcSupport.USER)
                    .setMessage("x").setDate(ProcSupport.WHEN).setTimeout(Duration.ofMillis(300))
                    .addChange(new io.github.search5.hg4j.write.FileChange.Put("b", io.github.search5.hg4j.FileContent.of(new byte[] {1}), null))
                    .call())).isEqualTo(HgErrorKind.TIMEOUT);
        }
        assertThat(hg.tip().call()).isEqualTo(tip);
    }

    @Test
    void rebuildFncacheDeadlinePassingWhileWaitingIsTimeoutAndMonitorCancelIsCancelled() throws Exception {
        try (Holder h = new Holder(storeLock())) {
            assertThat(kindOf(() -> hg.rebuildFncache().setTimeout(Duration.ofMillis(300)).call())).isEqualTo(HgErrorKind.TIMEOUT);
            Monitor m = new Monitor();
            m.cancelLater(200);
            assertThat(kindOf(() -> hg.rebuildFncache().setProgressMonitor(m).call())).isEqualTo(HgErrorKind.CANCELLED);
        }
    }

    // ---- 훅 묶음 없이 잠금을 얻던 곳들도 같은 안내와 취소
    @Test
    void forkAndVerifyAnnounceAndHearCancelWhileWaiting() throws Exception {
        try (Holder h = new Holder(storeLock())) {
            Monitor m = new Monitor();
            m.cancelLater(300);
            assertThat(kindOf(() -> hg.fork().setDestination(root.resolve("f1")).setProgressMonitor(m).call())).isEqualTo(HgErrorKind.CANCELLED);
            assertThat(Files.exists(root.resolve("f1"))).isFalse();
            Monitor v = new Monitor();
            v.cancelLater(300);
            assertThat(kindOf(() -> hg.verify().setProgressMonitor(v).call())).isEqualTo(HgErrorKind.CANCELLED);
            assertThat(waitEvents()).as("기다리기 시작하자마자 한 번씩, 얻지 못했으므로 얻음은 없음").containsExactly("lock:waiting", "lock:waiting");
        }
        events.clear();
        // 잠깐 기다리다 얻으면 안내 뒤 얻음
        Holder h2 = new Holder(storeLock());
        new Thread(() -> {
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
            h2.release();
        }).start();
        assertThat(hg.verify().call().ok()).isTrue();
        assertThat(waitEvents()).containsExactly("lock:waiting", "lock:got");
        h2.join();
        events.clear();
        Holder h3 = new Holder(storeLock());
        new Thread(() -> {
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
            h3.release();
        }).start();
        assertThat(hg.fork().setDestination(root.resolve("f2")).call().changesetCount()).isEqualTo(1);
        assertThat(waitEvents()).containsExactly("lock:waiting", "lock:got");
        h3.join();
    }

    @Test
    void localSignAndStreamSnapshotAnnounceWhileWaiting() throws Exception {
        OpenRepo open = OpenRepo.open(repo, env().build());
        try (Holder h = new Holder(wlock())) {
            new Thread(() -> {
                try {
                    Thread.sleep(400);
                } catch (InterruptedException e) {
                    return;
                }
                h.release();
            }).start();
            // 서명 바이트의 모양은 이 시험이 보는 것이 아니다: 잠금을 얻은 뒤의 거절이든 성공이든 안내는 이미 나갔다
            try {
                SignCommit.local(open, 5000, false, List.of(tip.toBytes()), List.of(new byte[] {(byte) 0x88, 1, 0}));
            } catch (java.io.IOException expected) {
                // 모양이 맞지 않는 서명
            }
            assertThat(waitEvents()).containsExactly("wlock:waiting", "wlock:got");
        }
        events.clear();
        try (Holder h = new Holder(storeLock())) {
            Monitor m = new Monitor();
            m.cancelLater(200);
            assertThatThrownBy(() -> io.github.search5.hg4j.internal.exchange.StreamClone.snapshot(open.layout(), false,
                    LockWait.of(open, 5000, m::isCancelled), () -> { }, () -> { })).isInstanceOfSatisfying(TxnException.class,
                            e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CANCELLED));
            assertThat(waitEvents()).containsExactly("lock:waiting");
        }
    }

    // ---- 잠금 훅(S03 H-25a, U-S03-9): 대기 전에 한 번
    private Hg hookedHg(Path counts, Duration lockTimeout) throws Exception {
        Files.writeString(repo.resolve(".hg/hgrc"),
                "[hooks]\nprewlock.count = echo wlock >> " + counts + "\nprelock.count = echo lock >> " + counts + "\n");
        return Hg.open(repo, OpenOptions.defaults().environment(env().limits(HgLimits.builder().lockTimeout(lockTimeout).build()).build()));
    }

    @Test
    void lockHooksRunOnceBeforeWaitingEvenWhenTheWaitSucceedsOrTimesOut() throws Exception {
        Path counts = root.resolve("counts");
        // 대기 끝에 얻는 경우: 훅은 한 번씩만
        try (Hg lib = hookedHg(counts, Duration.ofSeconds(30)); Holder h = new Holder(wlock())) {
            new Thread(() -> {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    return;
                }
                h.release();
            }).start();
            ProcSupport.libCommit(lib, lib.tip().call(), "w1.txt", "w1\n", null);
        }
        assertThat(Files.readAllLines(counts)).containsExactly("wlock", "lock");
        Files.delete(counts);
        // wlock 을 남이 쥐고 시간이 지나면: prewlock 만 한 번 돌고 거절
        try (Hg lib = hookedHg(counts, Duration.ofMillis(300)); Holder h = new Holder(wlock())) {
            assertThatThrownBy(() -> ProcSupport.libCommit(lib, lib.tip().call(), "w2.txt", "w2\n", null)).isInstanceOfSatisfying(HgException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.LOCKED));
        }
        assertThat(Files.readAllLines(counts)).containsExactly("wlock");
        Files.delete(counts);
        // store lock 만 남이 쥐면: prewlock, prelock 이 모두 돈 뒤 거절
        try (Hg lib = hookedHg(counts, Duration.ofMillis(300)); Holder h = new Holder(storeLock())) {
            assertThatThrownBy(() -> ProcSupport.libCommit(lib, lib.tip().call(), "w3.txt", "w3\n", null)).isInstanceOfSatisfying(HgException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.LOCKED));
        }
        assertThat(Files.readAllLines(counts)).containsExactly("wlock", "lock");
        // 취소로 끝나도 훅은 한 번씩만
        Files.delete(counts);
        try (Hg lib = hookedHg(counts, Duration.ofSeconds(30)); Holder h = new Holder(storeLock())) {
            Monitor m = new Monitor();
            m.cancelLater(200);
            assertThatThrownBy(() -> lib.phase().setRevisions(List.of(lib.tip().call())).setPhase(Phase.SECRET).setProgressMonitor(m).call())
                    .isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CANCELLED));
        }
        assertThat(Files.readAllLines(counts)).as("로컬 phase 명령은 prelock 만 한 번(S03 H-26c)").containsExactly("lock");
    }

    // ---- stream bundle 의 잠금 대기는 ui.timeout, lockTimeout 을 따른다(331번; 이전에는 고정 30초)
    @Test
    void streamBundleLockWaitFollowsTheConfiguredTimeoutInsteadOfAFixedThirtySeconds() throws Exception {
        io.github.search5.hg4j.transport.BundleSpec stream = io.github.search5.hg4j.transport.BundleSpec.parse("none-v2;stream=v2");
        Path out = root.resolve("s.hg");
        // 응용 한도(lockTimeout)가 더 작으면 그것
        try (Hg lib = Hg.open(repo, OpenOptions.defaults().environment(env().limits(HgLimits.builder()
                .lockTimeout(Duration.ofMillis(600)).build()).build())); Holder h = new Holder(storeLock())) {
            long t0 = System.nanoTime();
            assertThatThrownBy(() -> lib.bundle().setOutput(out).setSpec(stream).setAll(true).call()).isInstanceOfSatisfying(HgException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.LOCKED));
            assertThat((System.nanoTime() - t0) / 1_000_000L).as("lockTimeout 600ms 를 따름").isLessThan(10_000);
        }
        // 저장소 설정 ui.timeout 이 더 작으면 그것
        Files.writeString(repo.resolve(".hg/hgrc"), "[ui]\ntimeout = 1\n");
        try (Hg lib = Hg.open(repo, OpenOptions.defaults().environment(env().build())); Holder h = new Holder(storeLock())) {
            long t0 = System.nanoTime();
            assertThatThrownBy(() -> lib.bundle().setOutput(out).setSpec(stream).setAll(true).call()).isInstanceOfSatisfying(HgException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.LOCKED));
            assertThat((System.nanoTime() - t0) / 1_000_000L).as("ui.timeout 1초를 따름").isLessThan(10_000);
        }
    }
}
