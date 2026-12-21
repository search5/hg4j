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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.model.CommitResult;
import io.github.search5.hg4j.spi.CloneBundlePublisher;
import io.github.search5.hg4j.spi.HgEvent;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.write.BookmarkExpectation;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * Post-merge connection cleanup test: (a) the automatic clone bundle check is called from one place after every successful write command, does nothing when disabled, and a failing check
 * does not change the write; (b) when a pull adds the lfs requirement for the first time, the requirement set of the open handle is updated.
 */
class S08ConnectionTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static RepoBundle repos;
    private Path work;
    private ExecutorService pool;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")), "hg 가 없다");
        synchronized (S08ConnectionTest.class) {
            if (repos == null) {
                repos = Vectors.bundle("S08", "repos.tar.xz");
            }
        }
        work = SafeFiles.newTempDir("s08c-");
        pool = Executors.newCachedThreadPool();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (pool != null) {
            pool.shutdownNow();
        }
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private static FileChange put(String path, String text) {
        return new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null);
    }

    private Path newRepo(String hgrcTail) throws Exception {
        Path repo = work.resolve("r");
        S08VectorTest.hg(work, List.of("init", repo.toString()));
        Files.writeString(repo.resolve(".hg/hgrc"), "[clone-bundles]\nauto-generate.formats=gzip-v2\ntrigger.revs=1\n" + hgrcTail);
        return repo;
    }

    private Hg open(Path repo, CloneBundlePublisher publisher, io.github.search5.hg4j.spi.HgEventListener events) throws Exception {
        var b = HgEnvironment.builder().callbackExecutor(pool).eventListener(events);
        if (publisher != null) {
            b.cloneBundlePublisher(publisher);
        }
        return Hg.open(repo, OpenOptions.defaults().environment(b.build()));
    }

    private static CommitResult first(Hg h) throws Exception {
        return h.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("first").setDate(WHEN)
                .setBookmark("main", new BookmarkExpectation.Absent()).addChange(put("a.txt", "a\n")).call();
    }

    @Test
    void everyWriteCommandChecksOnceItSucceedsWhenOnChangeIsOn() throws Exception {
        Path repo = newRepo("auto-generate.on-change=true\nurl-template=https://cdn.example/{basename}\n");
        AtomicInteger published = new AtomicInteger();
        CountDownLatch firstPublish = new CountDownLatch(1);
        var publisher = CloneBundlePublisher.of(b -> {
            published.incrementAndGet();
            firstPublish.countDown();
        }, b -> { });
        try (Hg h = open(repo, publisher, e -> { })) {
            CommitResult c = first(h);
            assertThat(firstPublish.await(20, TimeUnit.SECONDS)).as("commit 뒤 점검").isTrue();
            // other write commands that follow also succeed (the check runs separately and does not change the result)
            h.phase().setRevisions(List.of(c.node())).setPhase(Phase.PUBLIC).call();
            h.bookmark().setName("release").setTarget(c.node()).call();
            assertThat(h.verify().call().ok()).isTrue();
        }
    }

    @Test
    void doesNothingWhenOnChangeIsOff() throws Exception {
        Path off = newRepo("url-template=https://cdn.example/{basename}\n");
        CountDownLatch never = new CountDownLatch(1);
        try (Hg h = open(off, CloneBundlePublisher.of(b -> never.countDown(), b -> { }), e -> { })) {
            first(h);
            assertThat(never.await(1, TimeUnit.SECONDS)).isFalse();
        }
        assertThat(Files.exists(off.resolve(".hg/bundle-cache"))).isFalse();
    }

    /**
     * S05 G-13: with neither a callback nor the {@code serve-inline} setting, the post-write check (G-5 b) provides only inline bundles, under the same rules as the
     * synchronous check (real hg builds nothing in this case; an intentional difference).
     */
    @Test
    void withoutACallbackTheCheckAfterAWriteServesInline() throws Exception {
        Path repo = newRepo("auto-generate.on-change=true\n");
        Path manifest = repo.resolve(".hg/clonebundles.manifest");
        try (Hg h = open(repo, null, e -> { })) {
            first(h);
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!Files.exists(manifest) && System.nanoTime() < end) {
                Thread.sleep(20);
            }
            assertThat(manifest).exists();
            assertThat(Files.readString(manifest)).contains("peer-bundle-cache://").contains("BUNDLESPEC=gzip-v2");
            assertThat(h.verify().call().ok()).isTrue();
        }
    }

    @Test
    void aFailingCheckOnlyRaisesAWarningEventAndLeavesTheWriteAlone() throws Exception {
        // an unknown placeholder: the check fails with USAGE
        Path repo = newRepo("auto-generate.on-change=true\nurl-template=https://cdn.example/{other}\n");
        List<HgEvent> events = new CopyOnWriteArrayList<>();
        CountDownLatch warned = new CountDownLatch(1);
        try (Hg h = open(repo, CloneBundlePublisher.of(b -> { }, b -> { }), e -> {
            events.add(e);
            if (e.kind() == HgEvent.Kind.WARNING) {
                warned.countDown();
            }
        })) {
            CommitResult c = first(h);
            assertThat(c.node()).isNotNull();
            assertThat(h.tip().call()).isEqualTo(c.node());
            assertThat(warned.await(20, TimeUnit.SECONDS)).isTrue();
            assertThat(events).anyMatch(e -> e.kind() == HgEvent.Kind.WARNING && e.message().contains("clone bundle check rejected")
                    && "rejected".equals(e.attributes().get("reason")) && "clonebundles".equals(e.attributes().get("source")));
            assertThat(h.verify().call().ok()).isTrue();
        }
    }

    @Test
    void aFailingPublishCallbackIsReportedWithTheFormatAndAReason() throws Exception {
        Path repo = newRepo("auto-generate.on-change=true\nurl-template=https://cdn.example/{basename}\n");
        List<HgEvent> events = new CopyOnWriteArrayList<>();
        CountDownLatch warned = new CountDownLatch(1);
        var publisher = CloneBundlePublisher.of(b -> {
            throw new IllegalStateException("upload down");
        }, b -> { });
        try (Hg h = open(repo, publisher, e -> {
            events.add(e);
            if ("publish-failed".equals(e.attributes().get("reason"))) {
                warned.countDown();
            }
        })) {
            first(h);
            assertThat(warned.await(20, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(events).filteredOn(e -> "clonebundles".equals(e.attributes().get("source"))).hasSize(1).allSatisfy(e -> {
            assertThat(e.kind()).isEqualTo(HgEvent.Kind.WARNING);
            assertThat(e.attributes()).containsEntry("format", "gzip-v2").containsEntry("reason", "publish-failed");
            assertThat(e.message()).doesNotContain("upload down");
        });
    }

    @Test
    void anOpenHandleSeesTheLfsRequirementAFirstPullAdds() throws Exception {
        Path src = work.resolve("src");
        Path dst = work.resolve("dst");
        S08VectorTest.copyTree(repos.master().resolve("lfs"), src);
        S08VectorTest.copyTree(repos.master().resolve("lfsdst"), dst);
        var env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build();
        try (Hg h = Hg.open(dst, OpenOptions.defaults().environment(env))) {
            boolean had = h.info().requirements().contains("lfs");
            assumeTrue(!had, "대상이 이미 lfs 요구를 가졌다");
            assertThat(h.info().lfsObjectsDir()).isNull();
            h.pull().setSource(src.toString()).call();
            assertThat(((HgImpl) h).repo().requirements()).contains("lfs");
            assertThat(h.info().requirements()).contains("lfs");
            assertThat(h.info().lfsObjectsDir()).isNotNull();
        }
    }
}
