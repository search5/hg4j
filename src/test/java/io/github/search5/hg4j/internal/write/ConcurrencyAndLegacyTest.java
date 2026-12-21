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
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.Rollback;
import io.github.search5.hg4j.internal.txn.Transaction;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** S02 A-18, A-56, A-80, A-81, A-86. */
class ConcurrencyAndLegacyTest {
    @Test
    void concurrentWritersAreAppliedOneByOneAndAllLand() throws Exception {
        assumeTrue(TestHg.available());
        RepoBuilder repo = new RepoBuilder();
        try {
            LayoutAppendTest.appendCommit(repo.layout(), "seed.txt", "seed\n", 0);
            List<Thread> threads = new ArrayList<>();
            AtomicReference<Throwable> err = new AtomicReference<>();
            for (int t = 0; t < 4; t++) {
                final int id = t;
                Thread th = new Thread(() -> {
                    try {
                        for (int i = 0; i < 3; i++) {
                            LayoutAppendTest.appendCommit(RepoLayout.open(repo.root), "t" + id + "-" + i + ".txt", "x" + id + i + "\n", 30_000);
                        }
                    } catch (Throwable e) {
                        err.compareAndSet(null, e);
                    }
                });
                threads.add(th);
                th.start();
            }
            for (Thread th : threads) {
                th.join();
            }
            assertThat(err.get()).isNull();
            TestHg.Out v = repo.hg("verify");
            assertThat(v.rc()).as(v.out()).isEqualTo(0);
            assertThat(repo.hg("log", "-T", "{rev}\n").out().lines().count()).isEqualTo(13);
            for (int t = 0; t < 4; t++) {
                for (int i = 0; i < 3; i++) {
                    assertThat(repo.hg("cat", "-r", "tip", "t" + t + "-" + i + ".txt").out()).isEqualTo("x" + t + i + "\n");
                }
            }
            assertThat(repo.hgDir().resolve("wlock")).doesNotExist();
            assertThat(repo.hgDir().resolve("store/lock")).doesNotExist();
        } finally {
            repo.cleanup();
        }
    }

    @Test
    void readersSeeConsistentStatesWhileWriterCommits() throws Exception {
        assumeTrue(TestHg.available());
        RepoBuilder repo = new RepoBuilder();
        try {
            LayoutAppendTest.appendCommit(repo.layout(), "seed.txt", "seed\n", 0);
            AtomicBoolean stop = new AtomicBoolean();
            AtomicReference<Throwable> err = new AtomicReference<>();
            Thread reader = new Thread(() -> {
                try {
                    Path store = repo.hgDir().resolve("store");
                    int last = 0;
                    while (!stop.get()) {
                        // A-52: read the changelog first, then the manifest and filelog the revision points to
                        Revlog cl = Revlog.open(store.resolve("00changelog.i"), store.resolve("00changelog.d"));
                        int n = cl.count();
                        if (n < last) {
                            throw new AssertionError("changelog 가 줄었다");
                        }
                        last = n;
                        Revlog mf = Revlog.open(store.resolve("00manifest.i"), store.resolve("00manifest.d"));
                        for (int r = Math.max(0, n - 2); r < n; r++) {
                            byte[] text = cl.rawText(r);
                            String m = new String(text, 0, 40, java.nio.charset.StandardCharsets.US_ASCII);
                            if (mf.find(java.util.HexFormat.of().parseHex(m)) < 0) {
                                throw new AssertionError("changelog 가 가리키는 manifest 가 없다");
                            }
                        }
                    }
                } catch (Throwable e) {
                    err.compareAndSet(null, e);
                }
            });
            reader.start();
            for (int i = 0; i < 15; i++) {
                LayoutAppendTest.appendCommit(repo.layout(), "w" + i + ".txt", "v" + i + "\n", 10_000);
            }
            stop.set(true);
            reader.join();
            assertThat(err.get()).isNull();
        } finally {
            repo.cleanup();
        }
    }

    private static long size(Path dir) throws IOException {
        try (var s = Files.walk(dir)) {
            long t = 0;
            for (Path p : (Iterable<Path>) s::iterator) {
                if (Files.isRegularFile(p)) {
                    t += Files.size(p);
                }
            }
            return t;
        }
    }

