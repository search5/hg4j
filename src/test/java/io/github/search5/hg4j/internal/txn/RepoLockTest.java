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

import io.github.search5.hg4j.errors.HgErrorKind;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** The lock rules of S02 section 2 (A-4 to A-20). */
// serial only: includes a test that measures the lock wait time (150 ms)
@Tag("serial")
class RepoLockTest {
    private Path dir;
    private Path lock;

    @BeforeEach
    void setUp() throws IOException {
        dir = SafeFiles.newTempDir("lock");
        lock = dir.resolve("lock");
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(dir);
    }

    private static long deadPid() throws Exception {
        Process p = new ProcessBuilder("true").start();
        p.waitFor();
        return p.pid();
    }

    private static String me() {
        return RepoLock.selfOwner();
    }

    private static String sameNsWithPid(long pid) {
        String m = me();
        return m.substring(0, m.lastIndexOf(':') + 1) + pid;
    }

    @Test
    void ownerStringShape() {
        // A-5: <host>/<ns in hex>:<pid>
        assertThat(me()).matches("[^/:]+/[0-9a-f]+:" + ProcessHandle.current().pid());
    }

    @Test
    void acquireCreatesSymlinkWithOwnerAndReleaseRemoves() throws Exception {
        try (RepoLock l = RepoLock.acquire(lock, 0)) {
            assertThat(Files.isSymbolicLink(lock)).isTrue();
            assertThat(Files.readSymbolicLink(lock).toString()).isEqualTo(me());
            assertThat(RepoLock.ownerOf(lock)).contains(me());
            assertThat(l.brokeStale()).isFalse();
        }
        assertThat(Files.exists(lock, java.nio.file.LinkOption.NOFOLLOW_LINKS)).isFalse();
    }

    @Test
    void ownerOfReadsRegularFile() throws Exception {
        Files.writeString(lock, "somehost/ab:42");
        assertThat(RepoLock.ownerOf(lock)).contains("somehost/ab:42");
    }

    @Test
    void reentrantInSameThread() throws Exception {
        try (RepoLock a = RepoLock.acquire(lock, 0)) {
            try (RepoLock b = RepoLock.acquire(lock, 0)) {
                assertThat(b).isNotNull();
                assertThat(Files.isSymbolicLink(lock)).isTrue();
            }
            assertThat(Files.isSymbolicLink(lock)).as("바깥이 놓일 때까지 남는다").isTrue();
            assertThat(a).isNotNull();
        }
        assertThat(Files.exists(lock, java.nio.file.LinkOption.NOFOLLOW_LINKS)).isFalse();
    }

    @Test
    void otherThreadOfSameJvmIsExcluded() throws Exception {
        // A-18: another thread does not regard the lock as its own even with the same pid
        try (RepoLock a = RepoLock.acquire(lock, 0)) {
            AtomicReference<Throwable> err = new AtomicReference<>();
            Thread t = new Thread(() -> {
                try (RepoLock b = RepoLock.acquire(lock, 0)) {
                    err.set(new AssertionError("얻으면 안 된다" + b));
                } catch (Throwable e) {
                    err.set(e);
                }
            });
            t.start();
            t.join();
            assertThat(err.get()).isInstanceOf(TxnException.class);
            TxnException e = (TxnException) err.get();
            assertThat(e.kind()).isEqualTo(HgErrorKind.LOCKED);
            assertThat(e.owner()).isEqualTo(me());
            assertThat(a).isNotNull();
        }
    }

    @Test
    void staleOwnerJudgments() throws Exception {
        long dead = deadPid();
        assertThat(RepoLock.isStale(sameNsWithPid(dead))).as("같은 host/ns, 죽은 pid").isTrue();
        assertThat(RepoLock.isStale(me())).as("살아 있는 자기").isFalse();
        String m = me();
        String host = m.substring(0, m.indexOf('/'));
        assertThat(RepoLock.isStale("otherhost" + m.substring(m.indexOf('/')).replaceAll(":\\d+$", ":" + dead)))
                .as("다른 host").isFalse();
        assertThat(RepoLock.isStale(host + "/0:" + dead)).as("다른 ns").isFalse();
        assertThat(RepoLock.isStale(host + ":" + dead)).as("ns 없음").isFalse();
        assertThat(RepoLock.isStale("1/" + "1:1")).isFalse();
        for (String junk : new String[] {"garbage", "host:abc", ":", "", host + "/x:", host + "/" + "1:-3"}) {
            assertThat(RepoLock.isStale(junk)).as("해석 불가 '%s' 는 잡혀 있음(A-10)", junk).isFalse();
        }
    }

