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
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S02 sections 3 to 7: opening a transaction, abort, close, undo, rejecting a leftover transaction, and the marker of a half-rolled-back repository. */
class TransactionTest {
    private Path root;
    private Path hg;
    private Path store;

    @BeforeEach
    void setUp() throws IOException {
        root = SafeFiles.newTempDir("tx");
        hg = root.resolve(".hg");
        store = hg.resolve("store");
        Files.createDirectories(store.resolve("data"));
        Files.writeString(hg.resolve("requires"), "dotencode\nfncache\ngeneraldelta\nrevlogv1\nstore\n");
        Files.writeString(store.resolve("requires"), "");
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(root);
    }

    private RepoLayout layout() throws IOException {
        return RepoLayout.open(root);
    }

    private Transaction open(String name) throws IOException {
        return Transaction.open(layout(), name, List.of(), 0);
    }

    private static boolean exists(Path p) {
        return Files.exists(p, LinkOption.NOFOLLOW_LINKS);
    }

    private String str(Path p) throws IOException {
        return Files.readString(p, StandardCharsets.ISO_8859_1);
    }

    @Test
    void openCreatesJournalFilesAndHoldsBothLocks() throws Exception {
        try (Transaction tx = open("commit")) {
            assertThat(exists(store.resolve("journal"))).as("journal 의 존재가 끝나지 않은 트랜잭션의 표시(A-21)").isTrue();
            assertThat(str(store.resolve("journal.backupfiles"))).isEqualTo("2\n");
            assertThat(str(hg.resolve("journal.desc"))).isEqualTo("0\ncommit\n");
            assertThat(exists(hg.resolve("wlock"))).isTrue();
            assertThat(exists(store.resolve("lock"))).isTrue();
            assertThat(tx.name()).isEqualTo("commit");
            tx.abort();
        }
    }

    @Test
    void journalDescCarriesExtraLinesAndChangelogCount() throws Exception {
        Files.write(store.resolve("00changelog.i"), new byte[0]);
        try (Transaction tx = Transaction.open(layout(), "pull", List.of("file:///x"), 0)) {
            assertThat(str(hg.resolve("journal.desc"))).isEqualTo("0\npull\nfile:///x\n");
            tx.abort();
        }
    }

    @Test
    void abortRestoresBytesAndCleansEverything() throws Exception {
        Files.writeString(store.resolve("data/a.i"), "AAAA");
        Files.writeString(store.resolve("phaseroots"), "old");
        Transaction tx = open("commit");
        Path f = tx.trackAppend("data/a.i");
        Files.writeString(f, "AAAABBBB");
        Path n = tx.trackAppend("data/new.i");
        Files.createDirectories(n.getParent());
        Files.writeString(n, "N");
        tx.publishReplace(Transaction.ORDER_PHASE, "", "phaseroots", "new".getBytes(StandardCharsets.UTF_8), null);
        tx.abort();
        assertThat(str(store.resolve("data/a.i"))).isEqualTo("AAAA");
        assertThat(exists(store.resolve("data/new.i"))).isFalse();
        assertThat(str(store.resolve("phaseroots"))).isEqualTo("old");
        for (String left : new String[] {"journal", "journal.backupfiles", "lock", "data/journal.backup.a.i.bck",
                "phaseroots.tmp", "undo"}) {
            assertThat(exists(store.resolve(left))).as(left).isFalse();
        }
        assertThat(exists(hg.resolve("wlock"))).isFalse();
    }

    @Test
    void abortKeepsPreviousUndo() throws Exception {
        Files.writeString(store.resolve("undo"), "PREVIOUS");
        Files.writeString(hg.resolve("undo.desc"), "3\ncommit\n");
        Transaction tx = open("commit");
        Path f = tx.trackAppend("data/a.i");
        Files.createDirectories(f.getParent());
        Files.writeString(f, "x");
        tx.abort();
        assertThat(str(store.resolve("undo"))).isEqualTo("PREVIOUS");
        assertThat(str(hg.resolve("undo.desc"))).isEqualTo("3\ncommit\n");
    }

    @Test
    void closeWithoutCommitAborts() throws Exception {
        Files.writeString(store.resolve("data/a.i"), "AAAA");
        try (Transaction tx = open("commit")) {
            Files.writeString(tx.trackAppend("data/a.i"), "AAAAZZ");
        }
        assertThat(str(store.resolve("data/a.i"))).isEqualTo("AAAA");
        assertThat(exists(store.resolve("lock"))).isFalse();
    }

