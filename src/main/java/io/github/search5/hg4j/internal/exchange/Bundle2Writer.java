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

import io.github.search5.hg4j.internal.compress.Bzip2OutputStream;
import io.github.search5.hg4j.internal.compress.ZstdCodec;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

/**
 * Streaming writer for bundle2.
 *
 * <p>Parts are written as they are produced; the format does not need a part length up front, so nothing is collected whole.
 * Part ids are assigned from 0 in order. A parameter value longer than 255 bytes is cut; a key longer than 255 bytes is
 * refused.
 *
 * <p>A failed write is never finished as if it had succeeded: {@link #fail} sends {@code error:abort} as an interrupting part
 * when a part is open, or as a normal part between parts, and closing without calling {@link #finish} writes neither the
 * payload end nor the bundle end marker.
 *
 * @apiNote Not thread safe. One part can be open at a time. The writer closes the underlying stream when it is closed.
 * @implNote Only {@link #finish} writes the end marker, so cleanup code that merely closes the writer cannot make an aborted
 *     bundle look complete. For gzip the {@link Deflater} is passed in explicitly, so it is not released when the stream is
 *     closed and is ended separately. Payload is framed in chunks of 32 KiB.
 */
public final class Bundle2Writer implements Closeable {
    /** Stream compression. */
    public enum Compression {
        /** No compression. */
        NONE("UN"),
        /** Deflate (gzip). */
        GZIP("GZ"),
        /** Bzip2. */
        BZIP2("BZ"),
        /** Zstandard. */
        ZSTD("ZS");

        private final String streamName;

        Compression(String streamName) {
            this.streamName = streamName;
        }

        /** Returns the value of the {@code Compression} stream parameter. */
        public String streamName() {
            return streamName;
        }
    }

    private static final int CHUNK = 32 * 1024;

    private final OutputStream base;
    private final OutputStream body;
    private final Compression compression;
    /** The gzip compressor; one passed in explicitly is not released by closing the stream, so it is ended separately. */
    private final @org.jspecify.annotations.Nullable Deflater deflater;
    private long nextId;
    private PartOut open;
    private boolean finished;
    private boolean failed;

    private Bundle2Writer(OutputStream base, OutputStream body, Compression compression,
            @org.jspecify.annotations.Nullable Deflater deflater) {
        this.deflater = deflater;
        this.base = base;
        this.body = body;
        this.compression = compression;
    }

