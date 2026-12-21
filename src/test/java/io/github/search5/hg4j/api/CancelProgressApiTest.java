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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.query.ArchiveFormat;
import io.github.search5.hg4j.spi.CloneBundlePublisher;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * Deadlines and progress monitoring (the CancellableCommand contract, 00 1.6): an expired deadline ends with TIMEOUT and a cancelling monitor ends with CANCELLED. Neither changes the
 * repository, and progress reporting always calls beginTask and endTask as a pair, even when the command ends by cancellation or error.
 */
class CancelProgressApiTest {
    private static RepoBundle repos;
    private Path work;

    /** A monitor that records the order of the calls it receives. */
    private static final class Rec implements HgProgressMonitor {
        final AtomicBoolean cancel = new AtomicBoolean();
        final AtomicBoolean cancelAfterUpdate = new AtomicBoolean();
        final List<String> events = new ArrayList<>();
        final AtomicLong updated = new AtomicLong();

        @Override
        public void beginTask(String title, long totalWork) {
            events.add("begin");
        }

        @Override
        public void update(long completed) {
            events.add("update");
            updated.addAndGet(completed);
            if (cancelAfterUpdate.get()) {
                cancel.set(true);
            }
        }

        @Override
        public void endTask() {
            events.add("end");
        }

        @Override
        public boolean isCancelled() {
            return cancel.get();
        }

        long count(String what) {
            return events.stream().filter(what::equals).count();
        }

        void assertPaired() {
            assertThat(count("begin")).as(events.toString()).isPositive().isEqualTo(count("end"));
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")), "hg 가 없다");
        synchronized (CancelProgressApiTest.class) {
            if (repos == null) {
                repos = Vectors.bundle("S08", "repos.tar.xz");
            }
        }
        work = SafeFiles.newTempDir("cancel-");
    }