    @Test
    void commitPublishesInOrderAndMakesUndo() throws Exception {
        Files.writeString(store.resolve("data/a.i"), "AAAA");
        Files.writeString(store.resolve("phaseroots"), "old");
        Files.writeString(hg.resolve("bookmarks"), "oldbm");
        Transaction tx = open("commit");
        StringBuilder order = new StringBuilder();
        tx.addPublication(Transaction.ORDER_CHANGELOG, () -> order.append("C"), null);
        tx.publishReplace(Transaction.ORDER_BOOKMARKS, "plain", "bookmarks", "newbm".getBytes(StandardCharsets.UTF_8), null);
        tx.addPublication(Transaction.ORDER_BOOKMARKS, () -> order.append("B"), null);
        tx.addPublication(Transaction.ORDER_PHASE, () -> order.append("P"), null);
        tx.addPublication(Transaction.ORDER_FNCACHE, () -> order.append("F"), null);
        Files.writeString(tx.trackAppend("data/a.i"), "AAAAB");
        tx.commit();
        assertThat(order.toString()).isEqualTo("FPCB");
        assertThat(str(hg.resolve("bookmarks"))).isEqualTo("newbm");
        assertThat(str(store.resolve("undo"))).isEqualTo("data/a.i\u00004\n");
        assertThat(str(store.resolve("undo.backupfiles")))
                .isEqualTo("2\nplain\u0000bookmarks\u0000undo.backup.bookmarks.bck\u00000\n");
        assertThat(str(hg.resolve("undo.desc"))).isEqualTo("0\ncommit\n");
        assertThat(str(hg.resolve("undo.backup.bookmarks.bck"))).isEqualTo("oldbm");
        for (String left : new String[] {"journal", "journal.backupfiles", "lock", "bookmarks.tmp"}) {
            assertThat(exists(store.resolve(left))).as(left).isFalse();
        }
        assertThat(exists(hg.resolve("journal.backup.bookmarks.bck"))).isFalse();
        assertThat(exists(hg.resolve("wlock"))).isFalse();
        // a rollback returns to before the transaction
        Rollback.Result r = Rollback.rollback(layout(), 0, false);
        assertThat(r.applied()).isTrue();
        assertThat(r.transactionName()).isEqualTo("commit");
        assertThat(str(store.resolve("data/a.i"))).isEqualTo("AAAA");
        assertThat(str(hg.resolve("bookmarks"))).isEqualTo("oldbm");
    }

    /** A-89: a write that changes {@code requires} is not later than publishing the new changelog index (so a reader never sees an lfs revision without the requirement). */
    @Test
    void requirementsPublicationIsNotLaterThanTheChangelogIndex() throws Exception {
        Transaction tx = open("pull");
        StringBuilder order = new StringBuilder();
        tx.addPublication(Transaction.ORDER_BOOKMARKS, () -> order.append("B"), null);
        tx.addPublication(Transaction.ORDER_CHANGELOG, () -> order.append("C"), null);
        tx.addRequirementPublication(() -> order.append("R"));
        tx.addPublication(Transaction.ORDER_SPLIT, () -> order.append("S"), null);
        Files.writeString(tx.trackAppend("data/a.i"), "x");
        tx.commit();
        assertThat(order.toString().indexOf('R')).isLessThan(order.toString().indexOf('C'));
        assertThat(order.toString()).isEqualTo("RCSB");
    }

    /** A-89: the disk state at the moment of publication. While the changelog index is still old, {@code requires} is already new. */
    @Test
    void atTheMomentTheChangelogIndexIsPublishedTheRequirementsAreAlreadyOnDisk() throws Exception {
        RepoLayout layout = layout();
        Path requires = layout.hgDir().resolve("requires");
        Path index = layout.storeDir().resolve("00changelog.i");
        Transaction tx = open("pull");
        Files.writeString(index, "old"); // placed after reading the revision count at open time
        java.util.List<String> seen = new java.util.ArrayList<>();
        tx.addPublication(Transaction.ORDER_CHANGELOG, () -> seen.add(Files.readString(requires).contains("lfs\n") + " " + Files.readString(index)),
                null);
        tx.publishReplace(Transaction.ORDER_CHANGELOG, "", "00changelog.i", "new".getBytes(java.nio.charset.StandardCharsets.US_ASCII), null);
        tx.addRequirementPublication(() -> io.github.search5.hg4j.internal.store.RequirementsFile.add(layout, "lfs"));
        tx.addPublication(Transaction.ORDER_SPLIT, () -> seen.add(Files.readString(index)), null);
        assertThat(Files.readString(requires)).doesNotContain("lfs");
        tx.commit();
        assertThat(seen).containsExactly("true old", "new");
    }

