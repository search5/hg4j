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
package io.github.search5.hg4j.internal.compress;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;

/**
 * Writes a bzip2 stream that the standard bzip2 program can read.
 *
 * <p>{@link #finish()} writes the end marker and does not close the underlying stream; {@link #close()} finishes the stream if
 * that has not happened and then closes the underlying stream.
 *
 * @apiNote Not thread safe. Writing after {@link #finish()} raises {@link IOException}. The constructor rejects a level
 *     outside 1..9 with {@link IllegalArgumentException}. Heap use is about the block size (level times 100000 bytes) plus a
 *     sort workspace of four {@code int} arrays of the block length, allocated when the first block is encoded, so level 9 needs
 *     roughly 15 MiB.
 * @implNote A block holds at most {@code level * 100000 - 19} bytes after the initial run-length encoding. Each block is
 *     transformed with the Burrows-Wheeler transform: the cyclic rotations are sorted by prefix doubling with counting sort,
 *     which takes O(n log n) and does not degrade on uniform input. The result goes through move-to-front coding and zero-run
 *     coding, and is encoded with Huffman tables. Two identical tables are written and every selector points to the first, which
 *     is valid and keeps the encoder simple. Code lengths are limited to 17 by halving the weights until the limit holds; unused
 *     symbols get weight 1 so that every symbol has a code.
 */
public final class Bzip2OutputStream extends OutputStream {
    private static final int MAX_LEN = 17;
    private static final int GROUP_SIZE = 50;

    private final OutputStream out;
    private final int level;
    private final int blockMax;
    private final byte[] block;
    private int nblock;
    private int blockCrc = 0xffffffff;
    private int combinedCrc;
    private boolean headerDone;
    private boolean finished;

    // state of the initial run-length encoding
    private int runByte = -1;
    private int runCount;

    // bit writing
    private long bitBuf;
    private int bitCount;

    // sort workspace (allocated when the first block is written)
    private int[] p;
    private int[] pn;
    private int[] c;
    private int[] cn;

    private final byte[] one = new byte[1];

    /**
     * Creates the stream.
     *
     * @param out the destination; closed by {@link #close()} but not by {@link #finish()}
     * @param level the block size level, 1 to 9 (a block of {@code level * 100000} bytes before the run-length encoding)
     * @throws IllegalArgumentException if {@code level} is outside 1..9
     */
    public Bzip2OutputStream(OutputStream out, int level) {
        if (level < 1 || level > 9) {
            throw new IllegalArgumentException("level 1..9");
        }
        this.out = out;
        this.blockMax = level * 100_000 - 19;
        this.block = new byte[blockMax + 8];
        this.level = level;
    }

    @Override
    public void write(int b) throws IOException {
        one[0] = (byte) b;
        write(one, 0, 1);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
        if (finished) {
            throw new IOException("stream is finished");
        }
        for (int i = off; i < off + len; i++) {
            int v = b[i] & 0xff;
            if (v == runByte && runCount < 255 + 4) {
                runCount++;
            } else {
                flushRun();
                runByte = v;
                runCount = 1;
            }
        }
    }

    private void flushRun() throws IOException {
        if (runCount == 0) {
            return;
        }
        int need = runCount >= 4 ? 5 : runCount;
        if (nblock + need > blockMax) {
            endBlock();
        }
        for (int i = 0; i < runCount; i++) {
            blockCrc = Bzip2Crc.update(blockCrc, runByte);
        }
        if (runCount >= 4) {
            for (int i = 0; i < 4; i++) {
                block[nblock++] = (byte) runByte;
            }
            block[nblock++] = (byte) (runCount - 4);
        } else {
            for (int i = 0; i < runCount; i++) {
                block[nblock++] = (byte) runByte;
            }
        }
        runByte = -1;
        runCount = 0;
    }

    private void ensureHeader() throws IOException {
        if (!headerDone) {
            writeBits(8, 'B');
            writeBits(8, 'Z');
            writeBits(8, 'h');
            writeBits(8, '0' + level);
            headerDone = true;
        }
    }

    /**
     * Writes the end marker with the combined checksum and pads to a byte boundary. The underlying stream is flushed but not
     * closed. Does nothing when already finished.
     *
     * @throws IOException if writing fails
     */
    public void finish() throws IOException {
        if (finished) {
            return;
        }
        flushRun();
        if (nblock > 0) {
            endBlock();
        }
        ensureHeader();
        writeBits(24, 0x177245);
        writeBits(24, 0x385090);
        writeBits(32, combinedCrc);
        if (bitCount > 0) {
            writeBits(8 - bitCount, 0);
        }
        finished = true;
        out.flush();
    }

    @Override
    public void flush() throws IOException {
        out.flush();
    }

    @Override
    public void close() throws IOException {
        try {
            finish();
        } finally {
            out.close();
        }
    }

