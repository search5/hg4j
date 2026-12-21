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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.txn.Rollback;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * S01 section 8, writing: adds revisions through {@link StoreWriter} and checks the result as a black box with a real hg
 * ({@code verify}, {@code log}, {@code cat}, {@code rollback}, {@code recover}). Requires {@code hg}; tests are skipped
 * without it.
 */
class StoreWriterTest {
    private RepoBuilder repo;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(TestHg.available());
        repo = new RepoBuilder();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (repo != null) {
            repo.cleanup();
        }
    }

    private static Map<String, byte[]> files(Object... kv) {
        Map<String, byte[]> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1] instanceof byte[] b ? b : ((String) kv[i + 1]).getBytes(StandardCharsets.UTF_8));
        }
        return m;
    }

    private void verifyClean() throws Exception {
        TestHg.Out v = repo.hg("verify");
        assertThat(v.rc()).as(v.out()).isEqualTo(0);
        assertThat(v.out()).doesNotContain("warning").doesNotContain("error");
    }

    /** The first commit is readable by a real hg and verifies cleanly. */
    @Test
    void firstCommitIsReadableAndVerifies() throws Exception {
        int r = repo.commit(files("a.txt", "hello\n"), -1, -1, 1_700_000_000L);
        assertThat(r).isEqualTo(0);
        verifyClean();
        assertThat(repo.hg("cat", "-r", "0", "a.txt").out()).isEqualTo("hello\n");
        assertThat(repo.hg("log", "-T", "{rev} {desc}\n").out()).isEqualTo("0 commit 0\n");
        // header of a new revlog (F-56): filelog and manifest start inline, the changelog is split from the start
        Revlog cl = Revlog.open(repo.hgDir().resolve("store/00changelog.i"), repo.hgDir().resolve("store/00changelog.d"));
        assertThat(cl.inline()).isFalse();
        assertThat(cl.generalDelta()).isFalse();
        Revlog fl = Revlog.open(repo.hgDir().resolve("store/data/a.txt.i"), repo.hgDir().resolve("store/data/a.txt.d"));
        assertThat(fl.inline()).isTrue();
        assertThat(fl.generalDelta()).isTrue();
        // the new filelog is registered in fncache
        assertThat(Files.readString(repo.hgDir().resolve("store/fncache"))).contains("data/a.txt.i");
    }

    /** Turns file name bytes into a string with one character per byte, the logical path form used by the store write layer. */
    private static String raw(int... bytes) {
        byte[] b = new byte[bytes.length];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) bytes[i];
        }
        return new String(b, StandardCharsets.ISO_8859_1);
    }

    /** File names that are not valid UTF-8 are stored under their own bytes and verify cleanly. */
    @Test
    void nonUtf8FileNamesAreWrittenAsTheirOwnBytesAndVerify() throws Exception {
        // a name starting with 0xff, an invalid UTF-8 sequence (0xc3 followed by 0x28), a non-UTF-8 folder name, and a lone continuation byte 0x80
        String a = raw(0xff, 'a');
        String b = raw('d', 0xc3, 0x28, '/', 'x');
        String c = raw('l', 'a', 't', 0xe9, '/', 0x80, '.', 't');
        int r = repo.commit(files(a, "one\n", b, "two\n", c, "three\n"), -1, -1, 1_700_000_000L);
        assertThat(r).isEqualTo(0);
        repo.commit(files(a, "one again\n"), 0, -1, 1_700_000_001L);
        verifyClean();
        TestHg.Out m = repo.hg("manifest", "--debug", "-r", "1");
        assertThat(m.rc()).isEqualTo(0);
        assertThat(m.out().lines().count()).isEqualTo(3);
        // verify the name as bytes: print the files of the changeset through hg's -T hex filter instead of passing the name as an argument
        TestHg.Out hex = repo.hg("log", "-r", "1", "-T", "{join(files, '|')|hex}");
        assertThat(hex.out().trim()).isEqualTo(java.util.HexFormat.of().formatHex(a.getBytes(StandardCharsets.ISO_8859_1)));
        // fncache lines hold the original byte names, before store encoding
        String fn = Files.readString(repo.hgDir().resolve("store/fncache"), StandardCharsets.ISO_8859_1);
        assertThat(fn).contains("data/" + a + ".i").contains("data/" + b + ".i").contains("data/" + c + ".i");
    }

    /** Rebuilding fncache for non-UTF-8 names reproduces the same set of lines. */
    @Test
    void nonUtf8FncacheRebuildGivesTheSameLinesAndVerifies() throws Exception {
        String a = raw(0xff, 'a');
        String b = raw('d', 0xc3, 0x28, '/', 'x');
        repo.commit(files(a, "one\n", b, "two\n"), -1, -1, 1_700_000_000L);
        Path fn = repo.hgDir().resolve("store/fncache");
        byte[] before = Files.readAllBytes(fn);
        Files.delete(fn);
        io.github.search5.hg4j.internal.admin.RebuildFncache.run(repo.layout(), 0, null, null);
        assertThat(new java.util.TreeSet<>(java.util.Arrays.asList(new String(Files.readAllBytes(fn), StandardCharsets.ISO_8859_1).split("\n"))))
                .isEqualTo(new java.util.TreeSet<>(java.util.Arrays.asList(new String(before, StandardCharsets.ISO_8859_1).split("\n"))));
        verifyClean();
    }

    /** Non-UTF-8 names verify under each store layout (without fncache, without dotencode, and without both). */
    @Test
    void nonUtf8NamesUnderEveryStoreLayout() throws Exception {
        for (String[] cfg : new String[][] {{"--config", "format.usefncache=false"}, {"--config", "format.dotencode=false"},
            {"--config", "format.usefncache=false", "--config", "format.dotencode=false"}}) {
            RepoBuilder r = new RepoBuilder(cfg);
            try {
                r.commit(files(raw(0xff, 'a'), "one\n", raw('A', 0xe9, '/', 0x80), "two\n"), -1, -1, 1_700_000_000L);
                TestHg.Out v = r.hg("verify");
                assertThat(v.rc()).as(String.join(" ", cfg) + "\n" + v.out()).isEqualTo(0);
                assertThat(Files.exists(r.hgDir().resolve("store/data/~ffa.i"))).isTrue();
            } finally {
                r.cleanup();
            }
        }
    }

    /** A repository without a store refuses a name that cannot be a file name on disk. */
    @Test
    void plainLayoutRefusesNamesThatCannotBeAFileName() throws Exception {
        RepoBuilder r = new RepoBuilder("--config", "format.usestore=false");
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> r.commit(files(raw(0xff, 'a'), "one\n"), -1, -1, 1_700_000_000L))
                    .isInstanceOf(io.github.search5.hg4j.internal.txn.TxnException.class);
            // the rejected transaction leaves the repository untouched
            TestHg.Out v = r.hg("verify");
            assertThat(v.rc()).as(v.out()).isEqualTo(0);
            assertThat(r.hg("log", "-T", "{rev}\n").out()).isEmpty();
        } finally {
            r.cleanup();
        }
    }

    /** Repeated one-line edits build delta chains that a real hg verifies. */
    @Test
    void severalCommitsDeltaChainsAndVerify() throws Exception {
        int p = -1;
        for (int i = 0; i < 12; i++) {
            byte[] c = RepoBuilder.lines(300, 0);
            c[i * 10] = 'X';
            p = repo.commit(files("dir/big.txt", c, "b" + (i % 3) + ".txt", "x" + i + "\n"), p, -1, 1_700_000_000L + i);
        }
        verifyClean();
        assertThat(repo.hg("log", "-T", "{rev}\n").out()).isEqualTo("11\n10\n9\n8\n7\n6\n5\n4\n3\n2\n1\n0\n");
        Revlog fl = Revlog.open(repo.hgDir().resolve("store/data/dir/big.txt.i"), repo.hgDir().resolve("store/data/dir/big.txt.d"));
        int deltas = 0;
        for (int i = 0; i < fl.count(); i++) {
            if (fl.deltaParent(i) >= 0) {
                deltas++;
            }
        }
        assertThat(deltas).as("개정마다 한 줄씩 고치면 delta 로 저장한다").isGreaterThan(5);
    }

    /** Adding a revision whose node already exists writes nothing. */
    @Test
    void duplicateNodeWritesNothing() throws Exception {
        repo.commit(files("a.txt", "same\n"), -1, -1, 1L);
        Path i = repo.hgDir().resolve("store/data/a.txt.i");
        long before = Files.size(i);
        try (var tx = io.github.search5.hg4j.internal.txn.Transaction.open(repo.layout(), "x", java.util.List.of(), 0)) {
            StoreWriter sw = new StoreWriter(tx);
            byte[] text = io.github.search5.hg4j.internal.format.FilelogText.build(java.util.List.of(), "same\n".getBytes(StandardCharsets.UTF_8));
            byte[] n1 = sw.addRevision("data/a.txt.i", text, -1, -1, 5);
            int count = sw.count("data/a.txt.i");
            assertThat(count).isEqualTo(1);
            assertThat(n1).hasSize(20);
            tx.commit();
        }
        assertThat(Files.size(i)).isEqualTo(before);
    }

    /** An inline revlog is split exactly at a total chunk length of 131072. */
    @Test
    void inlineSplitsAtExactly131072() throws Exception {
        // F-58: a total chunk length of 131072 or more splits the revlog, 131071 stays inline; random (incompressible) text sets the chunk length exactly
        for (int[] c : new int[][] {{131071 - 1, 0}, {131072 - 1, 1}}) {
            // the chunk is 'u' followed by the content, so chunk length = content length + 1
            byte[] rnd = new byte[c[0]];
            new java.util.Random(7).nextBytes(rnd);
            rnd[0] = 1;
            RepoBuilder r = new RepoBuilder();
            try {
                r.commit(files("f.bin", rnd), -1, -1, 1L);
                Revlog fl = Revlog.open(r.hgDir().resolve("store/data/f.bin.i"), r.hgDir().resolve("store/data/f.bin.d"));
                assertThat(fl.inline()).as("조각 길이 %d", c[0] + 1).isEqualTo(c[1] == 0);
                TestHg.Out v = r.hg("verify");
                assertThat(v.rc()).as(v.out()).isEqualTo(0);
                if (c[1] == 1) {
                    assertThat(Files.readString(r.hgDir().resolve("store/fncache"))).contains("data/f.bin.d");
                }
            } finally {
                r.cleanup();
            }
        }
    }

    /** Rolling back a commit that split a revlog restores the exact inline bytes and removes the {@code .d} file. */
    @Test
    void rollbackAfterSplitRestoresInlineBytesExactly() throws Exception {
        repo.commit(files("f.bin", "small\n"), -1, -1, 1L);
        Path i = repo.hgDir().resolve("store/data/f.bin.i");
        byte[] before = Files.readAllBytes(i);
        byte[] rnd = new byte[200_000];
        new java.util.Random(3).nextBytes(rnd);
        rnd[0] = 1;
        repo.commit(files("f.bin", rnd), 0, -1, 2L);
        Revlog fl = Revlog.open(i, repo.hgDir().resolve("store/data/f.bin.d"));
        assertThat(fl.inline()).isFalse();
        verifyClean();
        Rollback.Result r = Rollback.rollback(repo.layout(), 0, false);
        assertThat(r.applied()).isTrue();
        assertThat(Files.readAllBytes(i)).isEqualTo(before);
        assertThat(repo.hgDir().resolve("store/data/f.bin.d")).doesNotExist();
        verifyClean();
    }

    /** A real hg {@code rollback} undoes a commit written by this library. */
    @Test
    void realHgRollbackUndoesOurCommit() throws Exception {
        repo.commit(files("a.txt", "one\n"), -1, -1, 1L);
        repo.commit(files("a.txt", "two\n", "b.txt", "b\n"), 0, -1, 2L);
        TestHg.Out o = repo.hg("rollback", "-f");
        assertThat(o.rc()).as(o.out()).isEqualTo(0);
        verifyClean();
        assertThat(repo.hg("log", "-T", "{rev}\n").out()).isEqualTo("0\n");
    }

    /** Aborting leaves no trace, and a real hg {@code recover} rolls back a journal this library left behind. */
    @Test
    void abortLeavesNoTraceAndRealHgRecoverFinishesOurJournal() throws Exception {
        repo.commit(files("a.txt", "one\n"), -1, -1, 1L);
        Path store = repo.hgDir().resolve("store");
        byte[] ai = Files.readAllBytes(store.resolve("data/a.txt.i"));
        byte[] cl = Files.readAllBytes(store.resolve("00changelog.i"));
        repo.saveState();
        // abort
        try (var tx = io.github.search5.hg4j.internal.txn.Transaction.open(repo.layout(), "commit", java.util.List.of(), 0)) {
            StoreWriter sw = new StoreWriter(tx);
            repo.commitIn(sw, files("a.txt", "two\n"), 0, -1, 2L);
            // closing without commit() aborts the transaction
        }
        assertThat(Files.readAllBytes(store.resolve("data/a.txt.i"))).isEqualTo(ai);
        assertThat(Files.readAllBytes(store.resolve("00changelog.i"))).isEqualTo(cl);
        assertThat(store.resolve("journal")).doesNotExist();
        repo.restoreState();
        // simulate a crash just before closing: leave the journal behind and let a real hg recover
        var tx = io.github.search5.hg4j.internal.txn.Transaction.open(repo.layout(), "commit", java.util.List.of(), 0);
        StoreWriter sw = new StoreWriter(tx);
        RepoBuilder fresh = repo;
        fresh.commitIn(sw, files("a.txt", "three\n"), 0, -1, 3L);
        // the files are flushed and the transaction is left open (this process owns the lock); to imitate another process recovering, the locks are deleted by hand
        sw.getClass(); // keeps the reference alive
        assertThat(store.resolve("journal")).exists();
        // delete the lock files, then run hg recover
        Files.deleteIfExists(repo.hgDir().resolve("wlock"));
        Files.deleteIfExists(store.resolve("lock"));
        TestHg.Out o = repo.hg("recover");
        assertThat(o.rc()).as(o.out()).isEqualTo(0);
        verifyClean();
        assertThat(Files.readAllBytes(store.resolve("data/a.txt.i"))).isEqualTo(ai);
        assertThat(repo.hg("log", "-T", "{rev}\n").out()).isEqualTo("0\n");
        tx.abort();
    }
}
