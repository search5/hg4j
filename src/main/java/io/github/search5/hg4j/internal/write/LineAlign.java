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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Aligns a large byte-level delta to line boundaries. A delta fragment of a manifest must start at the start of a line and end at
 * the end of a line.
 *
 * <p>The front of a fragment is widened back to the start of its line in the base (the new text over that range equals the base),
 * and the back is widened to the end of the next line of the base. Fragments that then touch the same line are merged into one.
 *
 * @implNote The base is streamed twice (once to find line boundaries, once to capture the widened ranges), and the heap holds
 *     only the bytes of the widened ranges, about one line each. When one widened range is longer than {@link #LINE_MAX}, the
 *     total widened bytes exceed 32 MiB, there are over 2^20 fragments, or the delta is malformed, no alignment is possible and
 *     {@code null} is returned so that the caller can fall back to another way of storing the revision.
 */
final class LineAlign {
    /** Upper bound of one widened range (the length of one line). */
    static final int LINE_MAX = 1 << 20;
    /** Upper bound of the sum of all widened ranges. */
    private static final long TOTAL_MAX = 32L << 20;
    private static final int FRAGS_MAX = 1 << 20;
    private static final byte NL = '\n';

    private LineAlign() {}

    /**
     * Aligns a delta to line boundaries.
     *
     * @return the aligned delta, or {@code null} if it cannot be aligned
     */
    static byte[] align(ChunkDelta.Basis basis, long baseLength, byte[] delta) throws IOException {
        int n = 0;
        long[] from = new long[16];
        long[] to = new long[16];
        int[] off = new int[16];
        int[] len = new int[16];
        ByteBuffer d = ByteBuffer.wrap(delta);
        while (d.remaining() > 0) {
            if (d.remaining() < 12) {
                return null;
            }
            long f = d.getInt() & 0xffffffffL;
            long t = d.getInt() & 0xffffffffL;
            int l = d.getInt();
            if (l < 0 || l > d.remaining() || t < f || t > baseLength || (n > 0 && f < to[n - 1])) {
                return null;
            }
            if (n == FRAGS_MAX) {
                return null;
            }
            if (n == from.length) {
                from = Arrays.copyOf(from, n * 2);
                to = Arrays.copyOf(to, n * 2);
                off = Arrays.copyOf(off, n * 2);
                len = Arrays.copyOf(len, n * 2);
            }
            from[n] = f;
            to[n] = t;
            off[n] = d.position();
            len[n] = l;
            n++;
            d.position(d.position() + l);
        }
        if (n == 0) {
            return delta;
        }
        long[] ls = new long[n];
        long[] le = new long[n];
        scan(basis, baseLength, n, from, to, delta, off, len, ls, le);

        // groups to merge: a fragment whose line start lies before the widened end of the previous one joins its group
        long[] cutStart = new long[3 * n + 3];
        long[] cutEnd = new long[3 * n + 3];
        int cuts = 0;
        int i = 0;
        long total = 0;
        int[] groupEnd = new int[n];
        while (i < n) {
            int j = i;
            cutStart[cuts] = ls[i];
            cutEnd[cuts++] = from[i];
            while (j + 1 < n && ls[j + 1] < le[j]) {
                cutStart[cuts] = to[j];
                cutEnd[cuts++] = from[j + 1];
                j++;
            }
            cutStart[cuts] = to[j];
            cutEnd[cuts++] = le[j];
            groupEnd[i] = j;
            i = j + 1;
        }
        for (int c = 0; c < cuts; c++) {
            long size = cutEnd[c] - cutStart[c];
            total += size;
            if (size > LINE_MAX || total > TOTAL_MAX) {
                return null;
            }
        }
        byte[][] bytes = new byte[cuts][];
        capture(basis, cuts, cutStart, cutEnd, bytes);

        ByteArrayOutputStream out = new ByteArrayOutputStream(delta.length + 1024);
        int c = 0;
        i = 0;
        while (i < n) {
            int j = groupEnd[i];
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            data.write(bytes[c++]);
            for (int k = i; k <= j; k++) {
                data.write(delta, off[k], len[k]);
                data.write(bytes[c++]);
            }
            byte[] hdr = ByteBuffer.allocate(12).putInt((int) ls[i]).putInt((int) le[j]).putInt(data.size()).array();
            out.write(hdr);
            data.writeTo(out);
            i = j + 1;
        }
        return out.toByteArray();
    }

    /** Streams the base once and finds, for each fragment, the line start ({@code ls}) and the widened end ({@code le}). */
    private static void scan(ChunkDelta.Basis basis, long baseLength, int n, long[] from, long[] to, byte[] delta,
            int[] off, int[] len, long[] ls, long[] le) throws IOException {
        class Scanner extends OutputStream {
            long pos;
            long lastNlEnd;
            int prev = -1;
            int nextFrom;
            int nextTo;
            final int[] pending = new int[n];
            int pendingCount;

            @Override
            public void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int o, int count) throws IOException {
                for (int x = o; x < o + count; x++) {
                    events();
                    if (b[x] == NL) {
                        for (int k = 0; k < pendingCount; k++) {
                            le[pending[k]] = pos + 1;
                        }
                        pendingCount = 0;
                        lastNlEnd = pos + 1;
                    }
                    prev = b[x];
                    pos++;
                }
            }

            /** Handles the start and end events of fragments at the current position ({@code pos}, before the unread byte). */
            void events() {
                while (true) {
                    if (nextFrom < n && from[nextFrom] == pos) {
                        ls[nextFrom++] = lastNlEnd;
                    } else if (nextTo < nextFrom && to[nextTo] == pos) {
                        endEvent();
                    } else {
                        return;
                    }
                }
            }

            void endEvent() {
                int k = nextTo++;
                boolean boundary = to[k] == 0 || prev == NL;
                boolean dataEndsNl = len[k] == 0 || delta[off[k] + len[k] - 1] == NL;
                if (to[k] < baseLength && (!boundary || !dataEndsNl)) {
                    pending[pendingCount++] = k;
                } else {
                    le[k] = to[k];
                }
            }

            void finish() {
                events();
                for (int k = 0; k < pendingCount; k++) {
                    le[pending[k]] = baseLength;
                }
                pendingCount = 0;
            }
        }
        Scanner s = new Scanner();
        basis.stream(s);
        s.finish();
    }

    /** Streams the base once and captures the bytes of the non-overlapping ranges {@code [start, end)}. */
    private static void capture(ChunkDelta.Basis basis, int cuts, long[] start, long[] end, byte[][] out)
            throws IOException {
        for (int c = 0; c < cuts; c++) {
            out[c] = new byte[(int) (end[c] - start[c])];
        }
        basis.stream(new OutputStream() {
            long pos;
            int idx;

            @Override
            public void write(int b) {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int o, int count) {
                long stop = pos + count;
                while (idx < cuts && end[idx] <= pos) {
                    idx++;
                }
                int c = idx;
                while (c < cuts && start[c] < stop) {
                    long a = Math.max(start[c], pos);
                    long z = Math.min(end[c], stop);
                    if (z > a) {
                        System.arraycopy(b, (int) (o + a - pos), out[c], (int) (a - start[c]), (int) (z - a));
                    }
                    c++;
                }
                pos = stop;
            }
        });
    }
}
