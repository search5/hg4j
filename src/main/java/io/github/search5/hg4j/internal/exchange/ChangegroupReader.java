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
package io.github.search5.hg4j.internal.exchange;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/**
 * Streaming reader for changegroup versions 01 to 03.
 *
 * <p>The sections are the changelog, the manifest, and then the files. The reader delivers each section and its delta entries
 * to a {@link Visitor}; delta data is streamed and never collected.
 *
 * @apiNote Not thread safe. If the input ends before the final empty chunk, reading fails with
 *     {@link BundleException.Reason#TRUNCATED}. A chunk longer than the limits allows fails with
 *     {@link BundleException.Reason#LIMIT}. Version 04 and unknown versions are refused; the tree section of version 03 is
 *     accepted only when empty, so tree manifests are not supported.
 * @implNote Chunk lengths are checked as they are read and memory is never reserved for a declared length. The delta header is
 *     read before the chunk length is checked, so a stream that ended early reports truncation rather than a format error.
 *     After the visitor returns, unread delta data of the entry is skipped.
 */
public final class ChangegroupReader {
    /** Receives what is read: {@code segment} is called once per section, then {@code delta} once per entry of that section. */
    public interface Visitor {
        /** Called when a section starts. */
        void segment(Segment segment) throws IOException;

        /** Called for each entry; its data must be consumed (or left to be skipped) before returning. */
        void delta(DeltaEntry entry) throws IOException;

        /** Called once after the manifest section (and the tree section for version 03) and before the file sections. */
        default void files() throws IOException {}
    }

    private final InputStream in;
    private final int version;
    private final ExchangeLimits limits;
    private final int headerLength;

    /**
     * Creates a reader.
     *
     * @param in the changegroup bytes, already unframed
     * @param version the changegroup version, 1 to 3
     * @param limits the read limits
     * @throws IllegalArgumentException if the version is not 1, 2 or 3
     */
    public ChangegroupReader(InputStream in, int version, ExchangeLimits limits) {
        if (version < 1 || version > 3) {
            throw new IllegalArgumentException("changegroup version " + version);
        }
        this.in = in;
        this.version = version;
        this.limits = limits;
        this.headerLength = version == 1 ? 80 : version == 2 ? 100 : 102;
    }

    /**
     * Parses a version string ("01", "02" or "03").
     *
     * @throws BundleException with reason {@code FORMAT} for version 04 and unknown versions
     */
    public static int parseVersion(String version) throws BundleException {
        return switch (version) {
            case "01" -> 1;
            case "02" -> 2;
            case "03" -> 3;
            default -> throw new BundleException(BundleException.Reason.FORMAT, "unknown changegroup version");
        };
    }

    /**
     * Reads the whole changegroup.
     *
     * @param visitor receives the sections and entries
     * @throws IOException on a format violation, a limit violation, truncated input, or an error from the visitor
     */
    public void read(Visitor visitor) throws IOException {
        visitor.segment(new Segment(Segment.Kind.CHANGELOG, new byte[0]));
        group(visitor);
        visitor.segment(new Segment(Segment.Kind.MANIFEST, new byte[0]));
        group(visitor);
        if (version == 3) {
            long len = chunkLength();
            if (len != 0) {
                throw new BundleException(BundleException.Reason.FORMAT, "treemanifest is not supported");
            }
        }
        visitor.files();
        while (true) {
            long len = chunkLength();
            if (len == 0) {
                return;
            }
            if (len - 4 > limits.maxNameChunk()) {
                throw new BundleException(BundleException.Reason.LIMIT, "file name chunk is too long");
            }
            byte[] name = readExactly((int) (len - 4));
            visitor.segment(new Segment(Segment.Kind.FILE, name));
            group(visitor);
        }
    }

    /** Reads a chunk length (it counts its own 4 bytes); 0 is the empty chunk, other invalid values are refused. */
    private long chunkLength() throws IOException {
        int v = readInt();
        if (v == 0) {
            return 0;
        }
        if (v <= 4) { // negative values and 1 to 4 are format errors
            throw new BundleException(BundleException.Reason.FORMAT, "invalid chunk length " + v);
        }
        return v;
    }

    private void group(Visitor visitor) throws IOException {
        byte[] prev = null;
        while (true) {
            long len = chunkLength();
            if (len == 0) {
                return;
            }
            long body = len - 4;
            byte[] h = readExactly(headerLength); // read first even for a short chunk: a stream that ended is reported as truncated
            if (body < headerLength) {
                throw new BundleException(BundleException.Reason.FORMAT, "short delta header");
            }
            byte[] node = Arrays.copyOfRange(h, 0, 20);
            byte[] p1 = Arrays.copyOfRange(h, 20, 40);
            byte[] p2 = Arrays.copyOfRange(h, 40, 60);
            byte[] base;
            byte[] link;
            if (version == 1) {
                link = Arrays.copyOfRange(h, 60, 80);
                base = prev != null ? prev : p1;
            } else {
                base = Arrays.copyOfRange(h, 60, 80);
                link = Arrays.copyOfRange(h, 80, 100);
            }
            int flags = version == 3 ? ((h[100] & 0xff) << 8) | (h[101] & 0xff) : 0;
            long dataLen = body - headerLength;
            if (dataLen > limits.maxRevision()) {
                throw new BundleException(BundleException.Reason.LIMIT, "revision exceeds the size limit");
            }
            Limited data = new Limited(in, dataLen);
            DeltaEntry entry = new DeltaEntry(node, p1, p2, base, link, flags, dataLen, data);
            visitor.delta(entry);
            entry.skipData();
            prev = node;
        }
    }

    private int readInt() throws IOException {
        byte[] b = readExactly(4);
        return ((b[0] & 0xff) << 24) | ((b[1] & 0xff) << 16) | ((b[2] & 0xff) << 8) | (b[3] & 0xff);
    }

    private byte[] readExactly(int n) throws IOException {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r;
            try {
                r = in.read(b, off, n - off);
            } catch (IOException e) {
                throw truncation(e, off, n);
            }
            if (r < 0) {
                throw truncated(off, n);
            }
            off += r;
        }
        return b;
    }

    private static BundleException truncated(long got, long expected) {
        return new BundleException(BundleException.Reason.TRUNCATED,
                "stream ended unexpectedly (got " + got + " bytes, expected " + expected + ")");
    }

    /** Turns a compressed stream that ended early into a truncation error carrying the byte counts; other errors pass through. */
    private static IOException truncation(IOException e, long got, long expected) {
        boolean cut = e instanceof EOFException
                || e instanceof BundleException be && be.reason() == BundleException.Reason.TRUNCATED;
        return cut ? truncated(got, expected) : e;
    }

    /** Stream that exposes only the delta data of one chunk; input ending before the chunk is complete is truncation. */
    private static final class Limited extends InputStream {
        private final InputStream in;
        private final long length;
        private long left;

        Limited(InputStream in, long length) {
            this.in = in;
            this.length = length;
            this.left = length;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (left == 0) {
                return -1;
            }
            int n;
            try {
                n = in.read(b, off, (int) Math.min(len, left));
            } catch (IOException e) {
                throw truncation(e, length - left, length);
            }
            if (n < 0) {
                throw truncated(length - left, length);
            }
            left -= n;
            return n;
        }

        @Override
        public int available() {
            return (int) Math.min(left, Integer.MAX_VALUE);
        }
    }
}
