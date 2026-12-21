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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.model.CloneBundleRefreshResult;
import io.github.search5.hg4j.model.CloneBundleSkip;
import io.github.search5.hg4j.spi.CloneBundlePublisher;
import io.github.search5.hg4j.spi.PublishedBundle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S05 10a clone bundle 자동 생성의 재감사(2차) ② 공백 메우기: G-7, G-10, G-11, G-12, G-13, G-16, D-19. */
class S05CloneBundleGapTest {
    private Path work;
    private Path repo;
    private int k;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")), "hg 가 없다");
        work = SafeFiles.newTempDir("cbgap-");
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

    private int commits(int n) throws Exception {
        int rc = 0;
        for (int i = 0; i < n; i++) {
            k++;
            Files.writeString(repo.resolve("f"), k + "\n", java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
            rc |= S08VectorTest.hg(work, List.of("-R", repo.toString(), "--config", "ui.timeout=3", "commit", "-Aqm", "c" + k, "-u", "t",
                    "-d", "0 0")).rc();
        }
        return rc;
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

    private String manifest() throws Exception {
        Path m = repo.resolve(".hg/clonebundles.manifest");
        return Files.exists(m) ? Files.readString(m) : "";
    }

    // ---- S05 G-13: serve-inline=true 이면 콜백이 있어도 inline 이다
    @Test
    void g13ServeInlineTrueServesInlineEvenWithACallback() throws Exception {
        config("auto-generate.serve-inline=true\n");
        AtomicInteger calls = new AtomicInteger();
        CloneBundleRefreshResult r = refresh(CloneBundlePublisher.of(b -> calls.incrementAndGet(), b -> calls.incrementAndGet()));
        assertThat(r.created()).hasSize(1);
        assertThat(calls.get()).as("콜백은 불리지 않는다").isZero();
        assertThat(manifest()).contains("peer-bundle-cache://").contains("BUNDLESPEC=gzip-v2").doesNotContain("cdn.example");
    }

    // ---- S05 G-10: 목록은 자동 생성이 소유한다(사람이 적은 줄은 사라지고 bundle-cache 의 다른 파일은 그대로)
    @Test
    void g10ManifestIsOwnedByAutoGenerationAndForeignFilesStay() throws Exception {
        config("");
        Files.writeString(repo.resolve(".hg/clonebundles.manifest"), "https://old.example/human.hg BUNDLESPEC=gzip-v2\n");
        Path cache = Files.createDirectories(repo.resolve(".hg/bundle-cache"));
        Files.writeString(cache.resolve("mine.txt"), "human file\n");
        CloneBundleRefreshResult r = refresh(CloneBundlePublisher.of(b -> { }, b -> { }));
        assertThat(r.created()).hasSize(1);
        assertThat(manifest()).doesNotContain("old.example").contains("cdn.example");
        assertThat(Files.readString(cache.resolve("mine.txt"))).isEqualTo("human file\n");
    }

    // ---- S05 G-11: 파일 이름의 모양, 임시 파일을 남기지 않음, 파일이 완성된 뒤 목록 갱신
    @Test
    void g11FileNameShapeAndNoTemporaryLeftovers() throws Exception {
        config("");
        List<PublishedBundle> seen = new ArrayList<>();
        refresh(CloneBundlePublisher.of(seen::add, b -> { }));
        assertThat(seen).hasSize(1);
        String name = seen.get(0).fileName();
        assertThat(name).matches("full-gzip-v2-3_revs-[0-9a-f]{12}_tip-.*\\.hg").doesNotContain("/").doesNotContain("..");
        try (var s = Files.list(repo.resolve(".hg/bundle-cache"))) {
            assertThat(s.map(p -> p.getFileName().toString()).toList()).containsExactly(name);
        }
        // 같은 형식이라도 담은 changeset 수가 다르면 다른 이름
        commits(2);
        List<PublishedBundle> second = new ArrayList<>();
        refresh(CloneBundlePublisher.of(second::add, b -> { }));
        assertThat(second).hasSize(1);
        assertThat(second.get(0).fileName()).isNotEqualTo(name).contains("5_revs");
        // 만들다 실패하면 임시 파일을 남기지 않는다: 콜백이 실패해도 남는 것은 완성된 .hg 파일뿐
        commits(2);
        refresh(CloneBundlePublisher.of(b -> {
            throw new IllegalStateException("upload failed");
        }, b -> { }));
        try (var s = Files.list(repo.resolve(".hg/bundle-cache"))) {
            assertThat(s.map(p -> p.getFileName().toString()).toList()).allMatch(n -> n.endsWith(".hg"));
        }
    }

    // ---- S05 G-12, D-19: upload-command, delete-command 는 읽지 않고 무시한다(외부 프로그램을 실행하지 않는다)
    @Test
    void g12ShellUploadAndDeleteCommandsAreIgnoredNotExecuted() throws Exception {
        Path marker = work.resolve("MARKER-RAN");
        config("upload-command=touch " + marker + "\ndelete-command=touch " + marker + "\n");
        CloneBundleRefreshResult r = refresh(CloneBundlePublisher.of(b -> { }, b -> { }));
        assertThat(r.created()).hasSize(1);
        commits(2);
        refresh(CloneBundlePublisher.of(b -> { }, b -> { }));
        assertThat(marker).doesNotExist();
        assertThat(manifest()).contains("cdn.example");
    }

    // ---- S05 G-16: 콜백 안에서 같은 저장소에 쓰기를 불러도 막히지 않고, 점검은 겹쳐 돌지 않고, 파일은 콜백이 끝나기 전에 지워지지 않는다
    @Test
    void g16CallbackDoesNotHoldTheRepositoryAndOverlappingChecksAreSkipped() throws Exception {
        config("");
        CountDownLatch inCallback = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean wroteInside = new AtomicBoolean();
        AtomicBoolean fileKept = new AtomicBoolean();
        CloneBundlePublisher slow = CloneBundlePublisher.of(b -> {
            try {
                inCallback.countDown();
                wroteInside.set(commits(1) == 0);
                assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
                fileKept.set(Files.exists(b.path()));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, b -> { });
        CompletableFuture<CloneBundleRefreshResult> first = CompletableFuture.supplyAsync(() -> {
            try {
                return refresh(slow);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertThat(inCallback.await(30, TimeUnit.SECONDS)).isTrue();
        long t0 = System.nanoTime();
        CloneBundleRefreshResult second = refresh(CloneBundlePublisher.of(b -> { }, b -> { }));
        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - t0)).as("기다리지 않고 건너뜀").isLessThan(10);
        assertThat(second.created()).isEmpty();
        assertThat(second.skipped()).extracting(CloneBundleSkip::reason).containsOnly(CloneBundleSkip.Reason.ALREADY_RUNNING);
        release.countDown();
        assertThat(first.get(60, TimeUnit.SECONDS).created()).hasSize(1);
        assertThat(wroteInside.get()).as("콜백 안의 쓰기는 막히지 않는다").isTrue();
        assertThat(fileKept.get()).isTrue();
        assertThat(S08VectorTest.hg(work, S08VectorTest.repoArgs(repo, "verify", "-q")).rc()).isZero();
    }

    // ---- S05 G-7: 만드는 동안 저장소 잠금을 쥐지 않는다(읽기만): 다른 쪽이 저장소와 작업 잠금을 쥐고 있어도 점검이 만들고 끝난다
    @Test
    void g7CreatingTheBundleNeedsNoRepositoryLock() throws Exception {
        config("");
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (var store = io.github.search5.hg4j.internal.txn.RepoLock.acquire(repo.resolve(".hg/store/lock"), 0);
                var wlock = io.github.search5.hg4j.internal.txn.RepoLock.acquire(repo.resolve(".hg/wlock"), 0)) {
            assertThat(store).isNotNull();
            assertThat(wlock).isNotNull();
            var f = pool.submit(() -> refresh(CloneBundlePublisher.of(b -> { }, b -> { })));
            CloneBundleRefreshResult r = f.get(60, TimeUnit.SECONDS);
            assertThat(r.created()).hasSize(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(manifest()).contains("cdn.example");
    }
}
