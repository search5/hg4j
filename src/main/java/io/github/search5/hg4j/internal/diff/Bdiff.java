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
package io.github.search5.hg4j.internal.diff;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Computes the list of matching line blocks between two texts. A line is a byte sequence ending in {@code 0x0A}; trailing bytes
 * without a final {@code 0x0A} form one last line. Each distinct line gets an integer id and all further work uses {@code int}
 * arrays, so no per-line objects are created.
 *
 * @implNote The block selection (popular lines, candidates, best candidate, look-back window) and the final shifting of block
 *     boundaries follow the published Bdiff rules exactly, because the resulting block boundaries decide which lines a diff
 *     reports as changed and must match Mercurial 7.2 output. Heap use is proportional to the number of lines and distinct
 *     lines; there is no temporary disk use. The class is stateless and thread-safe; {@code RegionSearch} instances are
 *     confined to one call.
 */
public final class Bdiff {
    /** When the a side of a region is longer than this, only its last this-many lines are scanned for candidates. */
    private static final int LOOK_BACK_LINES = 30000;

    private Bdiff() {}

    /**
     * Finds where each line of a text starts.
     *
     * @param t the text
     * @return start offsets of all lines; the extra last element is {@code t.length}
     */
    public static int[] lineStarts(byte[] t) {
        int n = 0;
        for (byte x : t) {
            if (x == '\n') {
                n++;
            }
        }
        if (t.length > 0 && t[t.length - 1] != '\n') {
            n++;
        }
        int[] s = new int[n + 1];
        int k = 1;
        for (int i = 0; i < t.length && k <= n; i++) {
            if (t[i] == '\n') {
                s[k++] = i + 1;
            }
        }
        s[n] = t.length;
        return s;
    }

    /**
     * Lists the matching blocks of two texts.
     *
     * @param a the old text
     * @param b the new text
     * @return blocks as {@code {a1, a2, b1, b2}} (line numbers, end exclusive); the last element is the terminator
     *     {@code {an, an, bn, bn}}. Empty blocks can occur in the middle
     */
    public static List<int[]> blocks(byte[] a, byte[] b) {
        return blocks(a, lineStarts(a), b, lineStarts(b));
    }

    /**
     * Same as {@link #blocks(byte[], byte[])} but reuses line start tables the caller already has, which saves two arrays
     * proportional to the line count on large texts.
     *
     * @param a the old text
     * @param as line starts of {@code a}, from {@link #lineStarts}
     * @param b the new text
     * @param bs line starts of {@code b}, from {@link #lineStarts}
     * @return the blocks, as in {@link #blocks(byte[], byte[])}
     */
    public static List<int[]> blocks(byte[] a, int[] as, byte[] b, int[] bs) {
        return blocks(a, as, b, bs, null);
    }

    /**
     * Same as {@link #blocks(byte[], int[], byte[], int[])} but cooperative with cancellation on long inputs.
     *
     * @param a the old text
     * @param as line starts of {@code a}
     * @param b the new text
     * @param bs line starts of {@code b}
     * @param cancelled polled during line numbering and region search; may be {@code null} for no cancellation
     * @return the blocks, identical to the non-cancellable overload when not cancelled
     * @throws java.util.concurrent.CancellationException when {@code cancelled} returns {@code true}
     */
    public static List<int[]> blocks(byte[] a, int[] as, byte[] b, int[] bs, java.util.function.@org.jspecify.annotations.Nullable BooleanSupplier cancelled) {
        int na = as.length - 1;
        int nb = bs.length - 1;
        int[] ida = new int[na];
        int[] idb = new int[nb];
        int ids = number(a, as, b, bs, ida, idb, cancelled);
        return blocksOfIds(ida, idb, ids, cancelled);
    }

    /** Number of lines or rows between cancellation polls; batching keeps the polling cost low. */
    private static final int POLL = 1 << 14;

    private static void poll(java.util.function.@org.jspecify.annotations.Nullable BooleanSupplier cancelled) {
        if (cancelled != null && cancelled.getAsBoolean()) {
            throw new java.util.concurrent.CancellationException("cancelled");
        }
    }

