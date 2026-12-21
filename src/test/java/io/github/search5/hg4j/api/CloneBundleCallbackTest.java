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
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.model.CloneBundleRefreshResult;
import io.github.search5.hg4j.model.CloneBundleSkip;
import io.github.search5.hg4j.spi.CloneBundlePublisher;
import io.github.search5.hg4j.spi.PublishedBundle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Callback rules of S05 10a (G-12 to G-15, G-9): tests directly from the specification sentences the parts that the reference recordings cannot observe. */
class CloneBundleCallbackTest {
    private Path work;
    private Path repo;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")), "hg 가 없다");
        work = SafeFiles.newTempDir("cbcb-");
        repo = work.resolve("r");
        S08VectorTest.hg(work, List.of("init", repo.toString()));
        commits(3);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private int k;

    private void commits(int n) throws Exception {
        for (int i = 0; i < n; i++) {
            k++;
            Files.writeString(repo.resolve("f"), k + "\n", java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
            S08VectorTest.hg(work, List.of("-R", repo.toString(), "commit", "-Aqm", "c" + k, "-u", "t", "-d", "0 0"));
        }
    }

    private void config(String extra) throws Exception {
        Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nclonebundles=\n[clone-bundles]\n"
                + "auto-generate.formats=gzip-v2\ntrigger.revs=1\nurl-template=https://cdn.example/{basename}\n" + extra);
    }

    private CloneBundleRefreshResult refresh(CloneBundlePublisher p) throws Exception {
        var env = HgEnvironment.builder().cloneBundlePublisher(p).build();
        try (Hg h = Hg.open(repo, OpenOptions.defaults().environment(env))) {
            return h.cloneBundles().call();
        }
    }

