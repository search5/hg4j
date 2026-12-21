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

/** S02 5.1 의 되돌리기 규칙: A-24, A-37~A-40, A-83~A-85, S01 F-98. */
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
        // 실제 hg 7.2 관찰: 같은 파일이 여러 줄이면 나중 줄(명세 A-24 의 "먼저 것"은 정정 후보); 끝의 덜 쓰인 줄은 버린다
        assertThat(r("data/a.txt.i")).isEqualTo("01");
    }

    @Test
    void restoreFromCopyThenTruncateGivesOriginalInline() throws IOException {
        // A-29: 사본이 새 개정을 덧붙인 뒤의 것이어도 복원 후 자르면 원래가 된다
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
        // A-85: 사본과 대상이 같은 inode 여도 내용이 사라지지 않는다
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
        // A-38: 되돌리는 도중 다른 파일이 아직 길어도 색인이 먼저 짧아진다. 중간 상태는 중단 지점으로 만든다.
        w("00changelog.i", "0123456789");
        w("00changelog.d", "abcdefghij");
        w("data/f.i", "ABCDEFGHIJ");
        w("journal", "data/f.i\0" + 5 + "\n00changelog.d\0" + 5 + "\n00changelog.i\0" + 5 + "\n");
        // data/f.i 를 읽기 전용 폴더에 두어 자르기에서 실패하게 한다: 색인은 이미 잘려 있어야 한다
        Path dir = store.resolve("data");
        assertThat(dir.toFile().setWritable(false)).isTrue();
        try {
            if (!dir.toFile().canWrite()) {
                // 링크 수 2 이면 새 파일을 만들어야 하므로 폴더 쓰기 실패가 난다
                Files.createLink(root.resolve("hl"), store.resolve("data/f.i"));
                try {
                    recover();
                } catch (IOException expected) {
                    // 중간 실패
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
        // F-98: 링크 수 2 이상의 파일은 자르기 전에 새 파일로 바꿔 끼운다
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
        // 파일보다 긴 길이
        w("journal", "data/a.txt.i\0" + 10 + "\n");
        assertThatThrownBy(this::recover).isInstanceOfSatisfying(TxnException.class,
                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CORRUPT));
        assertThat(r("journal")).isNotEmpty();
        assertThat(r("data/a.txt.i")).isEqualTo("0123");
        // 없는 파일에 0 이 아닌 길이
        w("journal", "data/none.i\0" + 3 + "\n");
        assertThatThrownBy(this::recover).isInstanceOf(TxnException.class);
        // 판 9
        w("journal", "data/a.txt.i\0" + 2 + "\n");
        w("journal.backupfiles", "9\n");
        assertThatThrownBy(this::recover).isInstanceOf(TxnException.class);
        assertThat(r("data/a.txt.i")).isEqualTo("0123");
        assertThat(store.resolve("journal")).exists();
        // 위치가 틀림, 경로가 밖을 가리킴
        w("journal.backupfiles", "2\nweird\0a\0b\0" + 0 + "\n");
        assertThatThrownBy(this::recover).isInstanceOf(TxnException.class);
        w("journal.backupfiles", "2\nplain\0../outside\0\0" + 0 + "\n");
        assertThatThrownBy(this::recover).isInstanceOf(TxnException.class);
        w("journal.backupfiles", "2\nplain\0/etc/x\0\0" + 0 + "\n");
        assertThatThrownBy(this::recover).isInstanceOf(TxnException.class);
        // 목록의 사본이 없음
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
        w("journal.backupfiles", "2\n\0data/a.txt.i\0data/journal.backup.a.txt.i.bck\0" + 0); // 개행 없음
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
        // S02 A-91(286회차): hg 로 직접 복구해 undo 가 이미 없으면 recover 가 표지를 지운다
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
        w("undo", "data/a.i\0" + 4 + "\ndata/b.i\0" + 4 + "\n"); // 모두 같음: 반쯤 되돌린 모양이 아님
        w("rollback-incomplete", "");
        assertThat(recover()).isEqualTo(Recovery.Outcome.NONE);
        assertThat(store.resolve("rollback-incomplete")).doesNotExist();
        w("data/a.i", "01234567");
        w("data/b.i", "01234567");
        w("rollback-incomplete", ""); // 모두 더 김(정상 undo)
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