    /**
     * Gives equal lines of both texts the same id and fills {@code ida} and {@code idb}.
     *
     * @return the number of distinct ids
     * @implNote Per id only the first line seen is remembered (its index for a, or its index plus the line count of a for b);
     *     its bytes are recovered from the start tables. The open-addressing hash table and the per-id arrays grow with the
     *     number of distinct lines, not the number of lines, and start at no more than {@code 1 << 17} slots (512 KiB), so a
     *     large text with many repeated lines does not allocate a table proportional to its line count. While numbering b,
     *     a line that follows a line equal to a's line j is first compared with a's line j + 1: lightly edited texts then skip
     *     hashing and table lookups with the same result.
     */
    static int number(byte[] a, int[] as, byte[] b, int[] bs, int[] ida, int[] idb) {
        return number(a, as, b, bs, ida, idb, null);
    }

    static int number(byte[] a, int[] as, byte[] b, int[] bs, int[] ida, int[] idb,
            java.util.function.@org.jspecify.annotations.Nullable BooleanSupplier cancelled) {
        int na = ida.length;
        int total = na + idb.length;
        // Initial size follows the line count but is capped at 1 << 17 slots: texts with many distinct lines avoid repeated
        // grow-and-rehash, and texts with many equal lines do not get a table proportional to their line count.
        int cap = 1 << 12;
        while (cap < (1 << 17) && cap < 2L * total) {
            cap <<= 1;
        }
        int[] table = new int[cap];
        Arrays.fill(table, -1);
        int room = Math.min(Math.max(total, 1), 1 << 10);
        int[] repLine = new int[room];
        int[] hashOf = new int[room];
        int ids = 0;
        int nextA = -1; // line after the a line that equalled the previous b line, or -1
        for (int pass = 0; pass < 2; pass++) {
            byte[] t = pass == 0 ? a : b;
            int[] st = pass == 0 ? as : bs;
            int[] out = pass == 0 ? ida : idb;
            for (int i = 0; i < out.length; i++) {
                if ((i & (POLL - 1)) == 0) {
                    poll(cancelled);
                }
                int s = st[i];
                int e = st[i + 1];
                if (pass == 1) {
                    // Shortcut: after a match with a's line j, the next b line usually equals a's line j + 1. Equal bytes mean
                    // an equal id, so hashing and the table lookup are skipped without changing the result.
                    int c = nextA;
                    if (c >= 0 && c < na && as[c + 1] - as[c] == e - s && Arrays.equals(a, as[c], as[c + 1], t, s, e)) {
                        out[i] = ida[c];
                        nextA = c + 1;
                        continue;
                    }
                }
                int h = lineHash(t, s, e);
                int slot = h & (cap - 1);
                int found = -1;
                while (table[slot] >= 0) {
                    int id = table[slot];
                    int rl = repLine[id];
                    byte[] r = rl < na ? a : b;
                    int[] rs = rl < na ? as : bs;
                    int ri = rl < na ? rl : rl - na;
                    if (hashOf[id] == h && rs[ri + 1] - rs[ri] == e - s && Arrays.equals(r, rs[ri], rs[ri + 1], t, s, e)) {
                        found = id;
                        break;
                    }
                    slot = (slot + 1) & (cap - 1);
                }
                if (pass == 1) {
                    nextA = found >= 0 && repLine[found] < na ? repLine[found] + 1 : -1;
                }
                if (found < 0) {
                    found = ids++;
                    if (found == repLine.length) {
                        int n = (int) Math.min((long) repLine.length * 2, Math.max(total, 1));
                        repLine = Arrays.copyOf(repLine, n);
                        hashOf = Arrays.copyOf(hashOf, n);
                    }
                    table[slot] = found;
                    repLine[found] = pass == 0 ? i : na + i;
                    hashOf[found] = h;
                    if ((long) ids * 2 > cap) {
                        cap <<= 1;
                        table = new int[cap];
                        Arrays.fill(table, -1);
                        for (int id = 0; id < ids; id++) {
                            int sl = hashOf[id] & (cap - 1);
                            while (table[sl] >= 0) {
                                sl = (sl + 1) & (cap - 1);
                            }
                            table[sl] = id;
                        }
                    }
                }
                out[i] = found;
            }
        }
        return ids;
    }

