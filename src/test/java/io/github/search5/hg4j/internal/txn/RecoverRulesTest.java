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
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Rollback rules of S02 5.1: A-24, A-37 to A-40, A-83 to A-85, S01 F-98. */
class RecoverRulesTest {
    private Path root;
    private Path store;

    @BeforeEach
    void setUp() throws IOException {
        root = SafeFiles.newTempDir("rr");
        store = root.resolve(".hg/store");
        Files.createDirectories(store.resolve("data"));
        Files.writeString(root.resolve(".hg/requires"), "dotencode\nfncache\ngeneraldelta\nrevlogv1\nstore\n");
        Files.writeString(store.resolve("requires"), "");
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(root);
    }

    private void w(String rel, String content) throws IOException {
        Path p = store.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.write(p, content.getBytes(StandardCharsets.ISO_8859_1));
    }

    private String r(String rel) throws IOException {
        return new String(Files.readAllBytes(store.resolve(rel)), StandardCharsets.ISO_8859_1);
    }

    private Recovery.Outcome recover() throws IOException {
        return Recovery.recover(RepoLayout.open(root), 0);
    }

    @Test
    void truncatesToJournalLengthsAndRemovesNewFiles() throws IOException {
        w("data/a.txt.i", "0123456789");
        w("data/new.txt.i", "xyz");
        w("journal", "data/a.txt.i\0" + 4 + "\ndata/new.txt.i\0" + 0 + "\n");
        assertThat(recover()).isEqualTo(Recovery.Outcome.ROLLED);
        assertThat(r("data/a.txt.i")).isEqualTo("0123");
        assertThat(store.resolve("data/new.txt.i")).doesNotExist();
        assertThat(store.resolve("journal")).doesNotExist();
    }

    @Test
    void duplicateJournalEntryLastCompleteLineWinsAndPartialLastLineDropped() throws IOException {
        w("data/a.txt.i", "0123456789");
        w("journal", "data/a.txt.i\0" + 6 + "\ndata/a.txt.i\0" + 2 + "\ndata/a.txt.i\0" + 1);
        recover();
        // Observed with real hg 7.2: if the same file has several lines, the later line wins (the "first one" of spec A-24 is a correction candidate); an incompletely written last line is dropped
        assertThat(r("data/a.txt.i")).isEqualTo("01");
    }

    @Test
    void restoreFromCopyThenTruncateGivesOriginalInline() throws IOException {
        // A-29: even if the copy is from after a new revision was appended, truncating after the restore gives back the original
        w("data/a.txt.i", "SPLIT-INDEX-ONLY");
        w("data/a.txt.d", "chunks");
        w("data/journal.backup.a.txt.i.bck", "ORIGINAL+NEW");
        w("journal", "data/a.txt.i\0" + 8 + "\ndata/a.txt.d\0" + 0 + "\n");
        w("journal.backupfiles", "2\n\0data/a.txt.i\0data/journal.backup.a.txt.i.bck\0" + 0 + "\n");
        recover();
        assertThat(r("data/a.txt.i")).isEqualTo("ORIGINAL");
        assertThat(store.resolve("data/a.txt.d")).doesNotExist();
        assertThat(store.resolve("data/journal.backup.a.txt.i.bck")).doesNotExist();
        assertThat(store.resolve("journal.backupfiles")).doesNotExist();
    }

    @Test
    void restoreDoesNotWriteThroughSharedInode() throws IOException {
        // A-85: the content does not vanish even when the copy and the target are the same inode
        w("data/a.txt.i", "SAME");
        Files.createLink(store.resolve("data/journal.backup.a.txt.i.bck"), store.resolve("data/a.txt.i"));
        w("journal", "");
        w("journal.backupfiles", "2\n\0data/a.txt.i\0data/journal.backup.a.txt.i.bck\0" + 0 + "\n");
        recover();
        assertThat(r("data/a.txt.i")).isEqualTo("SAME");
    }

    @Test
    void deletesTemporaryAndNewFilesFromBackupList() throws IOException {
        w("fncache", "data/new.i\n");
        w("data/x.i.s", "tmp");
        w("phaseroots", "new");
        w("journal", "");
        w("journal.backupfiles", "2\n\0fncache\0\0" + 0 + "\n\0\0data/x.i.s\0" + 0 + "\n");
        recover();
        assertThat(store.resolve("fncache")).doesNotExist();
        assertThat(store.resolve("data/x.i.s")).doesNotExist();
        assertThat(r("phaseroots")).isEqualTo("new");
    }

