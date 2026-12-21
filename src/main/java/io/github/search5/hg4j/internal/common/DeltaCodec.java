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
package io.github.search5.hg4j.internal.common;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Applies, creates, and composes revlog deltas.
 *
 * <p>A delta is a sequence of fragments {@code [start:4][end:4][len:4][len bytes]} (big-endian, ascending positions,
 * non-overlapping); each replaces {@code [start, end)} of the base text with {@code len} bytes. Consecutive fragments at the
 * same position are valid. Malformed input is always reported as an {@link IOException}.
 *
 * @apiNote Nothing is allocated up front from a length the delta declares. The streaming {@code apply} variants use heap
 *     that does not grow with the input and output sizes.
 * @implNote The messages {@code invalid patch} (range errors) and {@code patch cannot be decoded} (truncation) are the same on
 *     every path, so that {@code verify} reports the same line as Mercurial 7.2. When several defects are present the check
 *     order decides which one is reported: oversized length first, then range, then truncation; the in-memory and streaming
 *     variants use the same order. {@link StopPoint#poll()} is called every 8192 fragments in the in-memory variant.
 */
public final class DeltaCodec {
    private static final int COPY_BUF = 64 * 1024;
    /** Open end used while composing when the end of the base is not known. */
    private static final long OPEN_END = Long.MAX_VALUE / 4;

    private DeltaCodec() {}

    /** Source from which the base text is read in ranges (a file or memory). */
    public interface BaseSource {
        /**
         * Returns the length of the base text.
         *
         * @return length in bytes
         * @throws IOException if the length cannot be determined
         */
        long length() throws IOException;

        /**
         * Reads exactly {@code len} bytes of the base.
         *
         * @param position offset in the base
         * @param dst destination array
         * @param off first index in {@code dst}
         * @param len number of bytes to read
         * @throws IOException if the base is shorter or cannot be read
         */
        void readFully(long position, byte[] dst, int off, int len) throws IOException;
    }

    // ---- reading stored deltas (bounds) ----

    /** Number of empty fragments (no range and no new bytes) accepted in a stored delta; neither this library nor Mercurial 7.2 writes any. */
    private static final int EMPTY_FRAGMENTS_MAX = 1 << 16;

    /** The delta text itself is malformed. When read from stored data this means corruption (the reader chooses the error kind; for received data it stays an I/O error). */
    public static final class BadDelta extends IOException {
        private static final long serialVersionUID = 1L;

        BadDelta(String message) {
            super(message);
        }
    }

    /** A stored delta does not fit the base length or result length, so it exceeds the format's bounds. */
    public static final class OversizedDelta extends IOException {
        private static final long serialVersionUID = 1L;

        OversizedDelta() {
            super("patch cannot be decoded");
        }
    }

    /**
     * Collects a stored delta from a decompressed stream and checks its bounds while reading.
     *
     * <p>A delta that turns a text of length {@code baseLen} into one of length {@code resultLen} cannot exceed
     * {@code 12 * (baseLen + resultLen) + resultLen} bytes, because every non-empty fragment removes at least one base byte or
     * inserts at least one new byte. Up to 65536 empty fragments are tolerated (a received delta that contains empty fragments
     * is rebuilt, not stored as it is). Fragment headers are checked as they arrive, and a violation stops decompression at
     * once.
     *
     * @param in decompressed delta stream
     * @param baseLen length of the base text, or negative if unknown (then there is no bound)
     * @param resultLen length of the resulting text, or negative if unknown
     * @return the delta bytes
     * @throws IOException {@link BadDelta} or {@link OversizedDelta} when the stream violates the bounds, otherwise any read error
     */
    public static byte[] readStored(InputStream in, long baseLen, long resultLen) throws IOException {
        if (baseLen < 0 || resultLen < 0) {
            return in.readAllBytes();
        }
        byte[] buf = new byte[512];
        int have = 0;
        long next = 0; // position of the next fragment header
        long prevEnd = 0;
        long removed = 0;
        long inserted = 0;
        int empty = 0;
        while (true) {
            if (have == buf.length) {
                if (have >= Integer.MAX_VALUE - 8) {
                    throw new OversizedDelta();
                }
                buf = Arrays.copyOf(buf, (int) Math.min(2L * have, Integer.MAX_VALUE - 8));
            }
            int got = in.read(buf, have, Math.min(buf.length - have, COPY_BUF));
            if (got < 0) {
                break;
            }
            have += got;
            while (next + 12 <= have) {
                int p = (int) next;
                long start = u32(buf, p);
                long end = u32(buf, p + 4);
                long len = u32(buf, p + 8);
                if (start < prevEnd || start > end || end > baseLen) {
                    throw new BadDelta("invalid patch"); // same text as when applying, so verify prints the same line as Mercurial 7.2
                }
                inserted += len;
                // length of the new text produced up to this fragment
                if (start - removed + inserted > resultLen) {
                    throw new OversizedDelta();
                }
                if (len == 0 && start == end && ++empty > EMPTY_FRAGMENTS_MAX) {
                    throw new OversizedDelta();
                }
                removed += end - start;
                prevEnd = end;
                next += 12 + len;
            }
        }
        if (next != have) {
            throw new BadDelta("patch cannot be decoded");
        }
        return have == buf.length ? buf : Arrays.copyOf(buf, have);
    }

    // ---- applying ----

    /**
     * Applies a delta to a base text held in memory.
     *
     * <p>The result size is computed first so that the result is built in one allocation (the streaming variant copies the
     * base one more time). Errors and their precedence for malformed input are the same as in the streaming variant.
     *
     * @param base base text
     * @param delta delta to apply
     * @return the new text
     * @throws IOException {@link BadDelta} for a malformed delta or a result too large for an array; {@link EOFException} for a truncated fragment
     */
    public static byte[] apply(byte[] base, byte[] delta) throws IOException {
        final int baseLen = base.length;
        int p = 0;
        long prevEnd = 0;
        long total = 0;
        while (true) {
            int rem = delta.length - p;
            if (rem == 0) {
                break;
            }
            if (rem < 12) {
                throw new BadDelta("patch cannot be decoded");
            }
            long start = u32(delta, p);
            long end = u32(delta, p + 4);
            long len = u32(delta, p + 8);
            if (len > Integer.MAX_VALUE) {
                throw new BadDelta("patch cannot be decoded");
            }
            if (start > end || end > baseLen || start < prevEnd) {
                throw new BadDelta("invalid patch");
            }
            if (len > rem - 12) {
                throw new EOFException("patch cannot be decoded");
            }
            total += (start - prevEnd) + len;
            prevEnd = end;
            p += 12 + (int) len;
        }
        total += baseLen - prevEnd;
        if (total > Integer.MAX_VALUE - 16) {
            throw new BadDelta("patch result is too large");
        }
        byte[] out = new byte[(int) total];
        int o = 0;
        p = 0;
        prevEnd = 0;
        int fragments = 0;
        while (p < delta.length) {
            if ((++fragments & 8191) == 0) {
                StopPoint.poll();
            }
            int start = (int) u32(delta, p);
            int end = (int) u32(delta, p + 4);
            int len = (int) u32(delta, p + 8);
            System.arraycopy(base, (int) prevEnd, out, o, start - (int) prevEnd);
            o += start - (int) prevEnd;
            System.arraycopy(delta, p + 12, out, o, len);
            o += len;
            prevEnd = end;
            p += 12 + len;
        }
        System.arraycopy(base, (int) prevEnd, out, o, baseLen - (int) prevEnd);
        return out;
    }

    /**
     * Returns the ranges of the result text that a delta changed, as an array of {@code [start, end)} pairs. A deleted
     * fragment becomes an empty range at the place of deletion.
     *
     * @param base base text
     * @param delta a delta that {@link #apply(byte[], byte[])} accepts
     * @return the ranges as {@code [start0, end0, start1, end1, ...]}
     */
    public static int[] changedRanges(byte[] base, byte[] delta) {
        int count = 0;
        for (int p = 0; p < delta.length; p += 12 + (int) u32(delta, p + 8)) {
            count++;
        }
        int[] r = new int[count * 2];
        long prevEnd = 0;
        long o = 0;
        int i = 0;
        for (int p = 0; p < delta.length;) {
            long start = u32(delta, p);
            long end = u32(delta, p + 4);
            int len = (int) u32(delta, p + 8);
            o += start - prevEnd;
            r[i++] = (int) o;
            o += len;
            r[i++] = (int) o;
            prevEnd = end;
            p += 12 + len;
        }
        return r;
    }

    /**
     * Streaming apply: reads the base in ranges and the delta from the front, and writes the result directly.
     *
     * @param base source of the base text
     * @param delta delta stream
     * @param out receives the new text
     * @throws IOException {@link BadDelta} for a malformed delta, {@link EOFException} for a truncated one, or any read or write error
     */
    public static void apply(BaseSource base, InputStream delta, OutputStream out) throws IOException {
        long baseLen = base.length();
        long prevEnd = 0;
        byte[] hdr = new byte[12];
        byte[] buf = new byte[COPY_BUF];
        while (true) {
            int n = readUpTo(delta, hdr, 12);
            if (n == 0) {
                break;
            }
            if (n < 12) {
                throw new BadDelta("patch cannot be decoded");
            }
            long start = u32(hdr, 0);
            long end = u32(hdr, 4);
            long len = u32(hdr, 8);
            if (len > Integer.MAX_VALUE) {
                throw new BadDelta("patch cannot be decoded");
            }
            if (start > end || end > baseLen || start < prevEnd) {
                throw new BadDelta("invalid patch");
            }
            copyBase(base, prevEnd, start, buf, out);
            long left = len;
            while (left > 0) {
                int want = (int) Math.min(left, buf.length);
                int got = delta.read(buf, 0, want);
                if (got < 0) {
                    throw new EOFException("patch cannot be decoded");
                }
                out.write(buf, 0, got);
                left -= got;
            }
            prevEnd = end;
        }
        copyBase(base, prevEnd, baseLen, buf, out);
    }

    /**
     * Applies a delta while reading the base once from the front, for sources that cannot be read at random positions (such as
     * a compressed base chunk).
     *
     * <p>A delta produced by {@link #compose} can be used too, since its fragments are in ascending order.
     *
     * @param base base stream, read once from the front
     * @param delta delta stream
     * @param out receives the new text
     * @param baseLength length of the base, or negative if unknown; then the base after the last fragment is copied to its end and the range check is skipped
     * @return the number of bytes written
     * @throws IOException {@link BadDelta} for a malformed delta, {@link EOFException} if the base or delta is shorter than expected, or any read or write error
     */
    public static long applyForward(InputStream base, long baseLength, InputStream delta, OutputStream out)
            throws IOException {
        long[] pos = {0}; // position read in the base
        long written = 0;
        long prevEnd = 0;
        byte[] hdr = new byte[12];
        byte[] buf = new byte[COPY_BUF];
        while (true) {
            int n = readUpTo(delta, hdr, 12);
            if (n == 0) {
                break;
            }
            if (n < 12) {
                throw new BadDelta("patch cannot be decoded");
            }
            long start = u32(hdr, 0);
            long end = u32(hdr, 4);
            long len = u32(hdr, 8);
            if (len > Integer.MAX_VALUE) {
                throw new BadDelta("patch cannot be decoded");
            }
            if (start > end || (baseLength >= 0 && end > baseLength) || start < prevEnd) {
                throw new BadDelta("invalid patch");
            }
            written += copyForward(base, pos, start - prevEnd, buf, out, true);
            skipForward(base, pos, end - start, buf);
            long left = len;
            while (left > 0) {
                int got = delta.read(buf, 0, (int) Math.min(left, buf.length));
                if (got < 0) {
                    throw new EOFException("patch cannot be decoded");
                }
                out.write(buf, 0, got);
                left -= got;
                written += got;
            }
            prevEnd = end;
        }
        if (baseLength >= 0) {
            written += copyForward(base, pos, baseLength - prevEnd, buf, out, true);
        } else {
            int got;
            while ((got = base.read(buf)) >= 0) {
                out.write(buf, 0, got);
                written += got;
            }
        }
        return written;
    }

    private static long copyForward(InputStream base, long[] pos, long count, byte[] buf, OutputStream out,
            boolean write) throws IOException {
        long left = count;
        while (left > 0) {
            int got = base.read(buf, 0, (int) Math.min(left, buf.length));
            if (got < 0) {
                throw new EOFException("base text is shorter than the delta expects");
            }
            if (write) {
                out.write(buf, 0, got);
            }
            left -= got;
            pos[0] += got;
        }
        return count;
    }

    private static void skipForward(InputStream base, long[] pos, long count, byte[] buf) throws IOException {
        copyForward(base, pos, count, buf, OutputStream.nullOutputStream(), false);
    }

    private static void copyBase(BaseSource base, long from, long to, byte[] buf, OutputStream out) throws IOException {
        long pos = from;
        while (pos < to) {
            int n = (int) Math.min(to - pos, buf.length);
            base.readFully(pos, buf, 0, n);
            out.write(buf, 0, n);
            pos += n;
        }
    }

    private static int readUpTo(InputStream in, byte[] dst, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int n = in.read(dst, total, len - total);
            if (n < 0) {
                break;
            }
            total += n;
        }
        return total;
    }

    private static long u32(byte[] b, int o) {
        return ((b[o] & 0xffL) << 24) | ((b[o + 1] & 0xffL) << 16) | ((b[o + 2] & 0xffL) << 8) | (b[o + 3] & 0xffL);
    }

    // ---- prefix only ----

    /**
     * Returns how many leading bytes of the base text are needed to produce the first {@code limit} bytes of the text that
     * {@code delta} yields; if the base is shorter, reading all of it is enough. Walks the fragments from the front and
     * stops as soon as enough is known.
     *
     * @param delta the delta
     * @param limit number of leading bytes wanted from the new text
     * @return the length of the base prefix to read
     * @throws IOException {@link BadDelta} if the delta is malformed
     */
    public static long baseNeeded(byte[] delta, long limit) throws IOException {
        long newPos = 0;
        long oldPos = 0;
        int pos = 0;
        while (pos < delta.length) {
            if (delta.length - pos < 12) {
                throw new BadDelta("patch cannot be decoded");
            }
            long start = u32(delta, pos);
            long end = u32(delta, pos + 4);
            long len = u32(delta, pos + 8);
            if (len > delta.length - pos - 12 || start > end || start < oldPos) {
                throw new BadDelta("patch cannot be decoded");
            }
            pos += 12 + (int) len;
            long gap = start - oldPos;
            if (newPos + gap >= limit) {
                return oldPos + (limit - newPos);
            }
            newPos += gap;
            if (newPos + len >= limit) {
                return start;
            }
            newPos += len;
            oldPos = end;
        }
        return oldPos + (limit - newPos);
    }

    /**
     * Applies a delta to a leading part of the base text and returns the first {@code limit} bytes of the new text (all of it
     * if the new text is shorter).
     *
     * @param basePrefix the first bytes of the base; at least {@link #baseNeeded} long, or the whole base
     * @param delta the delta
     * @param limit number of leading bytes wanted from the new text
     * @return the leading bytes of the new text
     * @throws IOException {@link BadDelta} if the delta is malformed
     */
    public static byte[] applyPrefix(byte[] basePrefix, byte[] delta, long limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(limit, 1 << 16));
        long oldPos = 0;
        int pos = 0;
        while (pos < delta.length && out.size() < limit) {
            if (delta.length - pos < 12) {
                throw new BadDelta("patch cannot be decoded");
            }
            long start = u32(delta, pos);
            long end = u32(delta, pos + 4);
            long len = u32(delta, pos + 8);
            pos += 12;
            if (len > delta.length - pos || start > end || start < oldPos) {
                throw new BadDelta("patch cannot be decoded");
            }
            long copyTo = Math.min(start, basePrefix.length);
            if (copyTo > oldPos) {
                out.write(basePrefix, (int) oldPos, (int) Math.min(copyTo - oldPos, limit - out.size()));
            }
            if (out.size() < limit && start > basePrefix.length) {
                break; // the prefix is too short (the base is not that long): nothing more can be produced
            }
            out.write(delta, pos, (int) Math.min(len, limit - out.size()));
            pos += (int) len;
            oldPos = end;
        }
        if (pos >= delta.length && out.size() < limit && oldPos < basePrefix.length) {
            out.write(basePrefix, (int) oldPos, (int) Math.min(basePrefix.length - oldPos, limit - out.size()));
        }
        return out.toByteArray();
    }

    // ---- composing ----

    /** One fragment: replaces {@code [start, end)} of the base with {@code data}. */
    private record Fragment(long start, long end, byte[] data) {}

    private static List<Fragment> parse(byte[] delta) throws IOException {
        List<Fragment> out = new ArrayList<>();
        int pos = 0;
        long prevEnd = 0;
        while (pos < delta.length) {
            if (delta.length - pos < 12) {
                throw new BadDelta("patch cannot be decoded");
            }
            long start = u32(delta, pos);
            long end = u32(delta, pos + 4);
            long len = u32(delta, pos + 8);
            pos += 12;
            if (len > delta.length - pos || start > end || start < prevEnd) {
                throw new BadDelta("patch cannot be decoded");
            }
            out.add(new Fragment(start, end, Arrays.copyOfRange(delta, pos, pos + (int) len)));
            pos += (int) len;
            prevEnd = end;
        }
        return out;
    }

    /** A piece of text: a range of the base ({@code isBase}) or literal bytes ({@code data}). */
    private record Seg(boolean isBase, long a, long b, byte[] data) {
        long length() {
            return isBase ? b - a : data.length;
        }
    }

    /**
     * Returns one delta equal to applying {@code first} (base to middle text) and then {@code second} (middle text to new
     * text), without building the whole middle text; only the fragment lists are handled.
     *
     * @param first delta from the base to the middle text
     * @param second delta from the middle text to the new text
     * @return the combined delta
     * @throws IOException if either delta is malformed
     */
    public static byte[] compose(byte[] first, byte[] second) throws IOException {
        List<Seg> mid = new ArrayList<>();
        long prevEnd = 0;
        for (Fragment f : parse(first)) {
            if (f.start() > prevEnd) {
                mid.add(new Seg(true, prevEnd, f.start(), null));
            }
            if (f.data().length > 0) {
                mid.add(new Seg(false, 0, 0, f.data()));
            }
            prevEnd = f.end();
        }
        mid.add(new Seg(true, prevEnd, OPEN_END, null));

        List<Seg> fin = new ArrayList<>();
        int idx = 0;
        long segOff = 0; // length already used inside mid.get(idx)
        long midPos = 0;
        List<Fragment> second2 = parse(second);
        int fragments = 0;
        for (Fragment f : second2) {
            if ((++fragments & 1023) == 0) {
                StopPoint.poll();
            }
            // copy mid [midPos, f.start) unchanged
            long[] st = {idx, segOff};
            copySlice(mid, st, f.start() - midPos, fin);
            // discard mid [f.start, f.end)
            skip(mid, st, f.end() - f.start());
            idx = (int) st[0];
            segOff = st[1];
            if (f.data().length > 0) {
                fin.add(new Seg(false, 0, 0, f.data()));
            }
            midPos = f.end();
        }
        long[] st = {idx, segOff};
        copySlice(mid, st, OPEN_END, fin);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream lits = new ByteArrayOutputStream();
        long basePos = 0;
        int pieces = 0;
        for (Seg s : fin) {
            if ((++pieces & 1023) == 0) {
                StopPoint.poll();
            }
            if (!s.isBase()) {
                lits.writeBytes(s.data());
                continue;
            }
            if (s.length() == 0) {
                continue;
            }
            if (s.a() == basePos && lits.size() == 0) {
                basePos = s.b();
                continue;
            }
            if (s.a() < basePos) {
                throw new BadDelta("patch cannot be decoded");
            }
            writeFragment(out, basePos, s.a(), lits.toByteArray());
            lits.reset();
            basePos = s.b();
        }
        if (lits.size() > 0) {
            writeFragment(out, basePos, basePos, lits.toByteArray());
        }
        return out.toByteArray();
    }

    private static void copySlice(List<Seg> mid, long[] st, long length, List<Seg> dst) {
        long left = length;
        int idx = (int) st[0];
        long off = st[1];
        while (left > 0 && idx < mid.size()) {
            Seg s = mid.get(idx);
            long avail = s.length() - off;
            long n = Math.min(avail, left);
            if (n > 0) {
                dst.add(s.isBase() ? new Seg(true, s.a() + off, s.a() + off + n, null)
                    : new Seg(false, 0, 0, Arrays.copyOfRange(s.data(), (int) off, (int) (off + n))));
            }
            left -= n;
            off += n;
            if (off >= s.length()) {
                idx++;
                off = 0;
            }
        }
        st[0] = idx;
        st[1] = off;
    }

    private static void skip(List<Seg> mid, long[] st, long length) {
        long left = length;
        int idx = (int) st[0];
        long off = st[1];
        while (left > 0 && idx < mid.size()) {
            long avail = mid.get(idx).length() - off;
            long n = Math.min(avail, left);
            left -= n;
            off += n;
            if (off >= mid.get(idx).length()) {
                idx++;
                off = 0;
            }
        }
        st[0] = idx;
        st[1] = off;
    }

    private static void writeFragment(ByteArrayOutputStream out, long start, long end, byte[] data) {
        writeInt(out, start);
        writeInt(out, end);
        writeInt(out, data.length);
        out.writeBytes(data);
    }

    private static void writeInt(ByteArrayOutputStream out, long v) {
        out.write((int) (v >>> 24));
        out.write((int) (v >>> 16));
        out.write((int) (v >>> 8));
        out.write((int) v);
    }

    // ---- creating ----

    private static final int MAX_LINE = 1024;
    private static final int MIN_CHUNK = 64;
    private static final int MAX_OCCURRENCES = 64;

    /**
     * Creates a delta from a base text to a new text.
     *
     * <p>The bytes need not equal what Mercurial would write; applying the delta gives the new text. With {@code lineMode}
     * every fragment starts and ends at a line boundary of the base (used for manifests). Otherwise the common prefix and
     * suffix are removed first, and in the middle long common ranges are found over lines (long lines are cut into pieces
     * by content).
     *
     * @param base base text
     * @param text new text
     * @param lineMode true to restrict fragments to line boundaries of the base
     * @return the delta
     * @implNote The work is bounded by a budget that grows close to linearly with the input size; ranges left when the budget
     *     is used up are replaced as a whole. Tokens are lines, cut after {@code \n}; outside line mode a line of 1024 bytes or
     *     more, or a piece of at least 64 bytes whose rolling hash ends in zero eight bits, is cut further (content-defined
     *     chunking), so that an edit does not shift all later cut points.
     */
    public static byte[] make(byte[] base, byte[] text, boolean lineMode) {
        int bl = base.length;
        int tl = text.length;
        int p = 0;
        int lim = Math.min(bl, tl);
        while (p < lim && base[p] == text[p]) {
            p++;
        }
        if (p == bl && p == tl) {
            return new byte[0];
        }
        if (lineMode) {
            while (p > 0 && base[p - 1] != '\n') {
                p--;
            }
        }
        int s = 0;
        int slim = lim - p;
        while (s < slim && base[bl - 1 - s] == text[tl - 1 - s]) {
            s++;
        }
        if (lineMode) {
            // the fragment end (= suffix start) must be a line start in the base
            while (s > 0 && bl - s != 0 && base[bl - s - 1] != '\n') {
                s--;
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int bMidEnd = bl - s;
        int tMidEnd = tl - s;
        if (p < bMidEnd || p < tMidEnd) {
            diffMiddle(base, p, bMidEnd, text, p, tMidEnd, lineMode, out);
        }
        return out.toByteArray();
    }

    /** Writes the result of matching the middle ranges by tokens as fragments. */
    private static void diffMiddle(byte[] base, int bFrom, int bTo, byte[] text, int tFrom, int tTo, boolean lineMode,
        ByteArrayOutputStream out) {
        if (bFrom == bTo || tFrom == tTo) {
            writeFragment(out, bFrom, bTo, Arrays.copyOfRange(text, tFrom, tTo));
            return;
        }
        int[] aStarts = tokenize(base, bFrom, bTo, lineMode);
        int[] bStarts = tokenize(text, tFrom, tTo, lineMode);
        int na = aStarts.length - 1;
        int nb = bStarts.length - 1;
        int[] a = new int[na];
        int[] b = new int[nb];
        Map<Key, Integer> ids = new HashMap<>();
        for (int i = 0; i < na; i++) {
            a[i] = ids.computeIfAbsent(new Key(base, aStarts[i], aStarts[i + 1]), k -> ids.size());
        }
        for (int i = 0; i < nb; i++) {
            b[i] = ids.computeIfAbsent(new Key(text, bStarts[i], bStarts[i + 1]), k -> ids.size());
        }
        int[][] posB = positions(b, ids.size());
        List<int[]> blocks = new ArrayList<>(); // {aLo, aHi, bLo, bHi}: ranges of equal tokens
        long[] budget = {64L * (na + nb) + 100_000L};
        Deque<int[]> work = new ArrayDeque<>();
        work.push(new int[] {0, na, 0, nb});
        while (!work.isEmpty()) {
            int[] r = work.pop();
            findMatches(a, b, posB, r, blocks, work, budget);
        }
        blocks.sort((x, y) -> Integer.compare(x[0], y[0]));
        int pa = 0;
        int pb = 0;
        for (int[] m : blocks) {
            if (m[0] > pa || m[2] > pb) {
                writeFragment(out, aStarts[pa] , aStarts[m[0]], Arrays.copyOfRange(text, bStarts[pb], bStarts[m[2]]));
            }
            pa = m[1];
            pb = m[3];
        }
        if (pa < na || pb < nb) {
            writeFragment(out, aStarts[pa], aStarts[na], Arrays.copyOfRange(text, bStarts[pb], bStarts[nb]));
        }
    }

    /** In range {@code r}, finds the common head and tail and the longest common block, adds them to {@code blocks}, and queues the ranges on both sides in {@code work}. */
    private static void findMatches(int[] a, int[] b, int[][] posB, int[] r, List<int[]> blocks, Deque<int[]> work,
        long[] budget) {
        int aLo = r[0];
        int aHi = r[1];
        int bLo = r[2];
        int bHi = r[3];
        while (aLo < aHi && bLo < bHi && a[aLo] == b[bLo]) {
            aLo++;
            bLo++;
        }
        int preLen = aLo - r[0];
        if (preLen > 0) {
            blocks.add(new int[] {r[0], aLo, r[2], bLo});
        }
        int sufLen = 0;
        while (aLo < aHi && bLo < bHi && a[aHi - 1] == b[bHi - 1]) {
            aHi--;
            bHi--;
            sufLen++;
        }
        if (sufLen > 0) {
            blocks.add(new int[] {aHi, aHi + sufLen, bHi, bHi + sufLen});
        }
        if (aLo >= aHi || bLo >= bHi) {
            return;
        }
        if (budget[0] <= 0) {
            return; // work budget exhausted: the remaining range is left as a replacement
        }
        int bestLen = 0;
        int bestA = -1;
        int bestB = -1;
        int i = aLo;
        while (i < aHi) {
            int[] ps = posB[a[i]];
            int k = lowerBound(ps, bLo);
            int tried = 0;
            int advance = 1;
            for (; k < ps.length && ps[k] < bHi && tried < MAX_OCCURRENCES; k++, tried++) {
                int j = ps[k];
                int a0 = i;
                int b0 = j;
                while (a0 > aLo && b0 > bLo && a[a0 - 1] == b[b0 - 1]) {
                    a0--;
                    b0--;
                }
                int a1 = i + 1;
                int b1 = j + 1;
                while (a1 < aHi && b1 < bHi && a[a1] == b[b1]) {
                    a1++;
                    b1++;
                }
                budget[0] -= (i - a0) + (a1 - i) + 1;
                // among equal lengths choose the one nearest the middle of the range: always taking the first would shrink the
                // range by one block per step on texts with many equal blocks (scattered edits), use up the budget, and replace the rest as a whole
                if (a1 - a0 > bestLen
                        || a1 - a0 == bestLen && Math.abs((long) a0 + a1 - aLo - aHi) < Math.abs((long) bestA * 2 + bestLen - aLo - aHi)) {
                    bestLen = a1 - a0;
                    bestA = a0;
                    bestB = b0;
                }
                advance = Math.max(advance, a1 - i);
            }
            budget[0] -= tried + 1;
            i += advance;
            if (budget[0] <= 0) {
                break;
            }
        }
        if (bestLen == 0) {
            return;
        }
        blocks.add(new int[] {bestA, bestA + bestLen, bestB, bestB + bestLen});
        work.push(new int[] {aLo, bestA, bLo, bestB});
        work.push(new int[] {bestA + bestLen, aHi, bestB + bestLen, bHi});
    }

    private static int lowerBound(int[] arr, int key) {
        int lo = 0;
        int hi = arr.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (arr[mid] < key) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    private static int[][] positions(int[] b, int ids) {
        int[] count = new int[ids];
        for (int v : b) {
            count[v]++;
        }
        int[][] pos = new int[ids][];
        for (int i = 0; i < ids; i++) {
            pos[i] = new int[count[i]];
        }
        int[] fill = new int[ids];
        for (int i = 0; i < b.length; i++) {
            pos[b[i]][fill[b[i]]++] = i;
        }
        return pos;
    }

    /** Returns the token boundaries (start positions; the last is the end). A line is cut after {@code \n}; outside line mode a long line is cut further by content. */
    private static int[] tokenize(byte[] data, int from, int to, boolean lineMode) {
        int[] starts = new int[Math.max(16, (to - from) / 24)];
        int n = 0;
        int lineStart = from;
        starts[n++] = from;
        long h = 0;
        for (int i = from; i < to; i++) {
            byte c = data[i];
            h = (h << 1) + GEAR[c & 0xff];
            boolean cut = false;
            if (c == '\n') {
                cut = true;
            } else if (!lineMode) {
                int len = i + 1 - lineStart;
                cut = len >= MAX_LINE || (len >= MIN_CHUNK && (h & 0xff) == 0);
            }
            if (cut && i + 1 < to) {
                if (n == starts.length) {
                    starts = Arrays.copyOf(starts, n * 2);
                }
                starts[n++] = i + 1;
                lineStart = i + 1;
                h = 0;
            }
        }
        if (n + 1 > starts.length) {
            starts = Arrays.copyOf(starts, n + 1);
        }
        starts[n++] = to;
        return Arrays.copyOf(starts, n);
    }

    private static final long[] GEAR = new long[256];

    static {
        long x = 0x9E3779B97F4A7C15L;
        for (int i = 0; i < 256; i++) {
            x ^= x << 13;
            x ^= x >>> 7;
            x ^= x << 17;
            GEAR[i] = x;
        }
    }

    /** Wrapper that uses a byte range as a map key (equal content gives an equal token). */
    private static final class Key {
        private final byte[] data;
        private final int from;
        private final int to;
        private final int hash;

        Key(byte[] data, int from, int to) {
            this.data = data;
            this.from = from;
            this.to = to;
            int h = 1;
            for (int i = from; i < to; i++) {
                h = 31 * h + data[i];
            }
            this.hash = h;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Key k) || k.hash != hash || k.to - k.from != to - from) {
                return false;
            }
            return Arrays.equals(data, from, to, k.data, k.from, k.to);
        }
    }
}