    private static final java.lang.invoke.VarHandle LONGS =
            java.lang.invoke.MethodHandles.byteArrayViewVarHandle(long[].class, java.nio.ByteOrder.LITTLE_ENDIAN);

    /** Hash of the line {@code t[s..e)}, mixing 8 bytes at a time (much faster than per-byte on short lines). Only the byte comparison decides equality, so collisions are harmless. */
    private static int lineHash(byte[] t, int s, int e) {
        long h = 0x9E3779B97F4A7C15L ^ (e - s);
        int k = s;
        for (; k + 8 <= e; k += 8) {
            h = (h ^ (long) LONGS.get(t, k)) * 0xFF51AFD7ED558CCDL;
            h ^= h >>> 32;
        }
        long tail = 0;
        for (int sh = 0; k < e; k++, sh += 8) {
            tail |= (long) (t[k] & 0xff) << sh;
        }
        h = (h ^ tail) * 0xC4CEB9FE1A85EC53L;
        h ^= h >>> 29;
        return (int) h ^ (int) (h >>> 32);
    }

    /** Builds the block list from two line-id sequences: region search, terminator, then boundary shifting. */
    static List<int[]> blocksOfIds(int[] ida, int[] idb, int ids) {
        return blocksOfIds(ida, idb, ids, null);
    }

    static List<int[]> blocksOfIds(int[] ida, int[] idb, int ids, java.util.function.@org.jspecify.annotations.Nullable BooleanSupplier cancelled) {
        List<int[]> out = new RegionSearch(ida, idb, ids, cancelled).collectBlocks();
        out.add(new int[] {ida.length, ida.length, idb.length, idb.length});
        settleGaps(out, ida, idb);
        return out;
    }

    /** A line that occurs in b more often than this is "popular" and can not end a candidate. */
    private static int popularLimit(int bLines) {
        return bLines < 31000 ? 1_000_000 / (bLines + 1) : bLines / 1000;
    }

    /**
     * Collects blocks by scanning regions depth-first from the inside out. One region is processed in two steps.
     * <ol>
     * <li>For every matching cell (candidate) the length of the diagonal run ending there is computed, while only the longest
     * length and two rows holding candidates of that length are remembered: the first such row, and the last such row that lies
     * in the front half and has a column to the right of the b region start.</li>
     * <li>The winner among equal-length candidates is chosen from those two rows at once.</li>
     * </ol>
     *
     * @implNote The two-row shortcut gives the same result as the rule "visit candidates in order and replace the current best
     *     whenever the new one is longer, or equal and (a) on another row, in the front half and right of the b start, or (b) on
     *     the same row, when the best column is beyond the b center or the row is the window start". Visiting is in ascending
     *     row order, so the first candidate with the maximum length becomes best; case (a) is decided by the largest column of a
     *     row and the last row satisfying it wins; case (b) only concerns the chosen row, whose columns are visited from the
     *     largest down, so it reduces to "move to the next column until one at or below the center appears (to the end when the
     *     row is the window start)". That decision needs only the column list of maximum-length candidates in the row.
     */
    private static final class RegionSearch {
        private final int[] ida;
        private final int[] idb;
        private final int limit;
        /** Per id, the span of b positions: {@code where[firstAt[id] .. firstAt[id + 1])} in ascending order. */
        private final int[] firstAt;
        private final int[] where;
        /** True for popular ids; such lines are skipped without consulting the position table. */
        private final boolean[] popular;
        /**
         * Two slots per diagonal (column minus row): the tick at which the last candidate was seen and the run length ending
         * there. Ticks grow in row order above {@code tickBase} for each region, so a tick at or below {@code tickBase} is
         * stale data from an earlier region.
         */
        private final int[] diagNotes;
        private int tickBase;
        private final java.util.function.@org.jspecify.annotations.Nullable BooleanSupplier cancelled;
        /** Columns of maximum-length candidates: current row, first such row, last row meeting the front-half condition. */
        private int[] rowCols;
        private int[] firstCols;
        private int[] strongCols;
        private int rowColCount;
        private int firstColCount;
        private int strongColCount;
        /** Result of the latest {@link #search}: block starts and length. */
        private int foundA;
        private int foundB;
        private int foundLength;

