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
package io.github.search5.hg4j.internal.wire;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.txn.RepoLock;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * The cancellation check of a {@code batch} request reaches the commands inside it: a {@code pushkey} that waits for the
 * repository lock and the hooks of a {@code listkeys} stop when the outer request is cancelled, instead of running
 * until the lock wait limit or until the hook ends. The test measures time, so it runs serially.
 */
@Tag("serial")
@SuppressWarnings("try")
class BatchCancelTest {
    /** Holds a lock on another thread (the same thread could enter it again) until closed. */
    private static final class Holder implements AutoCloseable {
        private final CountDownLatch have = new CountDownLatch(1);
        private final CountDownLatch go = new CountDownLatch(1);
        private final Thread t;

        Holder(Path file) throws InterruptedException {
            t = new Thread(() -> {
                try (RepoLock l = RepoLock.acquire(file, 5000)) {
                    have.countDown();
                    go.await();
                } catch (Exception e) {
                    have.countDown();
                }
            }, "batch-lock-holder");
            t.start();
            assertThat(have.await(10, TimeUnit.SECONDS)).isTrue();
        }

        @Override
        public void close() throws InterruptedException {
            go.countDown();
            t.join(10_000);
        }
    }

    private static Path repo(Path dir) throws Exception {
        Path r = dir.resolve("r");
        assertThat(TestHg.run(dir, "init", r.toString()).rc()).isZero();
        Files.writeString(r.resolve("x"), "x\n");
        assertThat(TestHg.run(r, "-R", r.toString(), "ci", "-qAm", "x", "-d", "2 0").rc()).isZero();
        return r;
    }

    private static void cancelSoon(AtomicBoolean cancel) {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(700);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            cancel.set(true);
        });
        t.setDaemon(true);
        t.start();
    }

    @Test
    void aPushkeyInABatchWaitingForTheStoreLockEndsWhenTheRequestIsCancelled() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("batchcancel-");
        try {
            Path r = repo(dir);
            String tip = TestHg.run(r, "-R", r.toString(), "log", "-r", "tip", "-T", "{node}").out().trim();
            AtomicBoolean cancel = new AtomicBoolean();
            WireRequest q = WireRequest.of("batch", WireRequest.Transport.SSH)
                    .arg("cmds", ("pushkey namespace=bookmarks,key=m,old=,new=" + tip).getBytes(StandardCharsets.ISO_8859_1))
                    .cancelled(cancel::get);
            boolean answered = false;
            long ms;
            try (Holder held = new Holder(r.resolve(".hg/store/lock"))) {
                cancelSoon(cancel);
                long t0 = System.nanoTime();
                try (WireResponse resp = new WireServer(WireReplay.open(r), new WireOptions()).execute(q)) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    resp.writeTo(out);
                    answered = resp.kind() == WireResponse.Kind.TEXT && out.toString(StandardCharsets.ISO_8859_1).startsWith("1");
                } catch (IOException | RuntimeException expected) {
                    // a cancelled request ends with a failure answer or an exception
                }
                ms = (System.nanoTime() - t0) / 1_000_000L;
            }
            assertThat(answered).isFalse();
            assertThat(ms).as("ends soon after the cancellation").isLessThan(5_000);
            assertThat(TestHg.run(r, "-R", r.toString(), "bookmarks").out()).doesNotContain(" m ");
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void theHooksOfAListkeysInABatchSeeTheCancellationOfTheRequest() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("batchcancel-");
        try {
            Path r = repo(dir);
            Files.writeString(r.resolve(".hg/hgrc"), "[hooks]\nprelistkeys = sleep 30\n");
            AtomicBoolean cancel = new AtomicBoolean();
            WireRequest q = WireRequest.of("batch", WireRequest.Transport.SSH)
                    .arg("cmds", "listkeys namespace=bookmarks".getBytes(StandardCharsets.ISO_8859_1))
                    .cancelled(cancel::get);
            cancelSoon(cancel);
            long t0 = System.nanoTime();
            boolean answered = false;
            try (WireResponse resp = new WireServer(WireReplay.open(r), new WireOptions()).execute(q)) {
                resp.writeTo(new ByteArrayOutputStream());
                answered = resp.kind() == WireResponse.Kind.TEXT;
            } catch (IOException | RuntimeException expected) {
                // a cancelled request ends with a failure answer or an exception
            }
            assertThat(answered).isFalse();
            assertThat((System.nanoTime() - t0) / 1_000_000L).as("the hook is stopped").isLessThan(10_000);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