    // ---- bits ----

    private void writeBits(int n, int value) throws IOException {
        bitBuf = (bitBuf << n) | (value & ((1L << n) - 1));
        bitCount += n;
        while (bitCount >= 8) {
            out.write((int) (bitBuf >>> (bitCount - 8)) & 0xff);
            bitCount -= 8;
        }
        bitBuf &= (1L << bitCount) - 1;
    }

    // ---- blocks ----

    private void endBlock() throws IOException {
        ensureHeader();
        int n = nblock;
        int crc = ~blockCrc;
        combinedCrc = ((combinedCrc << 1) | (combinedCrc >>> 31)) ^ crc;
        int origPtr = sortRotations(n);
        // last column and the symbols in use
        boolean[] inUse = new boolean[256];
        byte[] last = new byte[n];
        for (int i = 0; i < n; i++) {
            int src = p[i] == 0 ? n - 1 : p[i] - 1;
            last[i] = block[src];
            inUse[block[src] & 0xff] = true;
        }
        byte[] unseqToSeq = new byte[256];
        int numInUse = 0;
        for (int i = 0; i < 256; i++) {
            if (inUse[i]) {
                unseqToSeq[i] = (byte) numInUse++;
            }
        }
        int alphaSize = numInUse + 2;
        int eob = numInUse + 1;
        // move-to-front and zero-run coding
        char[] syms = new char[n + 1];
        int ns = 0;
        int[] freq = new int[alphaSize];
        byte[] mtf = new byte[numInUse];
        for (int i = 0; i < numInUse; i++) {
            mtf[i] = (byte) i;
        }
        int zPend = 0;
        for (int i = 0; i < n; i++) {
            byte v = unseqToSeq[last[i] & 0xff];
            if (mtf[0] == v) {
                zPend++;
                continue;
            }
            if (zPend > 0) {
                ns = putRun(syms, ns, freq, zPend);
                zPend = 0;
            }
            int j = 1;
            while (mtf[j] != v) {
                j++;
            }
            System.arraycopy(mtf, 0, mtf, 1, j);
            mtf[0] = v;
            syms[ns++] = (char) (j + 1);
            freq[j + 1]++;
        }
        if (zPend > 0) {
            ns = putRun(syms, ns, freq, zPend);
        }
        syms[ns++] = (char) eob;
        freq[eob]++;
        int[] len = huffmanLengths(freq, alphaSize);
        int[] code = canonicalCodes(len, alphaSize);

        writeBits(24, 0x314159);
        writeBits(24, 0x265359);
        writeBits(32, crc);
        writeBits(1, 0);
        writeBits(24, origPtr);
        // symbol map
        int used16 = 0;
        for (int i = 0; i < 16; i++) {
            for (int j = 0; j < 16; j++) {
                if (inUse[i * 16 + j]) {
                    used16 |= 0x8000 >>> i;
                    break;
                }
            }
        }
        writeBits(16, used16);
        for (int i = 0; i < 16; i++) {
            if ((used16 & (0x8000 >>> i)) != 0) {
                int bits = 0;
                for (int j = 0; j < 16; j++) {
                    if (inUse[i * 16 + j]) {
                        bits |= 0x8000 >>> j;
                    }
                }
                writeBits(16, bits);
            }
        }
        int nSelectors = (ns + GROUP_SIZE - 1) / GROUP_SIZE;
        writeBits(3, 2);
        writeBits(15, nSelectors);
        for (int i = 0; i < nSelectors; i++) {
            writeBits(1, 0); // every selector uses the first table (move-to-front code 0)
        }
        for (int t = 0; t < 2; t++) {
            int curr = len[0];
            writeBits(5, curr);
            for (int i = 0; i < alphaSize; i++) {
                while (curr < len[i]) {
                    writeBits(2, 2);
                    curr++;
                }
                while (curr > len[i]) {
                    writeBits(2, 3);
                    curr--;
                }
                writeBits(1, 0);
            }
        }
        for (int i = 0; i < ns; i++) {
            int s = syms[i];
            writeBits(len[s], code[s]);
        }
        nblock = 0;
        blockCrc = 0xffffffff;
    }

    private static int putRun(char[] syms, int ns, int[] freq, int run) {
        int z = run - 1;
        while (true) {
            int s = (z & 1) != 0 ? 1 : 0;
            syms[ns++] = (char) s;
            freq[s]++;
            if (z < 2) {
                break;
            }
            z = (z - 2) / 2;
        }
        return ns;
    }

    /** Huffman code lengths, at most 17. Unused symbols get weight 1 so that every symbol has a code. */
    private static int[] huffmanLengths(int[] freq, int alphaSize) {
        long[] w = new long[alphaSize];
        for (int i = 0; i < alphaSize; i++) {
            w[i] = Math.max(freq[i], 1);
        }
        while (true) {
            int[] len = buildLengths(w, alphaSize);
            int max = 0;
            for (int l : len) {
                max = Math.max(max, l);
            }
            if (max <= MAX_LEN) {
                return len;
            }
            for (int i = 0; i < alphaSize; i++) {
                w[i] = 1 + w[i] / 2;
            }
        }
    }