        RegionSearch(int[] ida, int[] idb, int ids, java.util.function.@org.jspecify.annotations.Nullable BooleanSupplier cancelled) {
            this.ida = ida;
            this.idb = idb;
            this.cancelled = cancelled;
            this.limit = popularLimit(idb.length);
            firstAt = new int[ids + 1];
            for (int id : idb) {
                firstAt[id + 1]++;
            }
            for (int id = 0; id < ids; id++) {
                firstAt[id + 1] += firstAt[id];
            }
            popular = new boolean[ids];
            for (int id = 0; id < ids; id++) {
                popular[id] = firstAt[id + 1] - firstAt[id] > limit;
            }
            int[] next = Arrays.copyOf(firstAt, ids);
            where = new int[idb.length];
            for (int j = 0; j < idb.length; j++) {
                where[next[idb[j]]++] = j;
            }
            int diagonals = ida.length + idb.length + 1;
            diagNotes = new int[2 * diagonals];
            int room = Math.min(limit, idb.length) + 1;
            rowCols = new int[room];
            firstCols = new int[room];
            strongCols = new int[room];
        }

        /** Scans regions left-first, depth-first and collects blocks in output order (ascending in a and b). The terminator is not added. */
        List<int[]> collectBlocks() {
            List<int[]> out = new ArrayList<>();
            // Explicit stack instead of recursion: block (start a, start b, length) plus the end (a, b) of the region to its right.
            int[] pending = new int[5 * 32];
            int depth = 0;
            int fromA = 0;
            int toA = ida.length;
            int fromB = 0;
            int toB = idb.length;
            int rounds = 0;
            while (true) {
                if ((++rounds & 63) == 0) {
                    poll(cancelled);
                }
                if (fromA < toA && fromB < toB) {
                    search(fromA, toA, fromB, toB);
                } else {
                    foundLength = 0;
                }
                if (foundLength > 0) {
                    if (depth + 5 > pending.length) {
                        pending = Arrays.copyOf(pending, pending.length * 2);
                    }
                    pending[depth++] = foundA;
                    pending[depth++] = foundB;
                    pending[depth++] = foundLength;
                    pending[depth++] = toA;
                    pending[depth++] = toB;
                    toA = foundA;
                    toB = foundB;
                } else if (depth > 0) {
                    toB = pending[--depth];
                    toA = pending[--depth];
                    int length = pending[--depth];
                    int startB = pending[--depth];
                    int startA = pending[--depth];
                    out.add(new int[] {startA, startA + length, startB, startB + length});
                    fromA = startA + length;
                    fromB = startB + length;
                } else {
                    return out;
                }
            }
        }

        /** Finds one block in the region {@code [fromA, toA) x [fromB, toB)} and stores it in {@code found*}; length 0 means none. */
        private void search(int fromA, int toA, int fromB, int toB) {
            int scanFrom = toA - fromA > LOOK_BACK_LINES ? toA - LOOK_BACK_LINES : fromA;
            int frontHalfEnd = (scanFrom + toA - 1) / 2;
            int centerB = (fromB + toB - 1) / 2;
            if (tickBase > 1 << 30) {
                Arrays.fill(diagNotes, 0);
                tickBase = 0;
            }
            int longest = 0;
            int firstRow = -1;
            int strongRow = -1;
            firstColCount = 0;
            strongColCount = 0;
            for (int chunk = scanFrom; chunk < toA; chunk += POLL) {
                poll(cancelled);
                int chunkEnd = Math.min(toA, chunk + POLL);
                for (int row = chunk; row < chunkEnd; row++) {
                    int id = ida[row];
                    if (popular[id]) {
                        continue;
                    }
                    int at = firstAtOrAfter(where, firstAt[id], firstAt[id + 1], fromB);
                    int end = firstAtOrAfter(where, at, firstAt[id + 1], toB);
                    rowColCount = 0;
                    for (; at < end; at++) {
                        int col = where[at];
                        int run = diagonalRunEndingAt(row, col, scanFrom, fromB);
                        if (run > longest) {
                            longest = run;
                            firstRow = row;
                            strongRow = -1;
                            firstColCount = 0;
                            strongColCount = 0;
                            rowColCount = 0;
                        }
                        if (run == longest) {
                            rowCols[rowColCount++] = col;
                        }
                    }
                    if (rowColCount > 0) {
                        if (row == firstRow) {
                            System.arraycopy(rowCols, 0, firstCols, 0, rowColCount);
                            firstColCount = rowColCount;
                        }
                        if (row <= frontHalfEnd && rowCols[rowColCount - 1] > fromB) {
                            strongRow = row;
                            System.arraycopy(rowCols, 0, strongCols, 0, rowColCount);
                            strongColCount = rowColCount;
                        }
                    }
                }
            }
            tickBase += toA - scanFrom + 1;
            int startA = fromA;
            int startB = fromB;
            int length = 0;
            if (longest > 0) {
                int row = strongRow >= 0 ? strongRow : firstRow;
                int[] cols = strongRow >= 0 ? strongCols : firstCols;
                int count = strongRow >= 0 ? strongColCount : firstColCount;
                int chosen = cols[0];
                if (row != scanFrom && chosen <= centerB) {
                    for (int k = 1; k < count && cols[k] <= centerB; k++) {
                        chosen = cols[k];
                    }
                }
                startA = row - longest + 1;
                startB = chosen - longest + 1;
                length = longest;
            }
            while (startA + length < toA && startB + length < toB && ida[startA + length] == idb[startB + length]) {
                length++;
            }
            foundA = startA;
            foundB = startB;
            foundLength = length;
        }