    @Test
    void staleLockIsBrokenAndAcquired() throws Exception {
        Files.createSymbolicLink(lock, Path.of(sameNsWithPid(deadPid())));
        try (RepoLock l = RepoLock.acquire(lock, 0)) {
            assertThat(l.brokeStale()).isTrue();
            assertThat(RepoLock.ownerOf(lock)).contains(me());
            assertThat(Files.exists(Path.of(lock + ".break"), java.nio.file.LinkOption.NOFOLLOW_LINKS)).isFalse();
        }
    }

    @Test
    void staleRegularFileLockIsAlsoBroken() throws Exception {
        Files.writeString(lock, sameNsWithPid(deadPid()));
        try (RepoLock l = RepoLock.acquire(lock, 0)) {
            assertThat(l.brokeStale()).isTrue();
        }
    }

    @Test
    void staleBreakFileIsCleaned() throws Exception {
        // A-9: if .break itself is stale, it is cleaned up and the acquisition proceeds
        long dead = deadPid();
        Files.createSymbolicLink(lock, Path.of(sameNsWithPid(dead)));
        Files.createSymbolicLink(Path.of(lock + ".break"), Path.of(sameNsWithPid(dead)));
        try (RepoLock l = RepoLock.acquire(lock, 0)) {
            assertThat(l.brokeStale()).isTrue();
        }
    }

    @Test
    void liveBreakOwnerBlocksBreaking() throws Exception {
        // A-9: a live .break owned by someone else is not broken. The owner in the error is the target lock's
        String stale = sameNsWithPid(deadPid());
        Files.createSymbolicLink(lock, Path.of(stale));
        Files.createSymbolicLink(Path.of(lock + ".break"), Path.of(me()));
        assertThatThrownBy(() -> RepoLock.acquire(lock, 0)).isInstanceOfSatisfying(TxnException.class, e -> {
            assertThat(e.kind()).isEqualTo(HgErrorKind.LOCKED);
            assertThat(e.owner()).isEqualTo(stale);
        });
    }

    @Test
    void heldByOtherHostTimesOutWithOwner() throws Exception {
        Files.createSymbolicLink(lock, Path.of("otherhost/1:1"));
        long t0 = System.nanoTime();
        assertThatThrownBy(() -> RepoLock.acquire(lock, 200)).isInstanceOfSatisfying(TxnException.class, e -> {
            assertThat(e.kind()).isEqualTo(HgErrorKind.LOCKED);
            assertThat(e.owner()).isEqualTo("otherhost/1:1");
            assertThat(e.getMessage()).doesNotContain("otherhost").doesNotContain(dir.toString());
        });
        assertThat((System.nanoTime() - t0) / 1_000_000).isGreaterThanOrEqualTo(150);
    }

    @Test
    void waitingSucceedsWhenReleased() throws Exception {
        // A-12: if the lock is released while waiting, acquisition continues and succeeds
        Files.createSymbolicLink(lock, Path.of("otherhost/1:1"));
        CountDownLatch go = new CountDownLatch(1);
        Thread t = new Thread(() -> {
            try {
                go.await();
                Thread.sleep(150);
                Files.delete(lock);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        t.start();
        go.countDown();
        try (RepoLock l = RepoLock.acquire(lock, 5000)) {
            assertThat(RepoLock.ownerOf(lock)).contains(me());
            assertThat(l).isNotNull();
        }
        t.join();
    }

    @Test
    void doesNotRemoveSomeoneElsesLockOnRelease() throws Exception {
        RepoLock l = RepoLock.acquire(lock, 0);
        Files.delete(lock);
        Files.createSymbolicLink(lock, Path.of("otherhost/1:1"));
        l.close();
        assertThat(RepoLock.ownerOf(lock)).contains("otherhost/1:1");
    }

    @Test
    void permissionDeniedIsReportedWithoutPath() throws Exception {
        Path ro = dir.resolve("ro");
        Files.createDirectory(ro);
        if (!ro.toFile().setWritable(false) || ro.toFile().canWrite()) {
            return; // environments such as root where permissions do not block
        }
        try {
            assertThatThrownBy(() -> RepoLock.acquire(ro.resolve("lock"), 0)).isInstanceOfSatisfying(TxnException.class,
                    e -> {
                        assertThat(e.kind()).isEqualTo(HgErrorKind.IO);
                        assertThat(e.getMessage()).doesNotContain(dir.toString());
                    });
        } finally {
            ro.toFile().setWritable(true);
        }
    }
}