    @Test
    void plainLocationLivesInHgDir() throws IOException {
        Files.writeString(root.resolve(".hg/bookmarks"), "new");
        Files.writeString(root.resolve(".hg/undo.backup.bookmarks.bck"), "old");
        w("journal", "");
        w("journal.backupfiles", "2\nplain\0bookmarks\0undo.backup.bookmarks.bck\0" + 0 + "\n");
        recover();
        assertThat(Files.readString(root.resolve(".hg/bookmarks"))).isEqualTo("old");
        assertThat(root.resolve(".hg/undo.backup.bookmarks.bck")).doesNotExist();
    }

    @Test
    void cacheFlagOneIsTreatedAsZero() throws IOException {
        Files.writeString(root.resolve(".hg/bookmarks"), "new");
        Files.writeString(root.resolve(".hg/undo.backup.bookmarks.bck"), "old");
        w("journal", "");
        w("journal.backupfiles", "2\nplain\0bookmarks\0undo.backup.bookmarks.bck\0" + 1 + "\n");
        recover();
        assertThat(Files.readString(root.resolve(".hg/bookmarks"))).isEqualTo("old");
    }

    @Test
    void changelogIndexIsTruncatedBeforeOthers() throws IOException {
        // A-38: the index is shortened first even if other files are still long mid-rollback. The intermediate state is produced by the interruption point.
        w("00changelog.i", "0123456789");
        w("00changelog.d", "abcdefghij");
        w("data/f.i", "ABCDEFGHIJ");
        w("journal", "data/f.i\0" + 5 + "\n00changelog.d\0" + 5 + "\n00changelog.i\0" + 5 + "\n");
        // put data/f.i in a read-only folder so truncation fails: the index must already have been cut
        Path dir = store.resolve("data");
        assertThat(dir.toFile().setWritable(false)).isTrue();
        try {
            if (!dir.toFile().canWrite()) {
                // with link count 2 a new file must be created, so the folder write failure occurs
                Files.createLink(root.resolve("hl"), store.resolve("data/f.i"));
                try {
                    recover();
                } catch (IOException expected) {
                    // failure midway
                }
                assertThat(r("00changelog.i")).isEqualTo("01234");
                assertThat(r("journal")).as("모두 처리되기 전에는 journal 을 지우지 않는다(A-39)").isNotEmpty();
            }
        } finally {
            dir.toFile().setWritable(true);
        }
    }

    @Test
    void hardLinkedFileIsNotModifiedInPlace() throws IOException {
        // F-98: a file with link count 2 or more is replaced with a new file before truncation
        w("data/a.txt.i", "0123456789");
        Path twin = root.resolve("twin.i");
        Files.createLink(twin, store.resolve("data/a.txt.i"));
        w("journal", "data/a.txt.i\0" + 3 + "\n");
        recover();
        assertThat(r("data/a.txt.i")).isEqualTo("012");
        assertThat(Files.readString(twin)).isEqualTo("0123456789");
    }