    @AfterEach
    void tearDown() throws IOException {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private Path copy(String name, String as) throws IOException {
        Path src = repos.master().resolve(name);
        if (java.nio.file.Files.isDirectory(src)) {
            S08VectorTest.copyTree(src, work.resolve(as));
        } else {
            Files.copy(src, work.resolve(as));
        }
        return work.resolve(as);
    }

    private static void assertCancelled(org.assertj.core.api.ThrowableAssert.ThrowingCallable c, HgErrorKind kind) {
        assertThatThrownBy(c).isInstanceOf(HgCancelledException.class).extracting(e -> ((HgCancelledException) e).kind()).isEqualTo(kind);
    }

    private List<String> log(Path repo) throws Exception {
        return List.of(S08VectorTest.hg(work, S08VectorTest.repoArgs(repo, "log", "--hidden", "-r", "sort(all(), node)", "-T",
                "{node|short} {phase}\n")).out().split("\n"));
    }

    // ---- archive
    @Test
    void archiveHonoursCancelDeadlineAndProgress() throws Exception {
        Path src = copy("src", "src");
        try (Hg h = Hg.open(src)) {
            NodeId tip = h.tip().call();
            Path out = work.resolve("a.tar");
            Rec cancelled = new Rec();
            cancelled.cancel.set(true);
            assertCancelled(() -> h.archive().setRevision(tip).setDestination(out).setProgressMonitor(cancelled).call(),
                    HgErrorKind.CANCELLED);
            assertThat(Files.exists(out)).isFalse();
            cancelled.assertPaired();
            assertCancelled(() -> h.archive().setRevision(tip).setDestination(out).setTimeout(Duration.ofNanos(1)).call(),
                    HgErrorKind.TIMEOUT);
            assertThat(Files.exists(out)).isFalse();
            Rec progress = new Rec();
            assertThat(h.archive().setRevision(tip).setDestination(out).setProgressMonitor(progress).call().fileCount()).isPositive();
            progress.assertPaired();
            assertThat(progress.updated.get()).isPositive();
            // cancellation while writing (after the first progress report)
            Rec mid = new Rec();
            mid.cancelAfterUpdate.set(true);
            Path out2 = work.resolve("b.tar");
            assertCancelled(() -> h.archive().setRevision(tip).setDestination(out2).setProgressMonitor(mid).call(), HgErrorKind.CANCELLED);
            assertThat(Files.exists(out2)).isFalse();
            mid.assertPaired();
            Rec toStream = new Rec();
            toStream.cancel.set(true);
            assertCancelled(() -> h.archive().setRevision(tip).setFormat(ArchiveFormat.TAR).setOutput(new ByteArrayOutputStream())
                    .setProgressMonitor(toStream).call(), HgErrorKind.CANCELLED);
            toStream.assertPaired();
        }
    }

    // ---- bundle
    @Test
    void bundleHonoursCancelDeadlineAndProgress() throws Exception {
        Path src = copy("src", "src");
        try (Hg h = Hg.open(src)) {
            Path out = work.resolve("o.hg");
            Rec cancelled = new Rec();
            cancelled.cancel.set(true);
            assertCancelled(() -> h.bundle().setOutput(out).setAll(true).setProgressMonitor(cancelled).call(), HgErrorKind.CANCELLED);
            assertThat(Files.exists(out)).isFalse();
            cancelled.assertPaired();
            assertCancelled(() -> h.bundle().setOutput(out).setAll(true).setTimeout(Duration.ofNanos(1)).call(), HgErrorKind.TIMEOUT);
            assertThat(Files.exists(out)).isFalse();
            Rec progress = new Rec();
            assertThat(h.bundle().setOutput(out).setAll(true).setProgressMonitor(progress).call().written()).isTrue();
            progress.assertPaired();
            assertThat(progress.updated.get()).isPositive();
            Rec toSink = new Rec();
            toSink.cancel.set(true);
            assertCancelled(() -> h.bundle().setSink(new ByteArrayOutputStream()).setAll(true).setProgressMonitor(toSink).call(),
                    HgErrorKind.CANCELLED);
            toSink.assertPaired();
        }
    }

    // ---- unbundle
    @Test
    void unbundleHonoursCancelAndProgressAndLeavesTheRepositoryUnchanged() throws Exception {
        Path bundle = copy("b-none-v2.hg", "b.hg");
        Path dst = copy("empty", "dst");
        List<String> before = log(dst);
        try (Hg h = Hg.open(dst)) {
            Rec cancelled = new Rec();
            cancelled.cancel.set(true);
            assertCancelled(() -> h.unbundle().setSource(bundle).setProgressMonitor(cancelled).call(), HgErrorKind.CANCELLED);
            cancelled.assertPaired();
            assertCancelled(() -> h.unbundle().setSource(bundle).setTimeout(Duration.ofNanos(1)).call(), HgErrorKind.TIMEOUT);
            assertThat(log(dst)).isEqualTo(before);
            Rec progress = new Rec();
            assertThat(h.unbundle().setSource(bundle).setProgressMonitor(progress).call().newNodes()).isNotEmpty();
            progress.assertPaired();
        }
    }

    // ---- fork
    @Test
    void forkHonoursCancelAndProgressAndLeavesNoDestination() throws Exception {
        Path src = copy("src", "src");
        Path dst = work.resolve("fork-dst");
        try (Hg h = Hg.open(src)) {
            Rec cancelled = new Rec();
            cancelled.cancel.set(true);
            assertCancelled(() -> h.fork().setDestination(dst).setProgressMonitor(cancelled).call(), HgErrorKind.CANCELLED);
            assertThat(Files.exists(dst)).isFalse();
            cancelled.assertPaired();
            assertCancelled(() -> h.fork().setDestination(dst).setTimeout(Duration.ofNanos(1)).call(), HgErrorKind.TIMEOUT);
            assertThat(Files.exists(dst)).isFalse();
            Rec progress = new Rec();
            assertThat(h.fork().setDestination(dst).setProgressMonitor(progress).call().changesetCount()).isPositive();
            progress.assertPaired();
        }
    }

    // ---- phase, bookmark
    @Test
    void phaseAndBookmarkHonourCancelDeadlineAndProgress() throws Exception {
        Path src = copy("src", "src");
        List<String> before = log(src);
        try (Hg h = Hg.open(src)) {
            NodeId tip = h.tip().call();
            Rec cancelled = new Rec();
            cancelled.cancel.set(true);
            assertCancelled(() -> h.phase().setRevisions(List.of(tip)).setPhase(Phase.PUBLIC).setProgressMonitor(cancelled).call(),
                    HgErrorKind.CANCELLED);
            cancelled.assertPaired();
            assertCancelled(() -> h.phase().setRevisions(List.of(tip)).setPhase(Phase.PUBLIC).setTimeout(Duration.ofNanos(1)).call(),
                    HgErrorKind.TIMEOUT);
            Rec bm = new Rec();
            bm.cancel.set(true);
            assertCancelled(() -> h.bookmark().setName("x").setTarget(tip).setProgressMonitor(bm).call(), HgErrorKind.CANCELLED);
            bm.assertPaired();
            assertCancelled(() -> h.bookmark().setName("x").setTarget(tip).setTimeout(Duration.ofNanos(1)).call(), HgErrorKind.TIMEOUT);
            assertThat(log(src)).isEqualTo(before);
            assertThat(h.bookmarks().call()).extracting(b -> b.name()).doesNotContain("x");
            Rec ok = new Rec();
            h.bookmark().setName("x").setTarget(tip).setProgressMonitor(ok).call();
            ok.assertPaired();
            Rec okPhase = new Rec();
            h.phase().setRevisions(List.of(tip)).setPhase(Phase.PUBLIC).setProgressMonitor(okPhase).call();
            okPhase.assertPaired();
        }
    }

    // ---- verify: matching endTask
    @Test
    void verifyClosesEveryTask() throws Exception {
        Path src = copy("src", "src");
        try (Hg h = Hg.open(src)) {
            Rec progress = new Rec();
            assertThat(h.verify().setProgressMonitor(progress).call().ok()).isTrue();
            progress.assertPaired();
            Rec cancelled = new Rec();
            cancelled.cancel.set(true);
            assertCancelled(() -> h.verify().setProgressMonitor(cancelled).call(), HgErrorKind.CANCELLED);
            assertCancelled(() -> h.verify().setTimeout(Duration.ofNanos(1)).call(), HgErrorKind.TIMEOUT);
        }
    }

    // ---- cloneBundles
    @Test
    void cloneBundlesHonourCancelDeadlineAndProgress() throws Exception {
        Path repo = work.resolve("r");
        S08VectorTest.hg(work, List.of("init", repo.toString()));
        for (int i = 1; i <= 3; i++) {
            Files.writeString(repo.resolve("f"), i + "\n", java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
            S08VectorTest.hg(work, List.of("-R", repo.toString(), "commit", "-Aqm", "c" + i, "-u", "t", "-d", "0 0"));
        }
        Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nclonebundles=\n[clone-bundles]\n"
                + "auto-generate.formats=gzip-v2\ntrigger.revs=1\nurl-template=https://cdn.example/{basename}\n");
        var env = HgEnvironment.builder().cloneBundlePublisher(CloneBundlePublisher.of(b -> { }, b -> { })).build();
        try (Hg h = Hg.open(repo, OpenOptions.defaults().environment(env))) {
            Rec cancelled = new Rec();
            cancelled.cancel.set(true);
            assertCancelled(() -> h.cloneBundles().setProgressMonitor(cancelled).call(), HgErrorKind.CANCELLED);
            cancelled.assertPaired();
            assertCancelled(() -> h.cloneBundles().setTimeout(Duration.ofNanos(1)).call(), HgErrorKind.TIMEOUT);
            assertThat(Files.exists(repo.resolve(".hg/clonebundles.manifest"))).isFalse();
            Rec progress = new Rec();
            assertThat(h.cloneBundles().setProgressMonitor(progress).call().created()).hasSize(1);
            progress.assertPaired();
        }
    }

    /**
     * Cancellation is not honored while the publish callback is running, because a callback that was already invoked cannot be undone. If cancellation is observed after the callback
     * returns, the command ends with {@code CANCELLED} and does not write the listing (manifest). A bundle that was already published but never made it into the listing is withdrawn by the library
     * through {@code withdraw}, so nothing stays published externally, and its file is deleted. If the withdrawal fails, the file is kept and recorded in pending so that the next check calls it again.
     */
    @Test
    void aCancelRequestedDuringThePublishCallbackIsHeardOnlyAfterTheCallbackReturns() throws Exception {
        Path repo = work.resolve("rcb");
        S08VectorTest.hg(work, List.of("init", repo.toString()));
        for (int i = 1; i <= 3; i++) {
            Files.writeString(repo.resolve("f"), i + "\n", java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
            S08VectorTest.hg(work, List.of("-R", repo.toString(), "commit", "-Aqm", "c" + i, "-u", "t", "-d", "0 0"));
        }
        Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nclonebundles=\n[clone-bundles]\n"
                + "auto-generate.formats=gzip-v2\ntrigger.revs=1\nurl-template=https://cdn.example/{basename}\n");
        Rec mon = new Rec();
        java.util.concurrent.atomic.AtomicInteger published = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger withdrawn = new java.util.concurrent.atomic.AtomicInteger();
        var env = HgEnvironment.builder().cloneBundlePublisher(CloneBundlePublisher.of(b -> {
            published.incrementAndGet();
            mon.cancel.set(true); // the application requests cancellation while the callback is running
        }, b -> withdrawn.incrementAndGet())).build();
        try (Hg h = Hg.open(repo, OpenOptions.defaults().environment(env))) {
            assertCancelled(() -> h.cloneBundles().setProgressMonitor(mon).call(), HgErrorKind.CANCELLED);
            mon.assertPaired();
        }
        assertThat(published.get()).as("부른 콜백은 끝까지 간다").isEqualTo(1);
        assertThat(withdrawn.get()).as("게시했지만 목록에 못 오른 bundle 은 거둔다").isEqualTo(1);
        assertThat(Files.exists(repo.resolve(".hg/clonebundles.manifest"))).isFalse();
        try (var s = Files.list(repo.resolve(".hg/bundle-cache"))) {
            assertThat(s.toList()).as("거둔 파일은 지움").isEmpty();
        }
        assertThat(Files.exists(repo.resolve(".hg/clonebundles.pending"))).isFalse();
    }

    /**
     * While the withdrawal ({@code withdraw}) after a cancellation is running, {@code call()} does not return (it is delayed by the callback duration) and the withdrawal runs to completion.
     * An overlapping check during that time fails with {@code ALREADY_RUNNING}, so it does not call {@code withdraw} again for the same bundle.
     */
    @Test
    @org.junit.jupiter.api.Timeout(90)
    void aSlowWithdrawalAfterACancelDelaysTheReturnAndIsNotCalledTwice() throws Exception {
        Path repo = work.resolve("rwd");
        S08VectorTest.hg(work, List.of("init", repo.toString()));
        Files.writeString(repo.resolve("f"), "1\n");
        S08VectorTest.hg(work, List.of("-R", repo.toString(), "commit", "-Aqm", "c1", "-u", "t", "-d", "0 0"));
        Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nclonebundles=\n[clone-bundles]\n"
                + "auto-generate.formats=gzip-v2\ntrigger.revs=1\nurl-template=https://cdn.example/{basename}\n");
        Rec mon = new Rec();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var withdrawn = new java.util.concurrent.CopyOnWriteArrayList<Path>();
        var env = HgEnvironment.builder().cloneBundlePublisher(CloneBundlePublisher.of(b -> mon.cancel.set(true), b -> {
            withdrawn.add(b.path());
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        })).build();
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (Hg h = Hg.open(repo, OpenOptions.defaults().environment(env))) {
            var first = pool.submit(() -> h.cloneBundles().setProgressMonitor(mon).call());
            assertThat(entered.await(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> first.get(500, java.util.concurrent.TimeUnit.MILLISECONDS))
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);
            var second = h.cloneBundles().call();
            assertThat(second.created()).isEmpty();
            assertThat(second.skipped()).extracting(io.github.search5.hg4j.model.CloneBundleSkip::reason)
                    .containsExactly(io.github.search5.hg4j.model.CloneBundleSkip.Reason.ALREADY_RUNNING);
            assertThat(withdrawn).hasSize(1);
            assertThat(Files.exists(withdrawn.get(0))).as("거두기가 끝나기 전에는 파일이 있다").isTrue();
            release.countDown();
            assertThatThrownBy(() -> first.get(30, java.util.concurrent.TimeUnit.SECONDS)).cause()
                    .isInstanceOfSatisfying(HgCancelledException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CANCELLED));
            assertThat(Files.exists(withdrawn.get(0))).isFalse();
            assertThat(Files.exists(repo.resolve(".hg/clonebundles.manifest"))).isFalse();
            assertThat(withdrawn).hasSize(1);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    /** Item 317: if the withdrawal fails, the file is kept and recorded in pending so the next check calls withdraw again; whatever remains published externally is never forgotten. */
    @Test
    void aFailedWithdrawAfterACancelIsRetriedByTheNextCheck() throws Exception {
        Path repo = work.resolve("rcb2");
        S08VectorTest.hg(work, List.of("init", repo.toString()));
        for (int i = 1; i <= 3; i++) {
            Files.writeString(repo.resolve("f"), i + "\n", java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
            S08VectorTest.hg(work, List.of("-R", repo.toString(), "commit", "-Aqm", "c" + i, "-u", "t", "-d", "0 0"));
        }
        Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nclonebundles=\n[clone-bundles]\n"
                + "auto-generate.formats=gzip-v2\ntrigger.revs=1\nurl-template=https://cdn.example/{basename}\n");
        Rec mon = new Rec();
        java.util.List<String> withdrawn = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.concurrent.atomic.AtomicBoolean failWithdraw = new java.util.concurrent.atomic.AtomicBoolean(true);
        var env = HgEnvironment.builder().cloneBundlePublisher(CloneBundlePublisher.of(b -> mon.cancel.set(true), b -> {
            withdrawn.add(b.fileName());
            if (failWithdraw.get()) {
                throw new java.io.IOException("storage down");
            }
        })).build();
        try (Hg h = Hg.open(repo, OpenOptions.defaults().environment(env))) {
            assertCancelled(() -> h.cloneBundles().setProgressMonitor(mon).call(), HgErrorKind.CANCELLED);
            assertThat(withdrawn).hasSize(1);
            String name = withdrawn.get(0);
            assertThat(Files.exists(repo.resolve(".hg/bundle-cache").resolve(name))).as("실패하면 파일을 남김").isTrue();
            assertThat(Files.readString(repo.resolve(".hg/clonebundles.pending"))).contains(name);
            failWithdraw.set(false);
            h.cloneBundles().call(); // the next check treats the file as stale, calls withdraw again, and deletes it
            assertThat(withdrawn).contains(name).hasSizeGreaterThanOrEqualTo(2);
            assertThat(Files.exists(repo.resolve(".hg/bundle-cache").resolve(name))).isFalse();
        }
    }
}