        /**
         * Length of the diagonal run ending at cell {@code (row, col)}: the number of consecutive equal lines going up-left. The
         * run stops at row {@code scanFrom} and column {@code fromB}. When the previous candidate on the same diagonal is
         * known, only the lines up to it are checked and its run length is reused.
         */
        private int diagonalRunEndingAt(int row, int col, int scanFrom, int fromB) {
            int shift = col - row;
            int note = 2 * (shift + ida.length);
            int run = 1;
            // The run is 1 when the cell up-left is outside the region or not equal.
            if (row > scanFrom && col > fromB && ida[row - 1] == idb[col - 1]) {
                int probe = row - 1;
                int seen = diagNotes[note];
                if (seen > tickBase) {
                    int known = scanFrom + (seen - tickBase - 1);
                    while (probe > known && ida[probe] == idb[probe + shift]) {
                        probe--;
                    }
                    run = probe > known ? row - probe : row - known + diagNotes[note + 1];
                } else {
                    int floor = Math.max(scanFrom, fromB - shift);
                    while (probe >= floor && ida[probe] == idb[probe + shift]) {
                        probe--;
                    }
                    run = row - probe;
                }
            }
            diagNotes[note] = tickBase + 1 + (row - scanFrom);
            diagNotes[note + 1] = run;
            return run;
        }
    }

    /** First index in the ascending range {@code positions[from, to)} whose value is at least {@code value}, or {@code to}. */
    private static int firstAtOrAfter(int[] positions, int from, int to, int value) {
        int low = from;
        int high = to;
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (positions[middle] < value) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        return low;
    }

    /**
     * Shifts block boundaries: for every pair of touching blocks (the gap between them is a pure insertion or deletion, or
     * absent), counts how many first lines of the lower block can move to the end of the upper block, then moves them at once.
     * Pairs are visited front to back and a pair reads the blocks as already adjusted by the previous pair.
     *
     * @implNote Counting first gives the same result as moving one line at a time: moving a line only changes one condition,
     *     "the two lines at the end of the upper block are equal"; the others (not the terminator, lower block not empty) can be
     *     computed in advance from the remaining line counts and the distance to the end of the texts.
     */
    private static void settleGaps(List<int[]> blocks, int[] ida, int[] idb) {
        for (int k = 0; k + 1 < blocks.size(); k++) {
            int[] upper = blocks.get(k);
            int[] lower = blocks.get(k + 1);
            if (upper[1] != lower[0] && upper[3] != lower[2]) {
                continue;
            }
            int room = Math.min(Math.min(ida.length - upper[1], idb.length - upper[3]),
                    Math.min(lower[1] - lower[0], lower[3] - lower[2]));
            int steps = 0;
            while (steps < room && ida[upper[1] + steps] == idb[upper[3] + steps]) {
                steps++;
            }
            upper[1] += steps;
            upper[3] += steps;
            lower[0] += steps;
            lower[2] += steps;
        }
    }
}
