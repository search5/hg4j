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
 * S02 A-75, A-76, A-92 (U-S02-9): one source repository and two shares. A write through a share uses the source's store (lock, journal, undo),
 * while the wlock and undo.desc live in the {@code .hg} of the repository that wrote. Writes from the source and all shares are mutually exclusive
 * under one store lock, and what was written through one repository can be rolled back from another. Rolling back from the source an undo that
 * the library wrote through a share does not delete the source's bookmarks file. The same holds for an undo that real hg wrote through a share:
 * real hg deletes the file there, but this library deliberately does not follow it. The scenes are compared with the results of real hg 7.2.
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

    /** Creates a share repository that points at the source {@code from} (no shared bookmarks: each repository keeps its own). */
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
        // the source's bookmarks file predates the share's transaction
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
        // the source's bookmarks file is much older than the share's transaction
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
     * S02 A-92 (BMKEEP): a stale working-copy backup left in the source's {@code .hg} by the source's own transaction, combined with the share
     * having rewritten the source's bookmarks, does not satisfy the condition for keeping the file. Even when the file is removed, its content is
     * preserved first.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"commit", "pull"})
    void aStaleCopyInTheSourceCannotMakeTheRollbackLoseTheSourceNames(String operation) throws Exception {
        assumeThat(TestHg.available()).isTrue();
        String ext = "extensions.share=";
        // the source commits on its own, leaving undo.backup.branch.bck and undo.backup.dirstate.bck behind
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
        // an earlier preserved copy is not overwritten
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

    /** The preserved bookmarks copy is an operational file that belongs to the source only; it may contain the source's secret names, so a fork does not carry it. */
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

    /** Even if a transaction that created the first bookmarks file takes longer than two seconds to finish (slow pretxnclose), rollback leaves no such file behind. */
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

    /** Recovering from the source an interrupted transaction (one written through a share) behaves the same way: the deleted bookmarks are preserved. */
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
