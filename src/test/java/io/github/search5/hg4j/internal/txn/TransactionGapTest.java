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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Supplementary S02 tests: A-27, A-42, A-83, A-84, A-88 (Error). */
class TransactionGapTest {
    private Path root;
    private Path hg;
    private Path store;

    @BeforeEach
    void setUp() throws IOException {
        root = SafeFiles.newTempDir("txgap");
        hg = root.resolve(".hg");
        store = hg.resolve("store");
        Files.createDirectories(store.resolve("data"));
        Files.writeString(hg.resolve("requires"), "dotencode\nfncache\ngeneraldelta\nrevlogv1\nstore\n");
        Files.writeString(store.resolve("requires"), "");
    }

    @AfterEach
    void tearDown() throws IOException {
        Path data = store.resolve("data");
        if (Files.exists(data)) {
            Files.setPosixFilePermissions(data, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        SafeFiles.deleteTree(root);
    }

    private Transaction open(String name) throws IOException {
        return Transaction.open(RepoLayout.open(root), name, List.of(), 0);
    }

    private static boolean exists(Path p) {
        return Files.exists(p, LinkOption.NOFOLLOW_LINKS);
    }

    private static String str(Path p) throws IOException {
        return Files.readString(p, StandardCharsets.ISO_8859_1);
    }

    @Test
    void S02_A_88_닫기_전_콜백의_Error_도_되돌리고_잠금을_놓는다() throws Exception {
        Files.writeString(store.resolve("data/a.i"), "AAAA");
        Transaction tx = open("commit");
        Files.writeString(tx.trackAppend("data/a.i"), "AAAAB");
        tx.onPreClose(t -> {
            throw new OutOfMemoryError("test");
        });
        assertThatThrownBy(tx::commit).isInstanceOf(OutOfMemoryError.class);
        assertThat(str(store.resolve("data/a.i"))).isEqualTo("AAAA");
        assertThat(exists(store.resolve("journal"))).isFalse();
        assertThat(exists(store.resolve("lock"))).isFalse();
        assertThat(exists(hg.resolve("wlock"))).isFalse();
    }

    @Test
    void S02_A_88_본문의_Error_와_interrupt_상태가_겹쳐도_닫으면_끝까지_되돌리고_interrupt_는_되돌려_놓는다() throws Exception {
        Files.writeString(store.resolve("data/a.i"), "AAAA");
        try {
            try (Transaction tx = open("commit")) {
                Files.writeString(tx.trackAppend("data/a.i"), "AAAAB");
                Thread.currentThread().interrupt();
                throw new StackOverflowError("test");
            }
        } catch (StackOverflowError expected) {
            assertThat(Thread.currentThread().isInterrupted()).as("끝난 뒤 interrupt 상태를 되돌려 놓는다").isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(str(store.resolve("data/a.i"))).isEqualTo("AAAA");
        assertThat(exists(store.resolve("journal"))).isFalse();
        assertThat(exists(store.resolve("lock"))).isFalse();
        assertThat(exists(hg.resolve("wlock"))).isFalse();
    }

    @Test
    void S02_A_42_되돌리기_자체가_실패하면_journal_을_남기고_원래_실패와_함께_알린다() throws Exception {
        assumeTrue(!"root".equals(System.getProperty("user.name")));
        Transaction tx = open("commit");
        Path n = tx.trackAppend("data/new.i");
        Files.writeString(n, "N");
        tx.onPreClose(t -> {
            // makes the folder non-writable so the rollback cannot delete the new file
            Files.setPosixFilePermissions(store.resolve("data"), PosixFilePermissions.fromString("r-xr-xr-x"));
            throw new IOException("original failure");
        });
        assertThatThrownBy(tx::commit).isInstanceOf(IOException.class).hasMessage("original failure").satisfies(e -> {
            assertThat(e.getSuppressed()).hasSize(1);
            assertThat(e.getSuppressed()[0]).isInstanceOfSatisfying(TxnException.class,
                    t -> assertThat(t.kind()).isEqualTo(HgErrorKind.ROLLBACK_INCOMPLETE));
        });
        assertThat(exists(store.resolve("journal"))).as("recover 대상으로 journal 을 남긴다").isTrue();
        assertThat(exists(store.resolve("lock"))).as("실패해도 잠금은 놓는다").isFalse();
        assertThat(exists(hg.resolve("wlock"))).isFalse();
        // a leftover journal makes the next write rejected (ABANDONED)
        Files.setPosixFilePermissions(store.resolve("data"), PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThatThrownBy(() -> open("commit")).isInstanceOfSatisfying(TxnException.class,
                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.ABANDONED));
    }

    @Test
    void S02_A_83_죽은_트랜잭션의_남은_목록과_사본은_새로_만들고_살아_있는_파일을_자르지_않는다() throws Exception {
        Files.writeString(store.resolve("phaseroots"), "live");
        // no journal, but journal.backupfiles and the copies (hard links of live files) remain
        Files.writeString(store.resolve("journal.backupfiles"), "2\n\0phaseroots\0journal.backup.phaseroots.bck\00\n");
        Files.createLink(store.resolve("journal.backup.phaseroots.bck"), store.resolve("phaseroots"));
        Transaction tx = open("commit");
        assertThat(str(store.resolve("journal.backupfiles"))).as("남은 목록에 덧붙이지 않고 새로 만든다").isEqualTo("2\n");
        tx.backup(TxnPaths.STORE, "phaseroots");
        assertThat(str(store.resolve("phaseroots"))).as("살아 있는 파일은 그대로").isEqualTo("live");
        tx.publishReplace(Transaction.ORDER_PHASE, "", "phaseroots", "new".getBytes(StandardCharsets.UTF_8), null);
        tx.abort();
        assertThat(str(store.resolve("phaseroots"))).isEqualTo("live");
        assertThat(exists(store.resolve("journal.backupfiles"))).isFalse();
    }

    @Test
    void S02_A_84_A_27_journal_줄은_완성된_한_줄로_적히고_사본은_journal_이_있는_동안_남는다() throws Exception {
        Files.writeString(store.resolve("data/a.i"), "AAAA");
        Files.writeString(store.resolve("phaseroots"), "old");
        try (Transaction tx = open("commit")) {
            Files.writeString(tx.trackAppend("data/a.i"), "AAAAB");
            tx.backup(TxnPaths.STORE, "phaseroots");
            // while it is not yet closed, the journal and list on disk are intact line by line
            byte[] journal = Files.readAllBytes(store.resolve("journal"));
            assertThat(new String(journal, StandardCharsets.ISO_8859_1)).isEqualTo("data/a.i\u00004\n");
            String backupfiles = str(store.resolve("journal.backupfiles"));
            assertThat(backupfiles).startsWith("2\n").endsWith("\n");
            assertThat(backupfiles.substring(2)).isEqualTo("\0phaseroots\0journal.backup.phaseroots.bck\0" + "0\n");
            assertThat(exists(store.resolve("journal.backup.phaseroots.bck"))).as("목록의 사본이 있다").isTrue();
            // the copy keeps its original content after the change (the original is replaced by a rename, so the copy's inode is unchanged)
            tx.publishReplace(Transaction.ORDER_PHASE, "", "phaseroots", "new".getBytes(StandardCharsets.UTF_8), null);
            assertThat(str(store.resolve("journal.backup.phaseroots.bck"))).isEqualTo("old");
            tx.abort();
        }
        assertThat(str(store.resolve("phaseroots"))).isEqualTo("old");
    }
}
