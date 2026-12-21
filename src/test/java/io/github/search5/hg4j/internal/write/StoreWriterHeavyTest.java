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
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S01 Q-1, section 18: under {@code -Xmx256m}, adds a 384 MiB file and then stores a second revision that differs by 7 bytes
 * as a small delta. Requires {@code hg} (for {@code hg init} and {@code hg verify}); tests are skipped without it. Tagged
 * {@code heavy}.
 */
@Tag("heavy")
class StoreWriterHeavyTest {
    private static final long SIZE = 384L << 20;

    /**
     * Writes 384 MiB built from sixteen random 1 MiB blocks repeated with a 16 MiB period, with the first 8 bytes of each MiB
     * replaced by its index; the content barely compresses.
     */
    private static void generate(Path f, byte[] seedBlock, boolean modified) throws IOException {
        generate(f, seedBlock, modified, false);
    }

    private static void generate(Path f, byte[] seedBlock, boolean modified, boolean inserted) throws IOException {
        try (OutputStream out = Files.newOutputStream(f)) {
            byte[] mib = new byte[1 << 20];
            Random r = new Random(11);
            byte[][] blocks = new byte[16][];
            for (long m = 0; m < 384; m++) {
                if (m < 16) {
                    r.nextBytes(mib);
                    // set the 9th byte to 1 (the first 8 bytes are overwritten by the index) to avoid a metadata header and NUL runs
                    mib[8] = 1;
                } else {
                    // repeat: the same block as 16 MiB earlier, regenerated from the same seed so the chunk can be recreated cheaply
                    Random rr = new Random(11);
                    for (long k = 0; k <= m % 16; k++) {
                        rr.nextBytes(mib);
                    }
                    mib[8] = 1;
                }
                ByteBuffer.wrap(mib).putLong(0, m);
                if (inserted && m == 200) {
                    // insert 1000 bytes in the middle: every later byte moves to a new offset
                    byte[] extra = new byte[1000];
                    new Random(99).nextBytes(extra);
                    out.write(extra);
                }
                if (modified && m == 200) {
                    for (int i = 0; i < 7; i++) {
                        mib[1000 + i] ^= 0x5a;
                    }
                }
                out.write(mib);
            }
            blocks[0] = seedBlock;
        }
    }

    private static long size(Path dir) throws IOException {
        try (Stream<Path> s = Files.walk(dir)) {
            long t = 0;
            for (Path p : (Iterable<Path>) s::iterator) {
                if (Files.isRegularFile(p)) {
                    t += Files.size(p);
                }
            }
            return t;
        }
    }

    private static byte[] sha1(Path f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        try (var in = Files.newInputStream(f)) {
            byte[] b = new byte[1 << 16];
            int n;
            while ((n = in.read(b)) > 0) {
                md.update(b, 0, n);
            }
        }
        return md.digest();
    }

    /** A 7-byte change to a 384 MiB file is stored as a delta of limited size; both revisions read back correctly, no journal or lock remains, and {@code hg verify} passes. */
    @Test
    void addBigFileThenSmallChangeUnderSmallHeap() throws Exception {
        assumeTrue(TestHg.available());
        RepoBuilder repo = new RepoBuilder();
        Path work = SafeFiles.newTempDir("big");
        try {
            Path a = work.resolve("a.bin");
            Path b = work.resolve("b.bin");
            generate(a, new byte[0], false);
            generate(b, new byte[0], true);
            int r0 = repo.commitBigFile("big.bin", a, SIZE, -1, 1L);
            long after0 = size(repo.hgDir());
            int r1 = repo.commitBigFile("big.bin", b, SIZE, r0, 2L);
            long growth = size(repo.hgDir()) - after0;
            assertThat(growth).as("둘째 개정의 저장 증가").isLessThan((long) (19.2 * 1024 * 1024));
            Path store = repo.hgDir().resolve("store");
            Revlog fl = Revlog.open(store.resolve("data/big.bin.i"), store.resolve("data/big.bin.d"));
            assertThat(fl.count()).isEqualTo(2);
            assertThat(fl.inline()).isFalse();
            assertThat(fl.deltaParent(1)).as("둘째 개정은 delta").isEqualTo(0);
            for (int i = 0; i < 2; i++) {
                MessageDigest md = MessageDigest.getInstance("SHA-1");
                fl.rawText(i, new java.io.OutputStream() {
                    @Override
                    public void write(int x) {
                        md.update((byte) x);
                    }

                    @Override
                    public void write(byte[] buf, int o, int l) {
                        md.update(buf, o, l);
                    }
                });
                assertThat(md.digest()).as("개정 %d 의 내용", i).isEqualTo(sha1(i == 0 ? a : b));
            }
            // no leftover transaction files
            for (String left : new String[] {"journal", "journal.backupfiles", "lock"}) {
                assertThat(store.resolve(left)).doesNotExist();
            }
            assertThat(r1).isEqualTo(1);
            TestHg.Out v = repo.hg("verify");
            assertThat(v.rc()).as(v.out()).isEqualTo(0);
        } finally {
            SafeFiles.deleteTree(work);
            repo.cleanup();
            RandomAccessFile unused = null;
            assertThat(unused).isNull();
        }
    }

    /** S16 D-4, S01 Q-5: a 384 MiB text with 1000 bytes inserted in the middle, which shifts every later byte, is still stored as a delta under {@code -Xmx256m}. */
    @Test
    void insertedBytesShiftEverythingStillStoredAsDelta() throws Exception {
        assumeTrue(TestHg.available());
        RepoBuilder repo = new RepoBuilder();
        Path work = SafeFiles.newTempDir("big");
        try {
            Path a = work.resolve("a.bin");
            Path b = work.resolve("b.bin");
            generate(a, new byte[0], false);
            generate(b, new byte[0], false, true);
            int r0 = repo.commitBigFile("big.bin", a, SIZE, -1, 1L);
            long after0 = size(repo.hgDir());
            int r1 = repo.commitBigFile("big.bin", b, Files.size(b), r0, 2L);
            long growth = size(repo.hgDir()) - after0;
            assertThat(growth).as("둘째 개정의 저장 증가(전체 글은 약 384 MiB)").isLessThan(1L << 20);
            Path store = repo.hgDir().resolve("store");
            Revlog fl = Revlog.open(store.resolve("data/big.bin.i"), store.resolve("data/big.bin.d"));
            assertThat(fl.count()).isEqualTo(2);
            assertThat(fl.deltaParent(1)).as("둘째 개정은 delta").isEqualTo(0);
            assertThat(fl.fullLength(1)).isEqualTo((int) Files.size(b));
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            fl.rawText(1, new java.io.OutputStream() {
                @Override
                public void write(int x) {
                    md.update((byte) x);
                }

                @Override
                public void write(byte[] buf, int o, int l) {
                    md.update(buf, o, l);
                }
            });
            assertThat(md.digest()).isEqualTo(sha1(b));
            assertThat(r1).isEqualTo(1);
            TestHg.Out v = repo.hg("verify");
            assertThat(v.rc()).as(v.out()).isEqualTo(0);
        } finally {
            SafeFiles.deleteTree(work);
            repo.cleanup();
        }
    }
}