    private static int[] buildLengths(long[] w, int n) {
        // nodes 0..n-1 are leaves, the rest are inner nodes; two sorted queues are used instead of a heap
        int[] order = new int[n];
        Integer[] boxed = new Integer[n];
        for (int i = 0; i < n; i++) {
            boxed[i] = i;
        }
        Arrays.sort(boxed, (a, b) -> Long.compare(w[a], w[b]));
        for (int i = 0; i < n; i++) {
            order[i] = boxed[i];
        }
        long[] weight = new long[2 * n];
        int[] parent = new int[2 * n];
        for (int i = 0; i < n; i++) {
            weight[i] = w[i];
        }
        int leafPos = 0;
        int innerPos = n;
        int innerEnd = n;
        for (int made = 0; made < n - 1; made++) {
            int[] pick = new int[2];
            for (int k = 0; k < 2; k++) {
                boolean useLeaf = leafPos < n && (innerPos >= innerEnd || weight[order[leafPos]] <= weight[innerPos]);
                pick[k] = useLeaf ? order[leafPos++] : innerPos++;
            }
            weight[innerEnd] = weight[pick[0]] + weight[pick[1]];
            parent[pick[0]] = innerEnd;
            parent[pick[1]] = innerEnd;
            innerEnd++;
        }
        int root = innerEnd - 1;
        int[] depth = new int[2 * n];
        int[] len = new int[n];
        for (int i = root - 1; i >= 0; i--) {
            depth[i] = depth[parent[i]] + 1;
            if (i < n) {
                len[i] = depth[i];
            }
        }
        return len;
    }

    private static int[] canonicalCodes(int[] len, int alphaSize) {
        int minLen = 32;
        int maxLen = 0;
        for (int i = 0; i < alphaSize; i++) {
            minLen = Math.min(minLen, len[i]);
            maxLen = Math.max(maxLen, len[i]);
        }
        int[] code = new int[alphaSize];
        int vec = 0;
        for (int l = minLen; l <= maxLen; l++) {
            for (int i = 0; i < alphaSize; i++) {
                if (len[i] == l) {
                    code[i] = vec++;
                }
            }
            vec <<= 1;
        }
        return code;
    }

    /**
     * Sorts the cyclic rotations of the block lexicographically into {@code p}, using prefix doubling and counting sort, O(n log n).
     * Returns the rank of rotation 0. When several rotations are equal (periodic input) pointing at any of them restores the same text.
     */
    private int sortRotations(int n) {
        if (p == null || p.length < n) {
            p = new int[Math.max(n, 16)];
            pn = new int[p.length];
            c = new int[p.length];
            cn = new int[p.length];
        }
        int[] cnt = new int[Math.max(256, n) + 1];
        for (int i = 0; i < n; i++) {
            cnt[block[i] & 0xff]++;
        }
        for (int i = 1; i < 256; i++) {
            cnt[i] += cnt[i - 1];
        }
        for (int i = n - 1; i >= 0; i--) {
            p[--cnt[block[i] & 0xff]] = i;
        }
        int classes = 1;
        c[p[0]] = 0;
        for (int i = 1; i < n; i++) {
            if (block[p[i]] != block[p[i - 1]]) {
                classes++;
            }
            c[p[i]] = classes - 1;
        }
        for (int h = 0; (1 << h) < n && classes < n; h++) {
            int shift = 1 << h;
            for (int i = 0; i < n; i++) {
                int v = p[i] - shift;
                pn[i] = v < 0 ? v + n : v;
            }
            Arrays.fill(cnt, 0, classes + 1, 0);
            for (int i = 0; i < n; i++) {
                cnt[c[pn[i]]]++;
            }
            for (int i = 1; i < classes; i++) {
                cnt[i] += cnt[i - 1];
            }
            for (int i = n - 1; i >= 0; i--) {
                p[--cnt[c[pn[i]]]] = pn[i];
            }
            cn[p[0]] = 0;
            classes = 1;
            for (int i = 1; i < n; i++) {
                int a = p[i];
                int b = p[i - 1];
                int a2 = a + shift >= n ? a + shift - n : a + shift;
                int b2 = b + shift >= n ? b + shift - n : b + shift;
                if (c[a] != c[b] || c[a2] != c[b2]) {
                    classes++;
                }
                cn[a] = classes - 1;
            }
            int[] t = c;
            c = cn;
            cn = t;
        }
        for (int i = 0; i < n; i++) {
            if (p[i] == 0) {
                return i;
            }
        }
        throw new IllegalStateException();
    }
}