    /** The values the publish callback receives, and the format name reported for a skip. */
    @Test
    void thePublishedBundleDescribesTheFileAndTheSkipNamesTheFormat() throws Exception {
        config("");
        List<PublishedBundle> seen = new ArrayList<>();
        List<String> sizes = new ArrayList<>();
        CloneBundlePublisher p = CloneBundlePublisher.of(b -> {
            seen.add(b);
            try {
                sizes.add(String.valueOf(Files.size(b.path())));
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }, b -> { });
        assertThat(refresh(p).created()).hasSize(1);
        PublishedBundle b = seen.get(0);
        assertThat(b.repositoryDisplayName()).as("표시 이름을 주지 않으면 경로가 아닌 기본 이름").isEqualTo("repository");
        assertThat(b.path().getFileName().toString()).isEqualTo(b.fileName());
        assertThat(b.format()).isEqualTo("gzip-v2");
        assertThat(String.valueOf(b.sizeBytes())).isEqualTo(sizes.get(0));
        assertThat(b.changesetCount()).isEqualTo(3);
        try (Hg h = Hg.open(repo)) {
            assertThat(b.firstVisible()).isEqualTo(h.resolve().setName("0").call());
            assertThat(b.lastVisible()).isEqualTo(h.resolve().setName("2").call());
        }
        assertThat(b.listedUrl()).as("게시 때는 없고 삭제 때만").isNull();
        config("trigger.revs=1000\n");
        assertThat(refresh(p).skipped()).extracting(CloneBundleSkip::format).containsExactly("gzip-v2");
    }

    /** If the application triggers an immediate check from a task running on a fixed-size executor, the check and the publish callback do not wait for each other (the callback runs on the checking thread). */
    @Test
    @org.junit.jupiter.api.Timeout(60)
    void refreshCalledFromInsideTheSingleThreadCallbackExecutorFinishes() throws Exception {
        config("");
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        var threads = new java.util.concurrent.CopyOnWriteArrayList<Thread>();
        var env = HgEnvironment.builder().cloneBundlePublisher(CloneBundlePublisher.of(b -> threads.add(Thread.currentThread()), b -> { }))
                .callbackExecutor(pool).build();
        try {
            var caller = pool.submit(() -> {
                try (Hg h = Hg.open(repo, OpenOptions.defaults().environment(env))) {
                    h.cloneBundles().call();
                }
                return Thread.currentThread();
            }).get(40, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(threads).isNotEmpty().containsOnly(caller);
        } finally {
            pool.shutdownNow();
        }
    }

    private String manifest() throws Exception {
        Path m = repo.resolve(".hg/clonebundles.manifest");
        return Files.exists(m) ? Files.readString(m) : "";
    }

    @Test
    void listsOnlyAfterTheCallbackSucceedsWithATemplateUrl() throws Exception {
        config("");
        List<PublishedBundle> seen = new ArrayList<>();
        CloneBundleRefreshResult r = refresh(CloneBundlePublisher.of(b -> {
            assertThat(Files.exists(b.path())).isTrue();
            assertThat(manifest()).isEmpty(); // nothing is advertised before success has been reported
            seen.add(b);
        }, b -> { }));
        assertThat(r.created()).hasSize(1);
        assertThat(seen).hasSize(1);
        assertThat(manifest()).isEqualTo("https://cdn.example/" + seen.get(0).fileName() + " BUNDLESPEC=gzip-v2 REQUIRESNI=true\n");
    }

    @Test
    void aFailingCallbackLeavesNothingListedAndLaterSucceeds() throws Exception {
        config("");
        CloneBundleRefreshResult r = refresh(CloneBundlePublisher.of(b -> {
            throw new IllegalStateException("upload failed");
        }, b -> { }));
        assertThat(r.created()).isEmpty();
        assertThat(r.skipped()).extracting(CloneBundleSkip::reason).contains(CloneBundleSkip.Reason.PUBLISH_FAILED);
        assertThat(manifest()).isEmpty();
        assertThat(S08VectorTest.hg(work, S08VectorTest.repoArgs(repo, "verify", "-q")).rc()).isZero();
        CloneBundleRefreshResult again = refresh(CloneBundlePublisher.of(b -> { }, b -> { }));
        assertThat(again.created()).hasSize(1);
        assertThat(manifest()).contains("BUNDLESPEC=gzip-v2");
    }

    @Test
    void supersededBundlesAreWithdrawnAndAFailedWithdrawalIsRetried() throws Exception {
        config("");
        refresh(CloneBundlePublisher.of(b -> { }, b -> { }));
        String first = manifest();
        commits(2);
        AtomicBoolean fail = new AtomicBoolean(true);
        List<String> withdrawn = new ArrayList<>();
        CloneBundlePublisher p = CloneBundlePublisher.of(b -> { }, b -> {
            withdrawn.add(b.fileName());
            if (fail.get()) {
                throw new IllegalStateException("delete failed");
            }
        });
        CloneBundleRefreshResult r = refresh(p);
        assertThat(r.created()).hasSize(1);
        assertThat(manifest()).isNotEqualTo(first).doesNotContain(withdrawn.get(0)); // it is removed from the listing first
        assertThat(Files.exists(repo.resolve(".hg/bundle-cache").resolve(withdrawn.get(0)))).isTrue(); // the file stays
        fail.set(false);
        CloneBundleRefreshResult again = refresh(p);
        assertThat(withdrawn).hasSize(2).containsOnly(withdrawn.get(0));
        assertThat(again.removed()).hasSize(1);
        assertThat(Files.exists(repo.resolve(".hg/bundle-cache").resolve(withdrawn.get(0)))).isFalse();
    }

    @Test
    void aTemplateWithAnUnknownPlaceholderIsRefusedBeforeAnythingChanges() throws Exception {
        Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nclonebundles=\n[clone-bundles]\n"
                + "auto-generate.formats=gzip-v2\nurl-template=https://cdn.example/{other}\n");
        assertThatThrownBy(() -> refresh(CloneBundlePublisher.of(b -> { }, b -> { }))).isInstanceOf(HgRejectedException.class);
        assertThat(Files.exists(repo.resolve(".hg/bundle-cache"))).isFalse();
        assertThat(manifest()).isEmpty();
    }

    @Test
    void onChangeChecksAfterAWriteWithoutDelayingIt() throws Exception {
        Path dst = work.resolve("dst");
        S08VectorTest.hg(work, List.of("init", dst.toString()));
        Files.writeString(dst.resolve(".hg/hgrc"), "[extensions]\nclonebundles=\n[clone-bundles]\n"
                + "auto-generate.formats=gzip-v2\nauto-generate.on-change=true\nurl-template=https://cdn.example/{basename}\n");
        Path bundle = work.resolve("b.hg");
        try (Hg h = Hg.open(repo)) {
            h.bundle().setOutput(bundle).setAll(true).call();
        }
        java.util.concurrent.CountDownLatch published = new java.util.concurrent.CountDownLatch(1);
        // The check runs separately and writes the manifest even after the publish callback, so wait for it to finish before cleanup. With a single-thread executor the check
        // would never finish if it handed the publish callback to the same executor again (regression test for that defect)
        var checks = java.util.concurrent.Executors.newSingleThreadExecutor();
        var env = HgEnvironment.builder().cloneBundlePublisher(CloneBundlePublisher.of(b -> published.countDown(), b -> { }))
                .callbackExecutor(checks).build();
        try (Hg h = Hg.open(dst, OpenOptions.defaults().environment(env))) {
            assertThat(h.unbundle().setSource(bundle).call().newNodes()).hasSize(3);
        }
        // the write call has returned, and the check runs on the environment executor and invokes the publish callback
        assertThat(published.await(20, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        checks.shutdown();
        assertThat(checks.awaitTermination(20, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    }

    /**
     * R3b1-26 (high risk): if the manifest is a symbolic link to a file outside .hg, the check does not follow the link and overwrite the outside file; it replaces the link itself
     * with a regular file, without reading the target content. If bundle-cache is a link, the check refuses and creates no file outside.
     */
    @Test
    void symbolicLinksInsideDotHgNeverLetTheCheckTouchFilesOutside() throws Exception {
        config("");
        Path outsideFile = work.resolve("outside.txt");
        Files.writeString(outsideFile, "keep me\nhttp://evil.example/x.hg BUNDLESPEC=gzip-v2\n");
        Files.createSymbolicLink(repo.resolve(".hg/clonebundles.manifest"), outsideFile);
        List<PublishedBundle> seen = new ArrayList<>();
        CloneBundleRefreshResult r = refresh(CloneBundlePublisher.of(seen::add, b -> { }));
        assertThat(r.created()).hasSize(1);
        assertThat(Files.readString(outsideFile)).isEqualTo("keep me\nhttp://evil.example/x.hg BUNDLESPEC=gzip-v2\n");
        assertThat(Files.isSymbolicLink(repo.resolve(".hg/clonebundles.manifest"))).isFalse();
        assertThat(manifest()).contains("cdn.example").doesNotContain("evil.example");
        // bundle-cache is a link to an outside directory
        Path outsideDir = Files.createDirectory(work.resolve("outdir"));
        Path cache = repo.resolve(".hg/bundle-cache");
        try (var s = Files.list(cache)) {
            for (Path p : s.toList()) {
                Files.delete(p);
            }
        }
        Files.delete(cache);
        Files.createSymbolicLink(cache, outsideDir);
        commits(2);
        assertThatThrownBy(() -> refresh(CloneBundlePublisher.of(b -> { }, b -> { }))).isInstanceOf(io.github.search5.hg4j.errors.HgException.class);
        try (var s = Files.list(outsideDir)) {
            assertThat(s.toList()).isEmpty();
        }
    }

    /** S08 R-111b: the temporary file used to replace the listing has a name that can be cleaned up if it is left behind after a crash. */
    @Test
    void theListingReplacementFileHasACollectableName() throws Exception {
        config("");
        try (java.nio.file.WatchService ws = repo.getFileSystem().newWatchService()) {
            repo.resolve(".hg").register(ws, java.nio.file.StandardWatchEventKinds.ENTRY_CREATE);
            refresh(CloneBundlePublisher.of(b -> { }, b -> { }));
            List<String> temps = new ArrayList<>();
            java.nio.file.WatchKey key;
            while ((key = ws.poll(2, java.util.concurrent.TimeUnit.SECONDS)) != null) {
                for (var e : key.pollEvents()) {
                    String n = String.valueOf(e.context());
                    if (n.endsWith(".tmp") && n.contains("clonebundles")) {
                        temps.add(n);
                    }
                }
                key.reset();
            }
            assertThat(temps).isNotEmpty().allMatch(n -> n.startsWith("scratch-"));
        }
    }
}
