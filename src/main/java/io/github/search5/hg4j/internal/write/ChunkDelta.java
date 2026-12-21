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
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds, as a stream, the delta of a large text whose positions have shifted because of insertions or deletions. Unlike
 * {@link StreamDelta}, which compares bytes at equal positions, this class cuts both texts into content-defined chunks (about
 * 20 KiB on average) and matches the chunks of the base and of the new text by fingerprint.
 *
 * <p>The texts are read three times: (1) the base is streamed and the chunk fingerprints are collected; (2) the new text is
 * streamed and each chunk is matched to a base chunk with the same fingerprint that does not go backwards in base order, and the
 * bytes of unmatched chunks are collected; (3) when a differing range is small, the base is streamed again to trim the common
 * bytes at the start and end of that range.
 *
 * @implNote The heap holds a small table proportional to the number of chunks (about 40 bytes per chunk) and the new bytes of
 *     the differing ranges (up to {@link #LIMIT}); it does not grow with the text size. Chunk boundaries come from a gear
 *     rolling hash (minimum chunk 4 KiB, maximum 128 KiB, 14 bits of the hash zero). A fingerprint is the first 128 bits of
 *     SHA-256 and equal fingerprints (with equal length) are taken to mean equal bytes. The delta is abandoned with
 *     {@link StreamDelta.TooLarge} when it exceeds the limit.
 */
final class ChunkDelta {
    /** Upper bound of the delta size in bytes. */
    static final int LIMIT = StreamDelta.LIMIT;
    private static final int MIN_CHUNK = 4 << 10;
    private static final int MAX_CHUNK = 128 << 10;
    private static final int BITS = 14;
    /** Largest differing range (on each side) for which common leading and trailing bytes are trimmed. */
    private static final int TRIM_MAX = 1 << 20;
    private static final long[] GEAR = new long[256];

    static {
        long x = 0x2545F4914F6CDD1DL;
        for (int i = 0; i < 256; i++) {
            x ^= x << 13;
            x ^= x >>> 7;
            x ^= x << 17;
            GEAR[i] = x;
        }
    }

    /** Streams the base text into a sink, from the first byte to the last. */
    interface Basis {
        void stream(OutputStream sink) throws IOException;
    }

    /** Opens the new text from its start. */
    interface Fresh {
        InputStream open() throws IOException;
    }

    private record Digest(long h1, long h2) {}

    /** Receiver called when a chunk ends. */
    private interface Chunks {
        void chunk(long start, byte[] buf, int len, Digest d) throws IOException;
    }

    /** Output that cuts what is written into content-defined chunks. */
    private static final class Cutter extends OutputStream {
        private final Chunks sink;
        private final byte[] cur = new byte[MAX_CHUNK];
        private final MessageDigest md;
        private int len;
        private long h;
        private long pos;

        Cutter(Chunks sink) {
            this.sink = sink;
            try {
                this.md = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int n) throws IOException {
            for (int i = off; i < off + n; i++) {
                byte c = b[i];
                cur[len++] = c;
                h = (h << 1) + GEAR[c & 0xff];
                if (len == MAX_CHUNK || len >= MIN_CHUNK && (h >>> (64 - BITS)) == 0) {
                    cut();
                }
            }
        }

        private void cut() throws IOException {
            md.update(cur, 0, len);
            byte[] d = md.digest();
            ByteBuffer bb = ByteBuffer.wrap(d);
            sink.chunk(pos, cur, len, new Digest(bb.getLong(), bb.getLong()));
            pos += len;
            len = 0;
        }

        /** Emits the remaining bytes as the last chunk. */
        void finish() throws IOException {
            if (len > 0) {
                cut();
            }
        }
    }

    /** Table of base chunks (start, length) and the chunk numbers per fingerprint. */
    private static final class BaseTable implements Chunks {
        long[] start = new long[1024];
        int[] length = new int[1024];
        int count;
        final Map<Digest, int[]> byDigest = new HashMap<>();

        @Override
        public void chunk(long at, byte[] buf, int len, Digest d) {
            if (count == start.length) {
                start = Arrays.copyOf(start, count * 2);
                length = Arrays.copyOf(length, count * 2);
            }
            start[count] = at;
            length[count] = len;
            byDigest.merge(d, new int[] {count}, (old, one) -> {
                int[] n = Arrays.copyOf(old, old.length + 1);
                n[old.length] = one[0];
                return n;
            });
            count++;
        }

        long end(int i) {
            return start[i] + length[i];
        }

        /** Returns the first chunk with the fingerprint whose number is at least {@code from}, or -1. */
        int find(Digest d, int from) {
            int[] list = byDigest.get(d);
            if (list == null) {
                return -1;
            }
            int lo = 0;
            int hi = list.length;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (list[mid] < from) {
                    lo = mid + 1;
                } else {
                    hi = mid;
                }
            }
            return lo < list.length ? list[lo] : -1;
        }
    }

    /** A fragment that replaces the base range [from, to) with new bytes. */
    private static final class Frag {
        long from;
        long to;
        byte[] data;
        byte[] baseBytes;

        Frag(long from, long to, byte[] data) {
            this.from = from;
            this.to = to;
            this.data = data;
        }
    }

    /** Matches the new text to the base chunk by chunk and collects the fragments. */
    private static final class Matcher implements Chunks {
        final BaseTable table;
        final List<Frag> frags = new ArrayList<>();
        final ByteArrayOutputStream gap = new ByteArrayOutputStream();
        long gapFrom;
        int next;
        long bytes;

        Matcher(BaseTable table) {
            this.table = table;
        }

        @Override
        public void chunk(long at, byte[] buf, int len, Digest d) throws IOException {
            int j = table.find(d, next);
            if (j < 0 || table.length[j] != len) {
                gap.write(buf, 0, len);
                if (bytes + gap.size() > LIMIT) {
                    throw new StreamDelta.TooLarge();
                }
                return;
            }
            flush(table.start[j]);
            gapFrom = table.end(j);
            next = j + 1;
        }

        /** Emits the differing bytes collected so far as a fragment that replaces the base from {@code gapFrom} to {@code gapTo}. */
        void flush(long gapTo) throws IOException {
            if (gap.size() > 0 || gapTo > gapFrom) {
                bytes += gap.size();
                if (bytes > LIMIT) {
                    throw new StreamDelta.TooLarge();
                }
                frags.add(new Frag(gapFrom, gapTo, gap.toByteArray()));
                gap.reset();
            }
        }
    }

    private ChunkDelta() {}

    /**
     * Builds the delta from the base to the new text.
     *
     * @param basis streams the base text
     * @param baseLength length of the base text in bytes
     * @param fresh opens the new text
     * @return delta bytes that turn the base into the new text
     * @throws StreamDelta.TooLarge if the delta exceeds {@link #LIMIT}
     * @throws IOException if reading a text fails
     */
    static byte[] make(Basis basis, long baseLength, Fresh fresh) throws IOException {
        BaseTable table = new BaseTable();
        Cutter bc = new Cutter(table);
        basis.stream(bc);
        bc.finish();
        Matcher m = new Matcher(table);
        Cutter nc = new Cutter(m);
        try (InputStream in = fresh.open()) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                nc.write(buf, 0, n);
            }
        }
        nc.finish();
        m.flush(baseLength);
        trim(basis, m.frags);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Frag f : m.frags) {
            if (f.to == f.from && f.data.length == 0) {
                continue;
            }
            ByteBuffer h = ByteBuffer.allocate(12);
            h.putInt((int) f.from).putInt((int) f.to).putInt(f.data.length);
            out.write(h.array());
            out.write(f.data);
        }
        return out.toByteArray();
    }

    /** When a differing range is small, streams the base again and removes the common leading and trailing bytes from the fragment. */
    private static void trim(Basis basis, List<Frag> frags) throws IOException {
        List<Frag> work = new ArrayList<>();
        for (Frag f : frags) {
            if (f.to > f.from && f.data.length > 0 && f.to - f.from <= TRIM_MAX && f.data.length <= TRIM_MAX) {
                f.baseBytes = new byte[(int) (f.to - f.from)];
                work.add(f);
            }
        }
        if (work.isEmpty()) {
            return;
        }
        basis.stream(new OutputStream() {
            private long pos;
            private int idx;

            @Override
            public void write(int b) {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int n) {
                long end = pos + n;
                while (idx < work.size() && work.get(idx).from < end) {
                    Frag f = work.get(idx);
                    long a = Math.max(f.from, pos);
                    long z = Math.min(f.to, end);
                    if (z > a) {
                        System.arraycopy(b, (int) (off + a - pos), f.baseBytes, (int) (a - f.from), (int) (z - a));
                    }
                    if (f.to <= end) {
                        idx++;
                    } else {
                        break;
                    }
                }
                pos = end;
            }
        });
        for (Frag f : work) {
            int max = Math.min(f.baseBytes.length, f.data.length);
            int p = 0;
            while (p < max && f.baseBytes[p] == f.data[p]) {
                p++;
            }
            int s = 0;
            while (s < max - p && f.baseBytes[f.baseBytes.length - 1 - s] == f.data[f.data.length - 1 - s]) {
                s++;
            }
            if (p > 0 || s > 0) {
                f.data = Arrays.copyOfRange(f.data, p, f.data.length - s);
                f.from += p;
                f.to -= s;
            }
            f.baseBytes = null;
        }
    }
}
