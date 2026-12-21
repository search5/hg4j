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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.Transaction;
import io.github.search5.hg4j.model.RollbackResult;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S02 A-75, A-76, A-92(U-S02-9): 원본 하나와 share 둘. share 를 통한 쓰기는 원본의 store(잠금, journal, undo)를 쓰고 wlock, undo.desc 는
 * 쓴 저장소의 {@code .hg} 에 둔다. 원본과 모든 share 의 쓰기는 한 저장소 잠금으로 배타하고, 한쪽에서 쓴 것을 다른 쪽에서 되돌릴 수 있다.
 * 라이브러리가 share 로 쓴 undo 는 원본에서 되돌려도 원본의 bookmarks 파일을 지우지 않고(실제 hg 가 쓴 undo 를 되돌릴 때도 지우지 않는다. 지우는 쪽은 hg 자신이다), 같은 장면을
 * 실제 hg 7.2 로 돌린 결과와 견준다.
 */
class ShareUndoTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private Path root;
    private Path src;
    private Path s1;
    private Path s2;
    private NodeId base;

    private static OpenOptions options() {
        HgEnvironment env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .limits(HgLimits.builder().lockTimeout(Duration.ZERO).build()).build();
        return OpenOptions.defaults().environment(env);
    }

    private static NodeId put(Hg hg, ParentSpec parent, String name) throws Exception {
        return hg.commit().setParent(parent).setUser(USER).setMessage(name).setDate(WHEN)
                .addChange(new FileChange.Put(name + ".txt", FileContent.of((name + "\n").getBytes(StandardCharsets.UTF_8)), null))
                .call().node();
    }

    /** 원본 {@code from} 를 가리키는 share 저장소(공유 목록 없음: bookmarks 는 각자). */
    private static void makeShare(Path from, Path share) throws Exception {
        Files.createDirectories(share.resolve(".hg"));
        String req = Files.readString(from.resolve(".hg/requires"), StandardCharsets.ISO_8859_1);
        Files.writeString(share.resolve(".hg/requires"), req + "shared\n", StandardCharsets.ISO_8859_1);
        Files.writeString(share.resolve(".hg/sharedpath"), from.resolve(".hg").toString(), StandardCharsets.ISO_8859_1);
    }

    @BeforeEach
    void setUp() throws Exception {
        root = SafeFiles.newTempDir("shareundo");
        src = root.resolve("src");
        s1 = root.resolve("s1");
        s2 = root.resolve("s2");
        try (Hg hg = Hg.init().setDirectory(src).setOptions(options()).call()) {
            base = put(hg, new ParentSpec.Root(), "a");
            hg.bookmark().setName("orig").setTarget(base).call();
        }
        makeShare(src, s1);
        makeShare(src, s2);
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(root);
    }

    private HgErrorKind commitKind(Path repo, String name) throws Exception {
        try (Hg hg = Hg.open(repo, options())) {
            put(hg, new ParentSpec.Node(hg.tip().call()), name);
            return null;
        } catch (HgException e) {
            return e.kind();
        }
    }

    @Test
    void oneStoreLockExcludesTheSourceAndEveryShareButEachShareHasItsOwnWlock() throws Exception {
        ExecutorService ex = Executors.newSingleThreadExecutor();
        try {
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Future<?> holder = ex.submit(() -> {
                try (Transaction tx = Transaction.open(RepoLayout.open(s1), "pull", List.of(), 0)) {
                    held.countDown();
                    release.await();
                    tx.abort();
                }
                return null;
            });
            assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(Files.isSymbolicLink(src.resolve(".hg/store/lock"))).as("share 를 통한 쓰기는 원본의 저장소 잠금").isTrue();
            assertThat(Files.isSymbolicLink(s1.resolve(".hg/wlock"))).isTrue();
            assertThat(s1.resolve(".hg/store")).doesNotExist();
            assertThat(commitKind(s2, "x")).as("다른 share").isEqualTo(HgErrorKind.LOCKED);
            assertThat(commitKind(src, "x")).as("원본").isEqualTo(HgErrorKind.LOCKED);
            assertThat(s2.resolve(".hg/wlock")).as("거절된 쪽은 자기 wlock 을 남기지 않는다").doesNotExist();
            assertThat(src.resolve(".hg/wlock")).doesNotExist();
            release.countDown();
            holder.get(10, TimeUnit.SECONDS);
        } finally {
            ex.shutdownNow();
        }
        assertThat(commitKind(s2, "x")).isNull();
        assertThat(commitKind(src, "y")).isNull();
        assertThat(commitKind(s1, "z")).isNull();
        assertThat(src.resolve(".hg/store/lock")).doesNotExist();
    }

    @Test
    void anUndoWrittenThroughOneShareIsRolledBackFromAnotherAndTheNameIsUnknownThere() throws Exception {
        NodeId c;
        try (Hg hg = Hg.open(s1, options())) {
            c = put(hg, new ParentSpec.Node(base), "b");
        }
        assertThat(src.resolve(".hg/store/undo")).as("undo 는 원본의 store").exists();
        assertThat(s1.resolve(".hg/undo.desc")).as("undo.desc 는 쓴 쪽").exists();
        assertThat(s2.resolve(".hg/undo.desc")).doesNotExist();
        try (Hg hg = Hg.open(s2, options())) {
            RollbackResult dry = hg.rollback().setDryRun(true).call();
            assertThat(dry.applied()).isFalse();
            RollbackResult r = hg.rollback().call();
            assertThat(r.applied()).isTrue();
            assertThat(r.transactionName()).as("undo.desc 가 없는 쪽: 이름 모름").isEmpty();
            assertThat(r.tipAfter()).as("알리는 tip 은 되돌린 뒤 실제 changelog").isEqualTo(base);
            assertThat(hg.tip().call()).isEqualTo(base);
            assertThatThrownBy(() -> hg.rollback().call()).as("undo 는 하나뿐")
                    .isInstanceOf(io.github.search5.hg4j.errors.HgRejectedException.class);
        }
        assertThat(src.resolve(".hg/store/undo")).doesNotExist();
        assertThat(c).isNotEqualTo(base);
        assertThat(s2.resolve(".hg/undo.backup.branch.bck")).doesNotExist();
    }

    @Test
    void aBookmarkUndoWrittenByTheLibraryThroughAShareNeverWipesTheSourceBookmarksFile() throws Exception {
        byte[] srcBookmarks = Files.readAllBytes(src.resolve(".hg/bookmarks"));
        try (Hg hg = Hg.open(s1, options())) {
            hg.bookmark().setName("s1bm").setTarget(base).call();
        }
        assertThat(Files.readAllBytes(src.resolve(".hg/bookmarks"))).as("share 의 bookmark 는 자기 파일").isEqualTo(srcBookmarks);
        assertThat(s1.resolve(".hg/bookmarks")).exists();
        try (Hg hg = Hg.open(src, options())) {
            RollbackResult r = hg.rollback().call();
            assertThat(r.applied()).isTrue();
            assertThat(r.bookmarksNotRolledBack()).as("지우지 않고 건너뛰었음을 알린다").isTrue();
        }
        assertThat(Files.readAllBytes(src.resolve(".hg/bookmarks"))).as("원본의 bookmarks 는 남는다").isEqualTo(srcBookmarks);
        assertThat(s1.resolve(".hg/bookmarks")).as("쓴 share 의 파일은 그대로").exists();
    }

    @Test
    void theSameBookmarkUndoRollsBackOnTheWritingShare() throws Exception {
        byte[] srcBookmarks = Files.readAllBytes(src.resolve(".hg/bookmarks"));
        try (Hg hg = Hg.open(s1, options())) {
            hg.bookmark().setName("s1bm").setTarget(base).call();
        }
        try (Hg hg = Hg.open(s1, options())) {
            assertThat(hg.rollback().call().applied()).isTrue();
        }
        Path own = s1.resolve(".hg/bookmarks");
        assertThat(!Files.exists(own) || Files.size(own) == 0).as("없던 파일은 빈 사본으로 돌아온다(빈 파일은 없는 것과 같다)").isTrue();
        assertThat(Files.readAllBytes(src.resolve(".hg/bookmarks"))).isEqualTo(srcBookmarks);
    }

    @Test
    void anUndoWrittenByRealHgThroughAShareKeepsTheSourceBookmarksFile() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        assertThat(TestHg.run(root, "--config", "extensions.share=", "share", "-q", "src", "hs").rc()).isZero();
        Path hs = root.resolve("hs");
        // 원본의 bookmarks 는 share 의 트랜잭션보다 전부터 있던 것이다
        Files.setLastModifiedTime(src.resolve(".hg/bookmarks"),
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 60_000));
        byte[] before = Files.readAllBytes(src.resolve(".hg/bookmarks"));
        assertThat(TestHg.run(hs, "--config", "extensions.share=", "bookmark", "-q", "hsbm").rc()).isZero();
        assertThat(src.resolve(".hg/bookmarks")).exists();
        try (Hg hg = Hg.open(src, options())) {
            RollbackResult r = hg.rollback().call();
            assertThat(r.applied()).isTrue();
            assertThat(r.transactionName()).isEqualTo("bookmark");
            assertThat(r.bookmarksNotRolledBack()).isTrue();
        }
        assertThat(Files.readAllBytes(src.resolve(".hg/bookmarks"))).as("S02 A-92(2026-12-08): hg 는 지우지만 따르지 않는다").isEqualTo(before);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"bookmark", "commit", "pull"})
    void anUndoWrittenByRealHgThroughAShareThatSharesBookmarksKeepsTheSourceNames(String operation) throws Exception {
        assumeThat(TestHg.available()).isTrue();
        String ext = "extensions.share=";
        // 원본의 bookmarks 는 share 의 트랜잭션보다 오래전 것이다
        Files.setLastModifiedTime(src.resolve(".hg/bookmarks"),
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 3_600_000));
        assertThat(TestHg.run(root, "--config", ext, "share", "-q", "-B", "-U", "src", "sb").rc()).isZero();
        Path sb = root.resolve("sb");
        switch (operation) {
            case "bookmark" -> assertThat(TestHg.run(sb, "--config", ext, "bookmark", "-r", "0", "viashare").rc()).isZero();
            case "commit" -> {
                assertThat(TestHg.run(sb, "--config", ext, "update", "-q", "orig").rc()).isZero();
                Files.writeString(sb.resolve("c.txt"), "c\n");
                assertThat(TestHg.run(sb, "--config", ext, "commit", "-q", "-A", "-m", "c", "-u", "t").rc()).isZero();
            }
            default -> {
                assertThat(TestHg.run(root, "clone", "-q", "src", "up").rc()).isZero();
                Path up = root.resolve("up");
                assertThat(TestHg.run(up, "update", "-q", "0").rc()).isZero();
                Files.writeString(up.resolve("p.txt"), "p\n");
                assertThat(TestHg.run(up, "commit", "-q", "-A", "-m", "p", "-u", "t").rc()).isZero();
                assertThat(TestHg.run(up, "bookmark", "-q", "pb").rc()).isZero();
                assertThat(TestHg.run(sb, "--config", ext, "pull", "-q", "-B", "pb", up.toString()).rc()).isZero();
            }
        }
        try (Hg hg = Hg.open(src, options())) {
            RollbackResult r = hg.rollback().call();
            assertThat(r.applied()).isTrue();
            assertThat(r.bookmarksNotRolledBack()).isTrue();
        }
        assertThat(src.resolve(".hg/bookmarks")).exists();
        assertThat(Files.readString(src.resolve(".hg/bookmarks"))).contains(" orig\n");
    }

    /**
     * S02 A-92(BMKEEP): 원본 {@code .hg} 에 자기 트랜잭션의 낡은 작업 사본 사본이 있고 원본 bookmarks 를 share 가 다시 쓴 경우는 남기는 조건에
     * 걸리지 않는다. 지우더라도 그 전에 내용을 보존한다.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"commit", "pull"})
    void aStaleCopyInTheSourceCannotMakeTheRollbackLoseTheSourceNames(String operation) throws Exception {
        assumeThat(TestHg.available()).isTrue();
        String ext = "extensions.share=";
        // 원본이 스스로 커밋해 undo.backup.branch.bck, undo.backup.dirstate.bck 를 남긴다
        assertThat(TestHg.run(src, "update", "-q", "tip").rc()).isZero();
        Files.writeString(src.resolve("own.txt"), "own\n");
        assertThat(TestHg.run(src, "commit", "-q", "-A", "-m", "own", "-u", "t").rc()).isZero();
        assertThat(src.resolve(".hg/undo.backup.branch.bck")).exists();
        assertThat(TestHg.run(root, "--config", ext, "share", "-q", "-B", "src", "sb").rc()).isZero();
        Path sb = root.resolve("sb");
        if (operation.equals("commit")) {
            assertThat(TestHg.run(sb, "--config", ext, "update", "-q", "orig").rc()).isZero();
            Files.writeString(sb.resolve("c.txt"), "c\n");
            assertThat(TestHg.run(sb, "--config", ext, "commit", "-q", "-A", "-m", "c", "-u", "t").rc()).isZero();
        } else {
            assertThat(TestHg.run(root, "clone", "-q", "src", "up").rc()).isZero();
            Path up = root.resolve("up");
            assertThat(TestHg.run(up, "update", "-q", "0").rc()).isZero();
            Files.writeString(up.resolve("p.txt"), "p\n");
            assertThat(TestHg.run(up, "commit", "-q", "-A", "-m", "p", "-u", "t").rc()).isZero();
            assertThat(TestHg.run(up, "bookmark", "-q", "pb").rc()).isZero();
            assertThat(TestHg.run(sb, "--config", ext, "pull", "-q", "-B", "pb", up.toString()).rc()).isZero();
        }
        byte[] before = Files.readAllBytes(src.resolve(".hg/bookmarks"));
        try (Hg hg = Hg.open(src, options())) {
            assertThat(hg.rollback().call().applied()).isTrue();
        }
        Path now = src.resolve(".hg/bookmarks");
        Path saved = src.resolve(".hg/bookmarks.rollback.bak");
        assertThat(Files.exists(now) ? now : saved).as("원본의 이름은 제자리나 보존 사본에 남는다").hasBinaryContent(before);
    }

    @Test
    void realHgBookmarkUndoThroughAShareIsPreservedWhenTheTimeCannotTell() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        String ext = "extensions.share=";
        assertThat(TestHg.run(src, "update", "-q", "tip").rc()).isZero();
        Files.writeString(src.resolve("own.txt"), "own\n");
        assertThat(TestHg.run(src, "commit", "-q", "-A", "-m", "own", "-u", "t").rc()).isZero();
        assertThat(TestHg.run(root, "--config", ext, "share", "-q", "-B", "src", "sb").rc()).isZero();
        assertThat(TestHg.run(root.resolve("sb"), "--config", ext, "bookmark", "-q", "-r", "0", "viashare").rc()).isZero();
        byte[] before = Files.readAllBytes(src.resolve(".hg/bookmarks"));
        // 이전 보존 사본은 덮지 않는다
        Files.writeString(src.resolve(".hg/bookmarks.rollback.bak"), "earlier\n");
        try (Hg hg = Hg.open(src, options())) {
            RollbackResult r = hg.rollback().call();
            assertThat(r.applied()).isTrue();
            assertThat(r.bookmarksPreservedAs()).isEqualTo("bookmarks.rollback.1.bak");
        }
        assertThat(src.resolve(".hg/bookmarks")).doesNotExist();
        assertThat(src.resolve(".hg/bookmarks.rollback.bak")).hasContent("earlier");
        assertThat(src.resolve(".hg/bookmarks.rollback.1.bak")).hasBinaryContent(before);
    }

    /** 10802: 보존 사본은 원본에만 두는 운영 파일이다. 원본의 secret 이름이 들 수 있어 fork 에 옮기지 않는다. */
    @Test
    void forkDoesNotCarryThePreservedBookmarkCopy() throws Exception {
        Files.writeString(src.resolve(".hg/bookmarks.rollback.bak"), "earlier\n");
        Path dst = root.resolve("forked");
        try (Hg hg = Hg.open(src, options())) {
            hg.fork().setDestination(dst).call();
        }
        assertThat(dst.resolve(".hg/bookmarks")).exists();
        assertThat(dst.resolve(".hg/bookmarks.rollback.bak")).doesNotExist();
    }

    /** 10804: 트랜잭션이 첫 bookmarks 를 만들고 마무리가 2초보다 오래 걸려도(느린 pretxnclose) rollback 은 그 파일을 남기지 않는다. */
    @Test
    void aSlowTransactionThatCreatedTheBookmarksFileStillRemovesIt() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path own = root.resolve("own");
        assertThat(TestHg.run(root, "init", "-q", "own").rc()).isZero();
        Files.writeString(own.resolve("f.txt"), "f\n");
        assertThat(TestHg.run(own, "commit", "-q", "-A", "-m", "f", "-u", "t").rc()).isZero();
        assertThat(TestHg.run(own, "--config", "hooks.pretxnclose=sleep 3", "bookmark", "-q", "-r", "0", "first").rc()).isZero();
        try (Hg hg = Hg.open(own, options())) {
            RollbackResult r = hg.rollback().call();
            assertThat(r.applied()).isTrue();
            assertThat(r.bookmarksNotRolledBack()).isFalse();
        }
        assertThat(own.resolve(".hg/bookmarks")).doesNotExist();
    }

    /** 끊긴 트랜잭션(share 의 것)을 원본에서 recover 해도 같다. */
    @Test
    void recoverPreservesTheBookmarksItDeletes() throws Exception {
        byte[] before = Files.readAllBytes(src.resolve(".hg/bookmarks"));
        Files.write(src.resolve(".hg/store/journal"), new byte[0]);
        Files.writeString(src.resolve(".hg/store/journal.backupfiles"), "2\nplain\0bookmarks\0\0" + "0\n",
                StandardCharsets.ISO_8859_1);
        try (Hg hg = Hg.open(src, options())) {
            assertThat(hg.recover().call().bookmarksPreservedAs()).isEqualTo("bookmarks.rollback.bak");
        }
        assertThat(src.resolve(".hg/bookmarks")).doesNotExist();
        assertThat(src.resolve(".hg/bookmarks.rollback.bak")).hasBinaryContent(before);
    }

    @Test
    void realHgRollsBackAnUndoTheLibraryWroteThroughAShare() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        byte[] srcBookmarks = Files.readAllBytes(src.resolve(".hg/bookmarks"));
        try (Hg hg = Hg.open(s1, options())) {
            hg.bookmark().setName("s1bm").setTarget(base).call();
            put(hg, new ParentSpec.Node(base), "c");
        }
        var out = TestHg.run(s1, "--config", "extensions.share=", "rollback", "-f");
        assertThat(out.rc()).as(out.out()).isZero();
        assertThat(TestHg.run(s1, "--config", "extensions.share=", "verify", "-q").rc()).isZero();
        assertThat(Files.readAllBytes(src.resolve(".hg/bookmarks"))).isEqualTo(srcBookmarks);
    }
}
