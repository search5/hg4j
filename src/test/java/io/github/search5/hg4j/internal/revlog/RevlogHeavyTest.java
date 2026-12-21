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
package io.github.search5.hg4j.internal.revlog;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Large-input tests for S01 section 18 (Q-1, Q-3) and the completion criteria. They run only under {@code heavyTest} (-Xmx256m).
 * Reads a revlog holding a single 384 MiB file (without using a heap proportional to the full text size) and opens an index of one million revisions.
 */
@Tag("heavy")
class RevlogHeavyTest {
    private static final long BIG = 384L << 20;
    private static final long CHANGED_MIB = 100;
    private static final int CHANGED_OFF = 1000;
    private Path dir;

    @BeforeEach
    void setUp() throws IOException {
        dir = SafeFiles.newTempDir("heavy-");
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(dir);
    }

    private static final byte[][] POOL = new byte[16][];

    static {
        Random rnd = new Random(42);
        for (int i = 0; i < POOL.length; i++) {
            POOL[i] = new byte[1 << 20];
            rnd.nextBytes(POOL[i]);
        }
    }

    /** The m-th MiB of the text: repeats sixteen random 1 MiB blocks and overwrites the first 8 bytes of each MiB with its sequence number (so it does not compress). */
    private static byte[] mib(long m, boolean changed) {
        byte[] b = POOL[(int) (m & 15)].clone();
        ByteBuffer.wrap(b).putLong(0, m);
        if (changed && m == CHANGED_MIB) {
            for (int k = 0; k < 7; k++) {
                b[CHANGED_OFF + k] ^= (byte) 0x5a; // change seven bytes
            }
        }
        return b;
    }

    private static void generate(OutputStream out, boolean changed) throws IOException {
        for (long m = 0; m < BIG >> 20; m++) {
            out.write(mib(m, changed));
        }
    }

