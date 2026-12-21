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
import io.github.search5.hg4j.internal.txn.Transaction;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * V03: checks (1) that a streamed delta can use as its base a revision larger than 32 MiB added earlier in the same transaction,
 * and (2) that the streamed delta of a manifest larger than 32 MiB is aligned to line boundaries (F-41). Everything runs under
 * {@code -Xmx256m}. Requires {@code hg} for {@code hg init}; tests are skipped without it. Tagged {@code heavy}.
 */
@Tag("heavy")
class SameTxAndManifestDeltaHeavyTest {
    private static final int LINES = 720_000; // 57 bytes per line: about 41 MB (39 MiB, above the 32 MiB threshold)
    private static final int WIDTH = 57;

    private static Path newRepo(Path work) throws Exception {
        TestHg.Out o = TestHg.run(work, "init", "r");
        assumeTrue(o.rc() == 0);
        return work.resolve("r");
    }

    private static byte[] sha1Of(Revlog rl, int rev) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        rl.rawText(rev, new OutputStream() {
            @Override
            public void write(int x) {
                md.update((byte) x);
            }

            @Override
            public void write(byte[] b, int o, int l) {
                md.update(b, o, l);
            }
        });
        return md.digest();
    }

    private static byte[] manifest(long seed) {
        Random r = new Random(seed);
        byte[] t = new byte[LINES * WIDTH];
        for (int i = 0; i < LINES; i++) {
            String s = "d%05d/f%07d\0".formatted(i / 100, i) + "%016x%016x%08x".formatted(r.nextLong(), r.nextLong(), r.nextInt()) + "\n";
            System.arraycopy(s.getBytes(StandardCharsets.ISO_8859_1), 0, t, i * WIDTH, WIDTH);
        }
        return t;
    }

    /** Edits a few lines by changing one hash character (a byte delta would start mid-line), deletes one line and inserts one (the rest shifts by whole lines). */
    private static byte[] edited(byte[] a) {
        byte[] b = a.clone();
        for (int i : new int[] {10, 5000, 400_000, 719_999}) {
            b[i * WIDTH + 30] = (byte) (b[i * WIDTH + 30] == 'a' ? 'b' : 'a');
        }
        byte[] c = new byte[b.length - WIDTH];
        int cut = 300_000 * WIDTH;
        System.arraycopy(b, 0, c, 0, cut);
        System.arraycopy(b, cut + WIDTH, c, cut, b.length - cut - WIDTH); // delete one line
        byte[] d = new byte[c.length + WIDTH];
        int at = 600_000 * WIDTH;
        System.arraycopy(c, 0, d, 0, at);
        byte[] ins = "d99999/f9999999\0aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n".getBytes(StandardCharsets.ISO_8859_1);
        assertThat(ins.length).isEqualTo(WIDTH);
        System.arraycopy(ins, 0, d, at, WIDTH);
        System.arraycopy(c, at, d, at + WIDTH, c.length - at);
        return d;
    }

    private static void assertLineAligned(Revlog rl, int rev, byte[] base) throws IOException {
        byte[] delta = rl.storedDelta(rev);
        assertThat(delta).as("개정 " + rev + " 는 delta 로 저장").isNotNull();
        ByteBuffer bb = ByteBuffer.wrap(delta);
        int hunks = 0;
        while (bb.remaining() > 0) {
            long from = bb.getInt() & 0xffffffffL;
            long to = bb.getInt() & 0xffffffffL;
            int len = bb.getInt();
            assertThat(from == 0 || base[(int) from - 1] == '\n').as("from " + from).isTrue();
            assertThat(to == base.length || base[(int) to - 1] == '\n').as("to " + to).isTrue();
            if (len > 0) {
                assertThat(bb.get(bb.position() + len - 1)).as("hunk " + hunks + " [" + from + "," + to + ") len " + len + " of " + delta.length).isEqualTo((byte) '\n');
            }
            bb.position(bb.position() + len);
            hunks++;
        }
        assertThat(hunks).isPositive();
    }

    /** The second revision of a manifest over 32 MiB is stored as a small delta whose hunks sit on line boundaries. */
    @Test
    void 삼십이_MiB_넘는_manifest_의_둘째_개정이_줄_경계_delta_로_저장된다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("mfbig");
        try {
            Path repo = newRepo(work);
            RepoLayout layout = RepoLayout.open(repo);
            byte[] a = manifest(1);
            byte[] bHash;
            byte[] aHash = MessageDigest.getInstance("SHA-1").digest(a);
            try (Transaction tx = Transaction.open(layout, "commit", List.of(), 0)) {
                new StoreWriter(tx).addRevision("00manifest.i", a, -1, -1, 0);
                tx.commit();
            }
            byte[] b = edited(a);
            bHash = MessageDigest.getInstance("SHA-1").digest(b);
            try (Transaction tx = Transaction.open(layout, "commit", List.of(), 0)) {
                new StoreWriter(tx).addRevision("00manifest.i", b, 0, -1, 1);
                tx.commit();
            }
            Path store = repo.resolve(".hg/store");
            Revlog rl = Revlog.open(store.resolve("00manifest.i"), store.resolve("00manifest.d"));
            assertThat(rl.count()).isEqualTo(2);
            assertThat(rl.storedLength(1)).as("둘째 개정은 작은 delta").isLessThan(1 << 20);
            assertLineAligned(rl, 1, a);
            assertThat(sha1Of(rl, 0)).isEqualTo(aHash);
            assertThat(sha1Of(rl, 1)).isEqualTo(bHash);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** A manifest over 32 MiB added in the same transaction still serves as the delta base, with line-aligned hunks. */
    @Test
    void 같은_트랜잭션에서_더한_삼십이_MiB_넘는_manifest_가_바탕이어도_delta() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("mfsame");
        try {
            Path repo = newRepo(work);
            RepoLayout layout = RepoLayout.open(repo);
            byte[] a = manifest(2);
            byte[] aHash = MessageDigest.getInstance("SHA-1").digest(a);
            byte[] bHash;
            try (Transaction tx = Transaction.open(layout, "commit", List.of(), 0)) {
                StoreWriter sw = new StoreWriter(tx);
                sw.addRevision("00manifest.i", a, -1, -1, 0);
                byte[] b = edited(a);
                bHash = MessageDigest.getInstance("SHA-1").digest(b);
                sw.addRevision("00manifest.i", b, 0, -1, 1);
                tx.commit();
            }
            Path store = repo.resolve(".hg/store");
            Revlog rl = Revlog.open(store.resolve("00manifest.i"), store.resolve("00manifest.d"));
            assertThat(rl.storedLength(1)).as("둘째 개정은 작은 delta").isLessThan(1 << 20);
            assertLineAligned(rl, 1, a);
            assertThat(sha1Of(rl, 0)).isEqualTo(aHash);
            assertThat(sha1Of(rl, 1)).isEqualTo(bHash);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** A 48 MiB file revision added in the same transaction still serves as the delta base for the next two revisions. */
    @Test
    void 같은_트랜잭션에서_더한_사십팔_MiB_파일_개정이_바탕이어도_delta() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("filesame");
        try {
            Path repo = newRepo(work);
            RepoLayout layout = RepoLayout.open(repo);
            long size = 48L << 20;
            Path f0 = work.resolve("f0.bin");
            Path f1 = work.resolve("f1.bin");
            Path f2 = work.resolve("f2.bin");
            byte[] mib = new byte[1 << 20];
            Random rnd = new Random(8);
            try (OutputStream o0 = Files.newOutputStream(f0); OutputStream o1 = Files.newOutputStream(f1);
                    OutputStream o2 = Files.newOutputStream(f2)) {
                for (int m = 0; m < 48; m++) {
                    rnd.nextBytes(mib);
                    mib[8] = 1;
                    o0.write(mib);
                    byte[] one = mib.clone();
                    byte[] two = mib.clone();
                    if (m == 20) {
                        one[500] ^= 0x55;
                        two[900] ^= 0x33;
                    }
                    o1.write(one);
                    o2.write(two);
                }
            }
            try (Transaction tx = Transaction.open(layout, "commit", List.of(), 0)) {
                StoreWriter sw = new StoreWriter(tx);
                sw.addRevisionFromFile("data/big.bin.i", f0, size, -1, -1, 0);
                sw.addRevisionFromFile("data/big.bin.i", f1, size, 0, -1, 1);
                sw.addRevisionFromFile("data/big.bin.i", f2, size, 0, -1, 2);
                tx.commit();
            }
            Path store = repo.resolve(".hg/store/data");
            Revlog rl = Revlog.open(store.resolve("big.bin.i"), store.resolve("big.bin.d"));
            assertThat(rl.count()).isEqualTo(3);
            for (int r = 1; r <= 2; r++) {
                assertThat(rl.storedLength(r)).as("개정 " + r + " 은 delta").isLessThan(1 << 20);
            }
            assertThat(rl.deltaParent(1)).isEqualTo(0);
            assertThat(rl.deltaParent(2)).isEqualTo(0);
            for (int r = 0; r < 3; r++) {
                MessageDigest md = MessageDigest.getInstance("SHA-1");
                try (var in = Files.newInputStream(r == 0 ? f0 : r == 1 ? f1 : f2)) {
                    byte[] b = new byte[1 << 16];
                    int n;
                    while ((n = in.read(b)) > 0) {
                        md.update(b, 0, n);
                    }
                }
                assertThat(sha1Of(rl, r)).as("개정 " + r).isEqualTo(md.digest());
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