    @Test
    void undoIsOneStepAndReplacedByNextTransaction() throws Exception {
        Transaction a = open("first");
        Files.writeString(a.trackAppend("data/a.i"), "1");
        a.commit();
        Transaction b = open("second");
        Files.writeString(b.trackAppend("data/b.i"), "2");
        b.commit();
        assertThat(str(hg.resolve("undo.desc"))).isEqualTo("0\nsecond\n");
        assertThat(str(store.resolve("undo"))).isEqualTo("data/b.i\u00000\n");
    }

    @Test
    void nothingChangedLeavesPreviousUndoAlone() throws Exception {
        Files.writeString(store.resolve("undo"), "PREVIOUS");
        Files.writeString(hg.resolve("undo.desc"), "3\ncommit\n");
        Transaction tx = open("pull");
        tx.commit();
        assertThat(str(store.resolve("undo"))).isEqualTo("PREVIOUS");
        assertThat(exists(store.resolve("journal"))).isFalse();
        assertThat(exists(hg.resolve("lock"))).isFalse();
    }

    @Test
    void preCloseCallbackFailureAbortsEverything() throws Exception {
        Files.writeString(store.resolve("data/a.i"), "AAAA");
        Transaction tx = open("commit");
        Files.writeString(tx.trackAppend("data/a.i"), "AAAAB");
        tx.onPreClose(t -> {
            throw new IOException("hook rejected");
        });
        assertThatThrownBy(tx::commit).hasMessage("hook rejected");
        assertThat(str(store.resolve("data/a.i"))).isEqualTo("AAAA");
        assertThat(exists(store.resolve("journal"))).isFalse();
        assertThat(exists(store.resolve("undo"))).isFalse();
    }

    @Test
    void postCloseCallbackRunsAfterLocksAreReleased() throws Exception {
        Transaction tx = open("commit");
        Files.writeString(tx.trackAppend("data/a.i"), "A");
        AtomicReference<Boolean> locked = new AtomicReference<>();
        tx.onPostClose(t -> locked.set(exists(store.resolve("lock")) || exists(hg.resolve("wlock"))));
        tx.commit();
        assertThat(locked.get()).isFalse();
    }

    @Test
    void abortCallbackRuns() throws Exception {
        Transaction tx = open("commit");
        AtomicReference<String> seen = new AtomicReference<>();
        tx.onAbort(t -> seen.set(t.name()));
        tx.abort();
        assertThat(seen.get()).isEqualTo("commit");
    }