    /**
     * Writes the header ({@code HG20} and the stream parameters) and starts compression.
     *
     * @param out the destination
     * @param compression the stream compression
     * @return a new writer
     * @throws IOException if writing fails
     */
    public static Bundle2Writer create(OutputStream out, Compression compression) throws IOException {
        byte[] params = compression == Compression.NONE ? new byte[0]
                : ("Compression=" + compression.streamName()).getBytes(StandardCharsets.ISO_8859_1);
        out.write("HG20".getBytes(StandardCharsets.ISO_8859_1));
        writeInt(out, params.length);
        out.write(params);
        OutputStream shield = new FilterOutputStream(out) {
            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                out.write(b, off, len);
            }

            @Override
            public void close() throws IOException {
                out.flush();
            }
        };
        Deflater deflater = compression == Compression.GZIP ? new Deflater(Deflater.DEFAULT_COMPRESSION) : null;
        OutputStream body = switch (compression) {
            case NONE -> out;
            case GZIP -> new DeflaterOutputStream(shield, java.util.Objects.requireNonNull(deflater), 1 << 15, true);
            case BZIP2 -> new Bzip2OutputStream(shield, 9);
            case ZSTD -> ZstdCodec.DEFAULT.compressStream(shield, 3);
        };
        return new Bundle2Writer(out, body, compression, deflater);
    }

    private static void writeInt(OutputStream o, long v) throws IOException {
        o.write((int) (v >>> 24));
        o.write((int) (v >>> 16));
        o.write((int) (v >>> 8));
        o.write((int) v);
    }

    /** Cuts a value longer than 255 bytes, backing up to a UTF-8 character boundary so a character is never split. */
    private static byte[] cut(byte[] v) {
        if (v.length <= 255) {
            return v;
        }
        int end = 255;
        // A continuation byte (10xxxxxx) at the cut point means mid-character: back up to the lead byte (at most 4 bytes per character).
        int back = 0;
        while (back < 3 && end > 0 && (v[end] & 0xC0) == 0x80) {
            end--;
            back++;
        }
        if (back > 0 && (v[end] & 0xC0) == 0x80) {
            end = 255; // not UTF-8 (no boundary found): cut at the byte
        }
        return Arrays.copyOf(v, end);
    }

    private byte[] header(String type, long id, List<PartParam> params) {
        byte[] name = type.getBytes(StandardCharsets.ISO_8859_1);
        if (name.length > 255) {
            throw new IllegalArgumentException("part type is too long");
        }
        ByteArrayOutputStream h = new ByteArrayOutputStream();
        h.write(name.length);
        h.writeBytes(name);
        h.writeBytes(new byte[] {(byte) (id >>> 24), (byte) (id >>> 16), (byte) (id >>> 8), (byte) id});
        long m = params.stream().filter(PartParam::mandatory).count();
        long a = params.size() - m;
        if (m > 255 || a > 255) {
            throw new IllegalArgumentException("too many part parameters");
        }
        h.write((int) m);
        h.write((int) a);
        List<PartParam> ordered = new ArrayList<>();
        params.stream().filter(PartParam::mandatory).forEach(ordered::add);
        params.stream().filter(p -> !p.mandatory()).forEach(ordered::add);
        for (PartParam p : ordered) {
            if (p.key().length > 255) {
                throw new IllegalArgumentException("part parameter key is too long");
            }
            h.write(p.key().length);
            h.write(cut(p.value()).length);
        }
        for (PartParam p : ordered) {
            h.writeBytes(p.key());
            h.writeBytes(cut(p.value()));
        }
        byte[] hb = h.toByteArray();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(new byte[] {(byte) (hb.length >>> 24), (byte) (hb.length >>> 16), (byte) (hb.length >>> 8),
                (byte) hb.length});
        o.writeBytes(hb);
        return o.toByteArray();
    }

    /**
     * Starts a part and returns the stream for its payload.
     *
     * @param type the part kind; an upper-case letter makes it mandatory
     * @param params the part parameters
     * @return the payload stream; closing it ends the part (writes the payload end marker)
     * @throws IOException if the bundle is already finished or failed
     * @throws IllegalStateException if another part is still open
     * @throws IllegalArgumentException if the kind or a parameter key is longer than 255 bytes, or there are more than 255
     *     parameters in a section
     */
    public OutputStream beginPart(String type, List<PartParam> params) throws IOException {
        if (finished || failed) {
            throw new IOException("bundle is finished");
        }
        if (open != null) {
            throw new IllegalStateException("a part is still open");
        }
        byte[] h = header(type, nextId++, params);
        body.write(h);
        open = new PartOut();
        return open;
    }

    /** Writes a complete part whose payload is already in memory. */
    public void writePart(String type, List<PartParam> params, byte[] payload) throws IOException {
        try (OutputStream o = beginPart(type, params)) {
            o.write(payload);
        }
    }

    /** Payload stream that frames its bytes in chunks. */
    private final class PartOut extends OutputStream {
        private final byte[] buf = new byte[CHUNK];
        private int n;
        private boolean closed;

        @Override
        public void write(int b) throws IOException {
            if (n == buf.length) {
                flushChunk();
            }
            buf[n++] = (byte) b;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            while (len > 0) {
                if (n == buf.length) {
                    flushChunk();
                }
                int k = Math.min(len, buf.length - n);
                System.arraycopy(b, off, buf, n, k);
                n += k;
                off += k;
                len -= k;
            }
        }

        void flushChunk() throws IOException {
            if (n > 0) {
                writeInt(body, n);
                body.write(buf, 0, n);
                n = 0;
            }
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            if (failed) {
                return;
            }
            flushChunk();
            writeInt(body, 0);
            open = null;
        }
    }

    /**
     * Tells the receiver that sending failed.
     *
     * <p>An {@code error:abort} part is written as an interruption when a part is open, otherwise as a normal part. Afterwards
     * no part end or bundle end marker is written; only the compression frame is closed. The message is cut to 255 bytes.
     *
     * @param message the message for the receiver
     * @param hint an optional hint, or an empty string
     * @throws IOException if writing fails
     */
    public void fail(String message, String hint) throws IOException {
        if (finished || failed) {
            return;
        }
        List<PartParam> ps = new ArrayList<>();
        ps.add(PartParam.mandatory("message", message));
        if (!hint.isEmpty()) {
            ps.add(PartParam.advisory("hint", hint));
        }
        // Matches the bytes Mercurial 7.2 sends: a lower-case error:abort name, and part id 0 when interrupting.
        byte[] h = header("error:abort", open != null ? 0 : nextId++, ps);
        if (open != null) {
            open.flushChunk();
            writeInt(body, 0xffffffffL);
            body.write(h);
            writeInt(body, 0); // end of the interrupting part's payload
            writeInt(body, 0); // end of the interrupted part's payload; like Mercurial, stop here without the bundle end marker
        } else {
            body.write(h);
            writeInt(body, 0);
        }
        failed = true;
        finishCompression();
    }

    /** Calls {@link #fail} because of {@code cause}; if reporting also fails (a broken connection), that exception is added to {@code cause} as suppressed so the cause stays visible. */
    public void failAfter(Throwable cause, String message) {
        try {
            fail(message, "");
        } catch (IOException | RuntimeException again) {
            if (again != cause) {
                cause.addSuppressed(again);
            }
        }
    }

    /**
     * Writes the bundle end marker and finishes compression; the underlying stream stays open.
     *
     * @throws IOException if writing fails
     * @throws IllegalStateException if a part is still open
     */
    public void finish() throws IOException {
        if (finished || failed) {
            return;
        }
        if (open != null) {
            throw new IllegalStateException("a part is still open");
        }
        writeInt(body, 0);
        finished = true;
        finishCompression();
    }

    private void finishCompression() throws IOException {
        if (compression == Compression.NONE) {
            body.flush();
        } else {
            try {
                body.close();
            } finally {
                if (deflater != null) {
                    deflater.end();
                }
            }
        }
    }

    /** Closes the underlying stream; if neither {@link #finish} nor {@link #fail} was called, the end marker is not written, so the bundle reads as truncated. */
    @Override
    public void close() throws IOException {
        try {
            if (!finished && !failed) {
                failed = true;
                try {
                    finishCompression();
                } catch (IOException ignored) {
                    // already on the abort path
                }
            }
        } finally {
            base.close();
        }
    }
}