    @Test
    void abortAndRefusalLeaveHgDirSizeUnchangedAndSuccessGrowsByDataPlusUndoCopies() throws Exception {
        assumeTrue(TestHg.available());
        RepoBuilder repo = new RepoBuilder();
        try {
            byte[] big = new byte[2_000_000];
            new java.util.Random(5).nextBytes(big);
            big[0] = 1;
            repo.commit(java.util.Map.of("big.bin", big), -1, -1, 1L);
            long before = size(repo.hgDir());
            // Aborted
            repo.saveState();
            try (Transaction tx = Transaction.open(repo.layout(), "commit", List.of(), 0)) {
                StoreWriter sw = new StoreWriter(tx);
                byte[] c = big.clone();
                c[1000] ^= 1;
                repo.commitIn(sw, java.util.Map.of("big.bin", c), 0, -1, 2L);
            }
            repo.restoreState();
            // journal.desc may remain (A-79)
            assertThat(size(repo.hgDir()) - before).isLessThan(100);
            // Rejection (a leftover journal)
            Files.write(repo.hgDir().resolve("store/journal"), new byte[0]);
            long mid = size(repo.hgDir());
            try {
                Transaction.open(repo.layout(), "commit", List.of(), 0).abort();
            } catch (IOException expected) {
                // Rejected
            }
            assertThat(size(repo.hgDir())).isEqualTo(mid);
            Files.delete(repo.hgDir().resolve("store/journal"));
            // Success: a small edit of a large file is stored as a delta, so growth is small (no full copy is made, A-80)
            byte[] c = big.clone();
            c[1000] ^= 1;
            long b2 = size(repo.hgDir());
            repo.commit(java.util.Map.of("big.bin", c), 0, -1, 3L);
            assertThat(size(repo.hgDir()) - b2).as("저장소가 새 데이터와 undo 사본만큼 늘어남").isLessThan(300_000);
        } finally {
            repo.cleanup();
        }
    }

    /** Converts the changelog to inline, as in a repository from an old hg version (entries and chunks are joined in one {@code .i} and {@code .d} is deleted). */
    private static void makeChangelogInline(Path store) throws IOException {
        byte[] idx = Files.readAllBytes(store.resolve("00changelog.i"));
        byte[] dat = Files.exists(store.resolve("00changelog.d")) ? Files.readAllBytes(store.resolve("00changelog.d")) : new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int pos = 0;
        for (int o = 0; o < idx.length; o += 64) {
            byte[] e = java.util.Arrays.copyOfRange(idx, o, o + 64);
            int stored = ByteBuffer.wrap(e).getInt(8);
            if (o == 0) {
                ByteBuffer.wrap(e).putInt(0, (1 << 16) | 1);
            }
            out.write(e);
            out.write(dat, pos, stored);
            pos += stored;
        }
        Files.write(store.resolve("00changelog.i"), out.toByteArray());
        Files.deleteIfExists(store.resolve("00changelog.d"));
    }

    @Test
    void inlineChangelogIsSplitByFirstWriteAndRollbackRestoresInlineBytes() throws Exception {
        assumeTrue(TestHg.available());
        RepoBuilder repo = new RepoBuilder();
        try {
            repo.commit(java.util.Map.of("a.txt", "one\n".getBytes()), -1, -1, 1L);
            Path store = repo.hgDir().resolve("store");
            makeChangelogInline(store);
            TestHg.Out v0 = repo.hg("verify");
            assumeTrue(v0.rc() == 0, v0.out());
            byte[] inlineBytes = Files.readAllBytes(store.resolve("00changelog.i"));
            LayoutAppendTest.appendCommit(repo.layout(), "b.txt", "two\n");
            Revlog cl = Revlog.open(store.resolve("00changelog.i"), store.resolve("00changelog.d"));
            assertThat(cl.inline()).as("A-86: 크기와 관계없이 분리형으로").isFalse();
            assertThat(cl.count()).isEqualTo(2);
            TestHg.Out v = repo.hg("verify");
            assertThat(v.rc()).as(v.out()).isEqualTo(0);
            Rollback.rollback(repo.layout(), 0, false);
            assertThat(Files.readAllBytes(store.resolve("00changelog.i"))).isEqualTo(inlineBytes);
            assertThat(store.resolve("00changelog.d")).doesNotExist();
            assertThat(repo.hg("verify").rc()).isEqualTo(0);
            // A transaction that changes nothing leaves the changelog inline
            Transaction.open(repo.layout(), "pull", List.of(), 0).commit();
            assertThat(Files.readAllBytes(store.resolve("00changelog.i"))).isEqualTo(inlineBytes);
        } finally {
            repo.cleanup();
        }
    }
}
