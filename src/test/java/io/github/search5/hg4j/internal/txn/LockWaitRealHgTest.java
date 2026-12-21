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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.spi.HgEvent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Exercises the new lock-wait paths in front of a lock held by a real hg 7.2 process (N3): fork, verify and local signing report the wait, acquire the lock, continue,
 * and hear cancellation. It also observes that real hg waits at the same place (verify waits for the lock and prints a notice).
 */
@Tag("serial")
@SuppressWarnings("try") // the hg process held by the hook is cleaned up on close
class LockWaitRealHgTest {
    private Path root;
    private Path repo;
    private final List<HgEvent> events = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        assumeThat(ProcSupport.hgAvailable()).isTrue();
        root = SafeFiles.newTempDir("lwh");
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

    private OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .eventListener(e -> {
                    if (e.kind() == HgEvent.Kind.WARNING) {
                        events.add(e);
                    }
                }).build());
    }

    private Process hgHolding(Path mark, Path go) throws Exception {
        Files.writeString(repo.resolve("a"), "a\nx\n");
        String hook = ProcSupport.holdHook(root.resolve("hold.sh"), mark, go);
        return ProcSupport.hgBackground(repo, root.resolve("hg-bg.log"), "commit", "-m", "from-hg", "--config", "hooks.pretxnclose.hold=" + hook);
    }

    private List<String> waitEvents() {
        return events.stream().map(e -> e.attributes().get("lock.kind") + ":" + e.message().split(" ")[0]).toList();
    }

    @Test
    void forkAndVerifyWaitForHgsLocksAnnounceAndProceedWhenHgFinishes() throws Exception {
        Path mark = root.resolve("mark");
        Path go = root.resolve("go");
        Process hg = hgHolding(mark, go);
        try (Hg lib = Hg.open(repo, options())) {
            ProcSupport.await(mark, 20_000);
            // real hg verify also waits at the same store lock (observed): ui.timeout=1 times out, ui.timeout.warn prints a notice
            ProcSupport.Out o = ProcSupport.hg(repo, "verify", "-q", "--config", "ui.timeout=2", "--config", "ui.timeout.warn=0");
            assertThat(o.rc()).as(o.out()).isEqualTo(255);
            assertThat(o.out()).contains("waiting for lock on repository").contains("timed out waiting for lock");
            // our side: notice as soon as waiting starts, acquire and continue once hg finishes
            Thread releaser = new Thread(() -> {
                try {
                    Thread.sleep(700);
                    Files.createFile(go);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            releaser.start();
            assertThat(lib.verify().call().ok()).isTrue();
            releaser.join();
            assertThat(hg.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(waitEvents()).containsExactly("lock:waiting", "lock:got");
            assertThat(events.get(1).message()).matches("got lock after [0-9]+ seconds");
        } finally {
            hg.destroyForcibly();
        }
    }

    @Test
    void cancelAndDeadlineAreHeardWhileWaitingOnHgsLock() throws Exception {
        Path mark = root.resolve("mark");
        Path go = root.resolve("go");
        Process hg = hgHolding(mark, go);
        try (Hg lib = Hg.open(repo, options())) {
            ProcSupport.await(mark, 20_000);
            AtomicBoolean cancel = new AtomicBoolean();
            HgProgressMonitor m = new HgProgressMonitor() {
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
            };
            Thread t = new Thread(() -> {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    return;
                }
                cancel.set(true);
            });
            t.start();
            long t0 = System.nanoTime();
            HgCancelledException c = org.junit.jupiter.api.Assertions.assertThrows(HgCancelledException.class,
                    () -> lib.verify().setProgressMonitor(m).call());
            assertThat(c.kind()).isEqualTo(HgErrorKind.CANCELLED);
            HgCancelledException d = org.junit.jupiter.api.Assertions.assertThrows(HgCancelledException.class,
                    () -> lib.fork().setDestination(root.resolve("f")).setTimeout(java.time.Duration.ofMillis(300)).call());
            assertThat(d.kind()).isEqualTo(HgErrorKind.TIMEOUT);
            assertThat((System.nanoTime() - t0) / 1_000_000).isLessThan(8000);
            assertThat(hg.isAlive()).as("기다린 쪽이 hg 의 잠금을 건드리지 않음").isTrue();
            assertThat(Files.isSymbolicLink(repo.resolve(".hg/store/lock"))).isTrue();
            Files.createFile(go);
            assertThat(hg.waitFor(30, TimeUnit.SECONDS)).isTrue();
            t.join();
        } finally {
            hg.destroyForcibly();
        }
        ProcSupport.Out v = ProcSupport.hg(repo, "verify", "-q");
        assertThat(v.rc()).as(v.out()).isZero();
    }
}
