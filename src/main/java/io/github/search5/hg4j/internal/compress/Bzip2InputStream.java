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

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/**
 * Decompresses <b>one</b> bzip2 stream.
 *
 * <p>It implements the published bzip2 format: block header, symbol map, selectors, Huffman tables, move-to-front and zero-run
 * coding, the inverse Burrows-Wheeler transform, and the run-length coding of runs of four or more. After the end marker and the
 * combined checksum have been read, no more input is read and {@code -1} is returned, even if another stream follows.
 *
 * @apiNote Memory is proportional to the block size only (one table of at most 900000 entries), and the expansion of repeat codes
 *     is produced byte by byte, so a block that expands hugely does not grow the heap; this is the defense against compression
 *     bombs. A block checksum or combined checksum mismatch, or any structural error, raises {@link IOException}; input that
 *     ends before the end marker raises {@link EOFException}. After a failure the stream stays broken and every later read throws.
 *     The legacy "randomised" blocks are accepted and de-randomised. Not thread safe.
 */
public final class Bzip2InputStream extends InputStream {
    private static final long BLOCK_MAGIC = 0x314159265359L;
    private static final long END_MAGIC = 0x177245385090L;
    private static final int MAX_CODE_LEN = 20;
    private static final int GROUP_SIZE = 50;
    private static final int MAX_SELECTORS = 18002;

    private final InputStream in;
    private final byte[] inBuf = new byte[8192];
    private int inPos;
    private int inLen;
    private long bitBuf;
    private int bitCount;

    private int[] tt = new int[0];
    private int blockMax;
    private boolean started;
    private boolean finished;
    private boolean failed;

    // decoding state of one block
    private int blockLeft;
    private int tPos;
    private int lastByte = -1;
    private int sameCount;
    private int repeatLeft;
    private int blockCrc;
    private int storedBlockCrc;
    private int combinedCrc;
    private boolean inBlock;

    /**
     * Creates the stream.
     *
     * @param in the compressed input; closed by {@link #close()}
     */
    public Bzip2InputStream(InputStream in) {
        this.in = in;
    }

    // ---- reading bits ----

    private int readBits(int n) throws IOException {
        while (bitCount < n) {
            if (inPos == inLen) {
                inLen = in.read(inBuf, 0, inBuf.length);
                inPos = 0;
                if (inLen <= 0) {
                    inLen = 0;
                    throw new EOFException("bzip2 stream ended unexpectedly");
                }
            }
            bitBuf = (bitBuf << 8) | (inBuf[inPos++] & 0xff);
            bitCount += 8;
        }
        int v = (int) ((bitBuf >>> (bitCount - n)) & ((1L << n) - 1));
        bitCount -= n;
        return v;
    }

    private int readBit() throws IOException {
        return readBits(1);
    }

    private long readLongBits(int n) throws IOException {
        long v = 0;
        for (int left = n; left > 0; ) {
            int k = Math.min(left, 16);
            v = (v << k) | readBits(k);
            left -= k;
        }
        return v;
    }