    @Test
    void secondWriterIsRefusedWhileFirstHoldsLocks() throws Exception {
        try (Transaction tx = open("commit")) {
            AtomicReference<Throwable> err = new AtomicReference<>();
            Thread t = new Thread(() -> {
                try {
                    Transaction.open(layout(), "pull", List.of(), 0).abort();
                } catch (Throwable e) {
                    err.set(e);
                }
            });
            t.start();
            t.join();
            assertThat(err.get()).isInstanceOfSatisfying(TxnException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.LOCKED));
            assertThat(exists(store.resolve("journal"))).as("남의 거절이 내 트랜잭션을 건드리지 않는다").isTrue();
            assertThat(tx).isNotNull();
        }
    }

    @Test
    void abandonedJournalRefusesWritesButNotReads() throws Exception {
        Files.writeString(store.resolve("journal"), "");
        assertThatThrownBy(() -> open("commit")).isInstanceOfSatisfying(TxnException.class,
                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.ABANDONED));
        assertThat(exists(store.resolve("lock"))).as("거절하면 잠금을 놓는다").isFalse();
        assertThat(exists(hg.resolve("wlock"))).isFalse();
        assertThat(str(store.resolve("journal"))).isEmpty();
        // reads are not blocked
        assertThat(layout()).isNotNull();
    }

    @Test
    void staleLocksAreBrokenThenAbandonedIsChecked() throws Exception {
        String stale = StateRepos.staleOwner();
        Files.createSymbolicLink(hg.resolve("wlock"), Path.of(stale));
        Files.createSymbolicLink(store.resolve("lock"), Path.of(stale));
        Files.writeString(store.resolve("journal"), "");
        assertThatThrownBy(() -> open("commit")).isInstanceOfSatisfying(TxnException.class,
                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.ABANDONED));
        assertThat(exists(store.resolve("lock"))).isFalse();
    }

    @Test
    void halfRolledBackRepositoryIsDetectedAfterStaleLockBreak() throws Exception {
        // A-91: no journal, undo present, stale lock, some entries equal to the recorded length and some longer
        Files.writeString(store.resolve("data/a.i"), "01234567");
        Files.writeString(store.resolve("data/b.i"), "0123");
        Files.writeString(store.resolve("undo"), "data/a.i\u00004\ndata/b.i\u00004\n");
        String stale = StateRepos.staleOwner();
        Files.createSymbolicLink(store.resolve("lock"), Path.of(stale));
        assertThatThrownBy(() -> open("pull")).isInstanceOfSatisfying(TxnException.class,
                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.ROLLBACK_INCOMPLETE));
        assertThat(exists(store.resolve("rollback-incomplete"))).isTrue();
        assertThat(str(store.resolve("data/a.i"))).isEqualTo("01234567");
        // a second write after the lock is released is also rejected (marker)
        assertThat(exists(store.resolve("lock"))).isFalse();
        assertThatThrownBy(() -> open("pull")).isInstanceOfSatisfying(TxnException.class,
                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.ROLLBACK_INCOMPLETE));
        // recover compares the undo lengths again and, if the repository is still half rolled back, reports it without removing the marker; it is removed once the library rollback finishes
        assertThat(Recovery.recover(layout(), 0)).isEqualTo(Recovery.Outcome.MARKER_KEPT);
        assertThat(exists(store.resolve("rollback-incomplete"))).isTrue();
        Rollback.Result r = Rollback.rollback(layout(), 0, false);
        assertThat(r.applied()).isTrue();
        assertThat(str(store.resolve("data/a.i"))).isEqualTo("0123");
        assertThat(exists(store.resolve("rollback-incomplete"))).isFalse();
        open("pull").abort();
    }

    @Test
    void noRefusalWhenOnlyStaleLockOrAllEntriesShorterOrLockNotStale() throws Exception {
        Files.writeString(store.resolve("data/a.i"), "01234567");
        Files.writeString(store.resolve("data/b.i"), "01234567");
        Files.writeString(store.resolve("undo"), "data/a.i\u00004\ndata/b.i\u00004\n"); // all shorter than actual: normal
        Files.createSymbolicLink(store.resolve("lock"), Path.of(StateRepos.staleOwner()));
        open("pull").abort();
        // no comparison when the lock is not stale
        Files.writeString(store.resolve("data/b.i"), "0123");
        open("pull").abort();
        assertThat(exists(store.resolve("rollback-incomplete"))).isFalse();
        // a normal repository with only a stale lock (no undo)
        Files.delete(store.resolve("undo"));
        Files.createSymbolicLink(store.resolve("lock"), Path.of(StateRepos.staleOwner()));
        open("pull").abort();
    }

    @Test
    void abortStillWorksOnInterruptedThread() throws Exception {
        // A-88: even in the interrupted state the rollback and release run to the end, and the interrupt state is restored afterwards
        Files.writeString(store.resolve("data/a.i"), "AAAA");
        Transaction tx = open("commit");
        Files.writeString(tx.trackAppend("data/a.i"), "AAAAB");
        Thread.currentThread().interrupt();
        try {
            tx.abort();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(str(store.resolve("data/a.i"))).isEqualTo("AAAA");
        assertThat(exists(store.resolve("lock"))).isFalse();
    }

    @Test
    void hardLinkedRevlogIsNotModifiedInPlaceOnAppend() throws Exception {
        Files.writeString(store.resolve("data/a.i"), "AAAA");
        Files.createLink(root.resolve("twin"), store.resolve("data/a.i"));
        Transaction tx = open("commit");
        Files.writeString(tx.trackAppend("data/a.i"), "AAAAB", StandardCharsets.ISO_8859_1);
        tx.commit();
        assertThat(str(root.resolve("twin"))).isEqualTo("AAAA");
    }

    @Test
    void workingCopyAbandonedLayoutWithoutStoreUsesHgDir() throws Exception {
        // A-74: without the store requirement, journal, undo and lock are in .hg
        SafeFiles.deleteTree(store);
        Files.writeString(hg.resolve("requires"), "revlogv1\n");
        Files.writeString(hg.resolve("data.tmp"), "x");
        Files.createDirectories(hg.resolve("data"));
        Transaction tx = open("commit");
        assertThat(exists(hg.resolve("journal"))).isTrue();
        assertThat(exists(hg.resolve("lock"))).isTrue();
        Files.writeString(tx.trackAppend("data/a.i"), "A");
        tx.commit();
        assertThat(exists(hg.resolve("undo"))).isTrue();
    }
}