    private static MessageDigest nodeDigest(byte[] p1, byte[] p2) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        if (java.util.Arrays.compareUnsigned(p1, p2) <= 0) {
            md.update(p1);
            md.update(p2);
        } else {
            md.update(p2);
            md.update(p1);
        }
        return md;
    }

    private static final class DigestSink extends OutputStream {
        final MessageDigest md;
        long n;

        DigestSink(MessageDigest md) {
            this.md = md;
        }

        @Override
        public void write(int b) {
            md.update((byte) b);
            n++;
        }

        @Override
        public void write(byte[] b, int off, int len) {
            md.update(b, off, len);
            n += len;
        }
    }

    @Test
    void _384MiB_파일_개정_두_개를_256MiB_힙으로_흘려_읽는다() throws Exception {
        byte[] zero = new byte[20];
        // compute the hash of the two texts as streams to obtain the nodes
        DigestSink s0 = new DigestSink(nodeDigest(zero, zero));
        generate(s0, false);
        byte[] node0 = s0.md.digest();
        DigestSink s1 = new DigestSink(nodeDigest(node0, zero));
        generate(s1, true);
        byte[] node1 = s1.md.digest();

        Path idx = dir.resolve("big.i");
        Path dat = dir.resolve("big.d");
        // revision 0: 'u' + the whole text. Revision 1: a delta against revision 0 that replaces 7 bytes at [100MiB+1000, +7)
        byte[] orig = mib(CHANGED_MIB, false);
        byte[] changedBytes = java.util.Arrays.copyOfRange(mib(CHANGED_MIB, true), CHANGED_OFF, CHANGED_OFF + 7);
        assertThat(changedBytes).isNotEqualTo(java.util.Arrays.copyOfRange(orig, CHANGED_OFF, CHANGED_OFF + 7));
        long start = (CHANGED_MIB << 20) + CHANGED_OFF;
        ByteBuffer delta = ByteBuffer.allocate(12 + 7);
        delta.putInt((int) start).putInt((int) start + 7).putInt(7).put(changedBytes);
        byte[] dchunk = new byte[1 + delta.capacity()];
        dchunk[0] = 'u';
        System.arraycopy(delta.array(), 0, dchunk, 1, delta.capacity());
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(dat), 1 << 16)) {
            out.write('u');
            generate(out, false);
            out.write(dchunk);
        }
        ByteBuffer index = ByteBuffer.allocate(128);
        index.putInt(0, (2 << 16) | 1); // separate data file + generaldelta, version 1
        // entry 0
        index.putInt(8, (int) (BIG + 1)).putInt(12, (int) BIG).putInt(16, 0).putInt(20, 0).putInt(24, -1).putInt(28, -1);
        index.position(32).put(node0).position(64);
        // entry 1
        index.putLong(64, (BIG + 1) << 16).putInt(72, dchunk.length).putInt(76, (int) BIG).putInt(80, 0).putInt(84, 1)
                .putInt(88, 0).putInt(92, -1);
        index.position(96).put(node1);
        Files.write(idx, index.array());

        Revlog r = Revlog.open(idx, dat);
        assertThat(r.count()).isEqualTo(2);
        DigestSink read0 = new DigestSink(nodeDigest(zero, zero));
        assertThat(r.rawText(0, read0)).isEqualTo(BIG);
        assertThat(read0.md.digest()).isEqualTo(node0);
        DigestSink read1 = new DigestSink(nodeDigest(node0, zero));
        assertThat(r.rawText(1, read1)).isEqualTo(BIG);
        assertThat(read1.md.digest()).isEqualTo(node1);
        // no file is left behind after reading (reading writes nothing)
        try (var files = Files.list(dir)) {
            assertThat(files.count()).isEqualTo(2);
        }
    }

    @Test
    void 개정_100만_개의_색인을_열고_찾는다() throws Exception {
        final int n = 1_000_000;
        Path idx = dir.resolve("many.i");
        Path dat = dir.resolve("many.d");
        byte[][] sample = new byte[5][];
        int[] sampleRev = {0, 1, n / 2, n - 2, n - 1};
        byte[] zero = new byte[20];
        byte[] prev = zero;
        try (OutputStream ix = new BufferedOutputStream(Files.newOutputStream(idx), 1 << 20);
                OutputStream dx = new BufferedOutputStream(Files.newOutputStream(dat), 1 << 20)) {
            long pos = 0;
            for (int rev = 0; rev < n; rev++) {
                byte[] text = ("r" + rev + "\n").getBytes();
                byte[] node = NodeHash.of(rev > 0 ? prev : zero, zero, text);
                ByteBuffer e = ByteBuffer.allocate(64);
                e.putLong((pos << 16));
                e.putInt(text.length + 1).putInt(text.length).putInt(rev).putInt(rev).putInt(rev - 1).putInt(-1);
                e.put(node);
                byte[] entry = e.array();
                if (rev == 0) {
                    ByteBuffer.wrap(entry).putInt(0, (2 << 16) | 1);
                }
                ix.write(entry);
                dx.write('u');
                dx.write(text);
                pos += text.length + 1;
                for (int k = 0; k < sampleRev.length; k++) {
                    if (sampleRev[k] == rev) {
                        sample[k] = node;
                    }
                }
                prev = node;
            }
        }
        Runtime rt = Runtime.getRuntime();
        System.gc();
        long before = rt.totalMemory() - rt.freeMemory();
        Revlog r = Revlog.open(idx, dat);
        System.gc();
        long used = rt.totalMemory() - rt.freeMemory() - before;
        assertThat(r.count()).isEqualTo(n);
        for (int k = 0; k < sampleRev.length; k++) {
            assertThat(r.find(sample[k])).isEqualTo(sampleRev[k]);
            assertThat(r.node(sampleRev[k])).isEqualTo(sample[k]);
            assertThat(r.p1(sampleRev[k])).isEqualTo(sampleRev[k] - 1);
        }
        assertThat(r.find(new byte[] {9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9})).isEqualTo(-1);
        // a few dozen bytes per revision (no per-revision objects are created): under 100 MB for a million revisions
        assertThat(used).as("색인이 쓴 힙").isLessThan(100L << 20);
        assertThat(new String(r.rawText(n - 1))).isEqualTo("r" + (n - 1) + "\n");
    }
}