    @Test
    void errorsLeaveEverythingUntouched() throws IOException {
        w("data/a.txt.i", "0123");
        // length longer than the file
        w("journal", "data/a.txt.i\0" + 10 + "\n");
        assertThatThrownBy(this::recover).isInstanceOfSatisfying(TxnException.class,
                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CORRUPT));
        assertThat(r("journal")).isNotEmpty();
        assertThat(r("data/a.txt.i")).isEqualTo("0123");
        // a non-zero length for a nonexistent file
        w("journal", "data/none.i\0" + 3 + "\n");
        assertThatThrownBy(this::recover).isInstanceOf(TxnException.class);
        // version 9
        w("journal", "data/a.txt.i\0" + 2 + "\n");
        w("journal.backupfiles", "9\n");
        assertThatThrownBy(this::recover).isInstanceOf(TxnException.class);
        assertThat(r("data/a.txt.i")).isEqualTo("0123");
        assertThat(store.resolve("journal")).exists();
        // wrong position, path pointing outside
        w("journal.backupfiles", "2\nweird\0a\0b\0" + 0 + "\n");
        assertThatThrownBy(this::recover).isInstanceOf(TxnException.class);
        w("journal.backupfiles", "2\nplain\0../outside\0\0" + 0 + "\n");
        assertThatThrownBy(this::recover).isInstanceOf(TxnException.class);
        w("journal.backupfiles", "2\nplain\0/etc/x\0\0" + 0 + "\n");
        assertThatThrownBy(this::recover).isInstanceOf(TxnException.class);
        // the copy in the list is missing
        w("journal.backupfiles", "2\n\0data/a.txt.i\0data/journal.backup.a.txt.i.bck\0" + 0 + "\n");
        assertThatThrownBy(this::recover).isInstanceOf(TxnException.class);
        assertThat(r("data/a.txt.i")).isEqualTo("0123");
    }

    @Test
    void emptyBackupfilesAndPartialBackupfilesLineAreNotErrors() throws IOException {
        w("data/a.txt.i", "0123456789");
        w("journal", "data/a.txt.i\0" + 4 + "\n");
        w("journal.backupfiles", "");
        assertThat(recover()).isEqualTo(Recovery.Outcome.ROLLED);
        assertThat(r("data/a.txt.i")).isEqualTo("0123");
        w("journal", "data/a.txt.i\0" + 2 + "\n");
        w("journal.backupfiles", "2\n\0data/a.txt.i\0data/journal.backup.a.txt.i.bck\0" + 0); // no line feed
        assertThat(recover()).isEqualTo(Recovery.Outcome.ROLLED);
        assertThat(r("data/a.txt.i")).isEqualTo("01");
    }

    @Test
    void secondRecoverIsNone() throws IOException {
        w("journal", "");
        assertThat(recover()).isEqualTo(Recovery.Outcome.ROLLED);
        assertThat(recover()).isEqualTo(Recovery.Outcome.NONE);
    }

    @Test
    void recoverClearsRollbackMarkerWhenThereIsNoJournalAndNoUndo() throws IOException {
        // S02 A-91: if hg already recovered directly so undo is gone, recover removes the marker
        w("rollback-incomplete", "");
        assertThat(recover()).isEqualTo(Recovery.Outcome.NONE);
        assertThat(store.resolve("rollback-incomplete")).doesNotExist();
    }

    @Test
    void recoverClearsRollbackMarkerAfterRolling() throws IOException {
        w("rollback-incomplete", "");
        w("journal", "");
        assertThat(recover()).isEqualTo(Recovery.Outcome.ROLLED);
        assertThat(store.resolve("rollback-incomplete")).doesNotExist();
    }

    @Test
    void recoverClearsMarkerWhenUndoLengthsAreConsistent() throws IOException {
        w("data/a.i", "0123");
        w("data/b.i", "0123");
        w("undo", "data/a.i\0" + 4 + "\ndata/b.i\0" + 4 + "\n"); // all equal: not a half-rolled-back shape
        w("rollback-incomplete", "");
        assertThat(recover()).isEqualTo(Recovery.Outcome.NONE);
        assertThat(store.resolve("rollback-incomplete")).doesNotExist();
        w("data/a.i", "01234567");
        w("data/b.i", "01234567");
        w("rollback-incomplete", ""); // all longer (normal undo)
        assertThat(recover()).isEqualTo(Recovery.Outcome.NONE);
        assertThat(store.resolve("rollback-incomplete")).doesNotExist();
    }

    @Test
    void recoverKeepsMarkerAndReportsWhenUndoStillLooksHalfRolledBack() throws IOException {
        w("data/a.i", "01234567");
        w("data/b.i", "0123");
        w("undo", "data/a.i\0" + 4 + "\ndata/b.i\0" + 4 + "\n");
        w("rollback-incomplete", "");
        assertThat(recover()).isEqualTo(Recovery.Outcome.MARKER_KEPT);
        assertThat(store.resolve("rollback-incomplete")).exists();
        assertThat(r("data/a.i")).isEqualTo("01234567");
    }

    @Test
    void locksAreReleasedAfterRecover() throws IOException {
        w("journal", "");
        recover();
        assertThat(root.resolve(".hg/wlock")).doesNotExist();
        assertThat(store.resolve("lock")).doesNotExist();
    }
}
