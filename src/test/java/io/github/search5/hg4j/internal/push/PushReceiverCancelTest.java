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
package io.github.search5.hg4j.internal.push;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.BundleReader;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.exchange.PartParam;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.txn.RepoLock;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Cancellation while waiting for the store lock on the server receive path ({@link PushReceiver}, used by both HTTP and SSH).
 * While another writer holds the repository lock, once the request's cancellation check turns true the receiver stops waiting
 * (it does not run out the default 600-second limit), finishes with a rejection, and leaves the repository unchanged.
 * Requires a real {@code hg} to build the bundle and verify the result. It measures elapsed time, so it runs serially.
 */
@Tag("serial")
@SuppressWarnings("try")
class PushReceiverCancelTest {
    private static byte[] bundle2Body(Path dir, Path src) throws Exception {
        Path f = dir.resolve("b.hg");
        assertThat(TestHg.run(src, "-R", src.toString(), "bundle", "-q", "--base", "null", "--type", "none-v2", f.toString()).rc()).isZero();
        byte[] cg = null;
        try (InputStream in = Files.newInputStream(f); BundleReader r = BundleReader.open(in, ExchangeLimits.defaults())) {
            Part p;
            while ((p = r.nextPart()) != null) {
                if (p.kind().equals("changegroup")) {
                    cg = p.payload().readAllBytes();
                }
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
            w.writePart("REPLYCAPS", List.of(), "HG20\nchangegroup=01,02,03".getBytes(StandardCharsets.ISO_8859_1));
            try (OutputStream po = w.beginPart("CHANGEGROUP", List.of(PartParam.mandatory("version", "02")))) {
                po.write(cg);
            }
            w.finish();
        }
        return out.toByteArray();
    }

    /** Holds the lock on another thread (the same thread would re-enter and acquire it again); closing releases it. */
    private static final class Holder implements AutoCloseable {
        private final java.util.concurrent.CountDownLatch have = new java.util.concurrent.CountDownLatch(1);
        private final java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        private final Thread t;

        Holder(Path file) throws InterruptedException {
            t = new Thread(() -> {
                try (RepoLock l = RepoLock.acquire(file, 5000)) {
                    have.countDown();
                    go.await();
                } catch (Exception e) {
                    have.countDown();
                }
            }, "lock-holder");
            t.start();
            assertThat(have.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        }

        @Override
        public void close() throws InterruptedException {
            go.countDown();
            t.join(10_000);
        }
    }

    private static void cancelSoon(AtomicBoolean flag) {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(400);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            flag.set(true);
        }, "cancel-soon");
        t.setDaemon(true);
        t.start();
    }

    @Test
    void unbundleWaitingForTheStoreLockEndsWhenTheRequestIsCancelled() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("pushcancel-");
        try {
            Path src = dir.resolve("src");
            assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
            Files.writeString(src.resolve("x"), "x\n");
            assertThat(TestHg.run(src, "-R", src.toString(), "ci", "-qAm", "x", "-d", "2 0").rc()).isZero();
            byte[] body = bundle2Body(dir, src);
            Path dest = dir.resolve("dest");
            assertThat(TestHg.run(dir, "init", dest.toString()).rc()).isZero();
            OpenRepo open = OpenRepo.open(dest, HgEnvironment.builder().build());
            AtomicBoolean cancel = new AtomicBoolean();
            try (Holder held = new Holder(dest.resolve(".hg/store/lock"))) {
                cancelSoon(cancel);
                long t0 = System.nanoTime();
                PushResponse r = new PushReceiver(open, new PushPolicy())
                        .unbundle(new UnbundleRequest(new ByteArrayInputStream(body)).cancelled(cancel::get));
                long ms = (System.nanoTime() - t0) / 1_000_000L;
                assertThat(r.rejected()).isTrue();
                assertThat(ms).as("취소 뒤 곧 끝남").isLessThan(5_000);
                assertThat(new String(r.bodyBytes(), StandardCharsets.UTF_8)).contains("cancelled");
            }
            assertThat(TestHg.run(dest, "-R", dest.toString(), "log", "-T", "{rev} ").out().trim()).isEmpty();
            assertThat(TestHg.run(dest, "-R", dest.toString(), "verify", "-q").rc()).isZero();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void pushkeyWaitingForTheStoreLockEndsWhenTheRequestIsCancelled() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("pushkeycancel-");
        try {
            Path dest = dir.resolve("dest");
            assertThat(TestHg.run(dir, "init", dest.toString()).rc()).isZero();
            Files.writeString(dest.resolve("x"), "x\n");
            assertThat(TestHg.run(dest, "-R", dest.toString(), "ci", "-qAm", "x", "-d", "2 0").rc()).isZero();
            String tip = TestHg.run(dest, "-R", dest.toString(), "log", "-r", "tip", "-T", "{node}").out().trim();
            OpenRepo open = OpenRepo.open(dest, HgEnvironment.builder().build());
            AtomicBoolean cancel = new AtomicBoolean();
            try (Holder held = new Holder(dest.resolve(".hg/store/lock"))) {
                cancelSoon(cancel);
                long t0 = System.nanoTime();
                PushResponse r = new PushReceiver(open, new PushPolicy())
                        .pushkey(new PushkeyRequest("bookmarks", "m".getBytes(StandardCharsets.UTF_8), "", tip).cancelled(cancel::get));
                long ms = (System.nanoTime() - t0) / 1_000_000L;
                assertThat(r.rejected()).isTrue();
                assertThat(ms).as("취소 뒤 곧 끝남").isLessThan(5_000);
            }
            assertThat(TestHg.run(dest, "-R", dest.toString(), "bookmarks").out()).doesNotContain(" m ");
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