    // ---- reading ----

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        int n = read(one, 0, 1);
        return n < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) {
            return 0;
        }
        if (failed) {
            throw new IOException("bzip2 stream is broken");
        }
        try {
            if (!started) {
                readHeader();
                started = true;
            }
            int n = 0;
            while (n < len) {
                if (!inBlock) {
                    if (finished || !nextBlock()) {
                        break;
                    }
                }
                int c = nextByte();
                if (c < 0) {
                    endBlock();
                    if (n > 0) {
                        break; // return what has been produced already first
                    }
                    continue;
                }
                b[off + n++] = (byte) c;
                blockCrc = Bzip2Crc.update(blockCrc, c);
            }
            return n == 0 ? -1 : n;
        } catch (IOException e) {
            failed = true;
            throw e;
        } catch (RuntimeException e) {
            failed = true;
            throw new IOException("bzip2 data is corrupt", e);
        }
    }

    private void readHeader() throws IOException {
        if (readBits(8) != 'B' || readBits(8) != 'Z' || readBits(8) != 'h') {
            throw new IOException("not a bzip2 stream");
        }
        int level = readBits(8) - '0';
        if (level < 1 || level > 9) {
            throw new IOException("bad bzip2 block size");
        }
        blockMax = level * 100_000;
    }

    private void endBlock() throws IOException {
        inBlock = false;
        int crc = ~blockCrc;
        if (crc != storedBlockCrc) {
            throw new IOException("bzip2 block checksum mismatch");
        }
        combinedCrc = ((combinedCrc << 1) | (combinedCrc >>> 31)) ^ crc;
    }

    private @org.jspecify.annotations.Nullable Bzip2Randomisation randomisation;

    /** Reads the next block and prepares to decode it. At the end marker the combined checksum is verified and false is returned. */
    private boolean nextBlock() throws IOException {
        long magic = readLongBits(48);
        if (magic == END_MAGIC) {
            int stored = (int) readLongBits(32);
            if (stored != combinedCrc) {
                throw new IOException("bzip2 stream checksum mismatch");
            }
            finished = true;
            return false;
        }
        if (magic != BLOCK_MAGIC) {
            throw new IOException("bad bzip2 block header");
        }
        storedBlockCrc = (int) readLongBits(32);
        randomisation = readBit() != 0 ? new Bzip2Randomisation() : null;
        int origPtr = (int) readLongBits(24);
        readBlockData(origPtr);
        blockCrc = 0xffffffff;
        lastByte = -1;
        sameCount = 0;
        repeatLeft = 0;
        inBlock = true;
        return true;
    }

    private void readBlockData(int origPtr) throws IOException {
        // symbol map
        int used16 = readBits(16);
        byte[] seqToUnseq = new byte[256];
        int numInUse = 0;
        for (int i = 0; i < 16; i++) {
            if ((used16 & (0x8000 >>> i)) != 0) {
                int bits = readBits(16);
                for (int j = 0; j < 16; j++) {
                    if ((bits & (0x8000 >>> j)) != 0) {
                        seqToUnseq[numInUse++] = (byte) (i * 16 + j);
                    }
                }
            }
        }
        if (numInUse == 0) {
            throw new IOException("bzip2 block uses no symbols");
        }
        int alphaSize = numInUse + 2;
        int nGroups = readBits(3);
        if (nGroups < 2 || nGroups > 6) {
            throw new IOException("bad bzip2 table count");
        }
        int nSelectors = readBits(15);
        if (nSelectors < 1) {
            throw new IOException("bad bzip2 selector count");
        }
        byte[] selectors = new byte[Math.min(nSelectors, MAX_SELECTORS)];
        byte[] pos = new byte[nGroups];
        for (int i = 0; i < nGroups; i++) {
            pos[i] = (byte) i;
        }
        for (int i = 0; i < nSelectors; i++) {
            int j = 0;
            while (readBit() == 1) {
                if (++j >= nGroups) {
                    throw new IOException("bad bzip2 selector");
                }
            }
            byte tmp = pos[j];
            for (; j > 0; j--) {
                pos[j] = pos[j - 1];
            }
            pos[0] = tmp;
            if (i < selectors.length) {
                selectors[i] = tmp; // selectors beyond the limit are read and dropped
            }
        }
        // Huffman tables
        int[][] limit = new int[nGroups][MAX_CODE_LEN + 2];
        int[][] base = new int[nGroups][MAX_CODE_LEN + 2];
        int[][] perm = new int[nGroups][alphaSize];
        int[] minLens = new int[nGroups];
        for (int t = 0; t < nGroups; t++) {
            int[] len = new int[alphaSize];
            int curr = readBits(5);
            for (int i = 0; i < alphaSize; i++) {
                while (true) {
                    if (curr < 1 || curr > MAX_CODE_LEN) {
                        throw new IOException("bad bzip2 code length");
                    }
                    if (readBit() == 0) {
                        break;
                    }
                    curr += readBit() == 0 ? 1 : -1;
                }
                len[i] = curr;
            }
            minLens[t] = buildTable(len, alphaSize, limit[t], base[t], perm[t]);
        }
        // decode the symbols
        int eob = numInUse + 1;
        int[] counts = new int[256];
        byte[] mtf = new byte[256];
        for (int i = 0; i < numInUse; i++) {
            mtf[i] = (byte) i;
        }
        int nblock = 0;
        int groupNo = -1;
        int groupPos = 0;
        int runLen = 0;
        int runBit = 1;
        int[] curLimit = limit[0];
        int[] curBase = base[0];
        int[] curPerm = perm[0];
        int curMin = minLens[0];
        while (true) {
            if (groupPos == 0) {
                groupNo++;
                if (groupNo >= selectors.length) {
                    throw new IOException("bzip2 block has too few selectors");
                }
                int sel = selectors[groupNo];
                curLimit = limit[sel];
                curBase = base[sel];
                curPerm = perm[sel];
                curMin = minLens[sel];
                groupPos = GROUP_SIZE;
            }
            groupPos--;
            int len = curMin;
            int code = readBits(len);
            while (len <= MAX_CODE_LEN && code > curLimit[len]) {
                len++;
                code = (code << 1) | readBit();
            }
            if (len > MAX_CODE_LEN) {
                throw new IOException("bad bzip2 huffman code");
            }
            int idx = code - curBase[len];
            if (idx < 0 || idx >= alphaSize) {
                throw new IOException("bad bzip2 huffman code");
            }
            int sym = curPerm[idx];
            if (sym <= 1) { // RUNA, RUNB
                if (runLen > blockMax) {
                    throw new IOException("bzip2 run is too long");
                }
                runLen += runBit << sym;
                runBit <<= 1;
                continue;
            }
            if (runLen > 0) {
                int uc = seqToUnseq[mtf[0] & 0xff] & 0xff;
                if (nblock + runLen > blockMax) {
                    throw new IOException("bzip2 block is too large");
                }
                ensureTt(nblock + runLen);
                counts[uc] += runLen;
                Arrays.fill(tt, nblock, nblock + runLen, uc);
                nblock += runLen;
                runLen = 0;
                runBit = 1;
            }
            if (sym == eob) {
                break;
            }
            if (nblock >= blockMax) {
                throw new IOException("bzip2 block is too large");
            }
            int p = sym - 1;
            byte tmp = mtf[p];
            System.arraycopy(mtf, 0, mtf, 1, p);
            mtf[0] = tmp;
            int uc = seqToUnseq[tmp & 0xff] & 0xff;
            ensureTt(nblock + 1);
            counts[uc]++;
            tt[nblock++] = uc;
        }
        if (nblock == 0) {
            throw new IOException("empty bzip2 block");
        }
        if (origPtr >= nblock) {
            throw new IOException("bad bzip2 origin pointer");
        }
        // build the links for the inverse transform
        int[] cftab = new int[257];
        for (int i = 0; i < 256; i++) {
            cftab[i + 1] = cftab[i] + counts[i];
        }
        for (int i = 0; i < nblock; i++) {
            int uc = tt[i] & 0xff;
            tt[cftab[uc]++] |= i << 8;
        }
        blockLeft = nblock;
        tPos = tt[origPtr] >>> 8;
    }

    private void ensureTt(int need) {
        if (need > tt.length) {
            tt = Arrays.copyOf(tt, Math.min(blockMax, Math.max(need, Math.max(4096, tt.length * 2))));
        }
    }

    /** Builds the canonical code decoding table and returns the shortest code length. A table that is oversubscribed is refused. */
    private static int buildTable(int[] len, int alphaSize, int[] limit, int[] base, int[] perm) throws IOException {
        int minLen = 32;
        int maxLen = 0;
        for (int i = 0; i < alphaSize; i++) {
            minLen = Math.min(minLen, len[i]);
            maxLen = Math.max(maxLen, len[i]);
        }
        int pp = 0;
        for (int l = minLen; l <= maxLen; l++) {
            for (int i = 0; i < alphaSize; i++) {
                if (len[i] == l) {
                    perm[pp++] = i;
                }
            }
        }
        int[] count = new int[MAX_CODE_LEN + 2];
        for (int i = 0; i < alphaSize; i++) {
            count[len[i]]++;
        }
        Arrays.fill(limit, -1);
        int vec = 0;
        int index = 0;
        for (int l = minLen; l <= maxLen; l++) {
            base[l] = vec - index;
            vec += count[l];
            index += count[l];
            limit[l] = vec - 1;
            if (vec > (1 << l)) {
                throw new IOException("oversubscribed bzip2 huffman table");
            }
            vec <<= 1;
        }
        for (int l = maxLen + 1; l <= MAX_CODE_LEN; l++) {
            limit[l] = Integer.MAX_VALUE;
        }
        return minLen;
    }

    /** Returns the next byte of the block, expanding run-length codes, or -1 at the end of the block. */
    private int nextByte() {
        while (true) {
            if (repeatLeft > 0) {
                repeatLeft--;
                return lastByte;
            }
            if (blockLeft == 0) {
                return -1;
            }
            tPos = tt[tPos];
            int ch = tPos & 0xff;
            if (randomisation != null) {
                ch ^= randomisation.nextMask();
            }
            tPos >>>= 8;
            blockLeft--;
            if (sameCount == 4) {
                sameCount = 0;
                if (ch > 0) {
                    repeatLeft = ch - 1;
                    return lastByte;
                }
                continue;
            }
            if (ch == lastByte && sameCount > 0) {
                sameCount++;
            } else {
                lastByte = ch;
                sameCount = 1;
            }
            return ch;
        }
    }

    @Override
    public void close() throws IOException {
        in.close();
    }
}
