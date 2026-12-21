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

import io.github.search5.hg4j.internal.common.Chunks;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.compress.ZstdCodec;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.zip.InflaterInputStream;

/**
 * Opens one stored revlog chunk as a decompressed input stream.
 *
 * <p>The first byte of a chunk selects the encoding: {@code 'x'} is zlib, {@code '('} is zstd, {@code 'u'} is stored
 * uncompressed behind the marker byte, and a leading zero byte means the chunk is stored as is (the zero byte is part of
 * the data). Any other first byte is corrupt.
 *
 * @implNote Chunks up to {@code SMALL} bytes are read with one positional read and decoded from memory; larger chunks are
 *     streamed from the file in 32 KiB steps so the stored bytes never sit in memory as a whole.
 */
final class ChunkStreams {
    private ChunkStreams() {}

    /** Reads the channel range {@code [pos, pos+len)} with positional reads; a range past the end of the file raises {@link EOFException}. */
    private static final class Region extends InputStream {
        private final FileChannel ch;
        private long pos;
        private long left;
        private final ByteBuffer buf = ByteBuffer.allocate(1 << 15).limit(0);
        /** I/O failure while reading the file, kept to tell it apart from a decompression failure. */
        private IOException failure;

        Region(FileChannel ch, long pos, long len) {
            this.ch = ch;
            this.pos = pos;
            this.left = len;
        }

        private boolean fill() throws IOException {
            if (left <= 0) {
                return false;
            }
            buf.clear();
            buf.limit((int) Math.min(buf.capacity(), left));
            int n;
            try {
                n = ch.read(buf, pos);
                if (n <= 0) {
                    throw new EOFException("revlog data is shorter than the index says");
                }
            } catch (IOException e) {
                failure = e;
                throw e;
            }
            buf.flip();
            pos += n;
            left -= n;
            return true;
        }

        @Override
        public int read() throws IOException {
            if (!buf.hasRemaining() && !fill()) {
                return -1;
            }
            return buf.get() & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            if (!buf.hasRemaining() && !fill()) {
                return -1;
            }
            int n = Math.min(len, buf.remaining());
            buf.get(b, off, n);
            return n;
        }
    }

    /** Maps a decompression failure to {@code CORRUPT}; a failure of the underlying file read is passed on unchanged. */
    private static final class Decoded extends FilterInputStream {
        private final Region source;

        Decoded(InputStream in, Region source) {
            super(in);
            this.source = source;
        }

        @Override
        public int read() throws IOException {
            try {
                return in.read();
            } catch (IOException e) {
                throw translate(e);
            }
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            try {
                return in.read(b, off, len);
            } catch (IOException e) {
                throw translate(e);
            }
        }

        private IOException translate(IOException e) {
            if (source != null && source.failure != null) {
                return source.failure;
            }
            return new RepoFormatException(HgErrorKind.CORRUPT, "compressed revlog data is damaged", e);
        }
    }

    private static RepoFormatException unknownType(int first) {
        return new RepoFormatException(HgErrorKind.CORRUPT, "unknown compression type 0x" + Integer.toHexString(first & 0xff));
    }

    /**
     * Opens a stored chunk and returns its decompressed content.
     *
     * @param ch channel of the file that holds the chunk, or {@code null} if that file does not exist
     * @param pos byte offset of the chunk in the file
     * @param storedLength stored length of the chunk in bytes; zero yields an empty stream without touching the file
     * @return the decompressed content; the caller closes it
     * @throws RepoFormatException {@code CORRUPT} for an unknown first byte or a damaged compressed stream (the latter may
     *     surface while reading the returned stream)
     * @throws EOFException if the file is missing or shorter than the index says
     * @throws IOException on a file read failure
     */
    static InputStream open(FileChannel ch, long pos, int storedLength) throws IOException {
        if (storedLength == 0) {
            return InputStream.nullInputStream();
        }
        if (ch == null) {
            throw new EOFException("revlog data file is missing");
        }
        if (storedLength <= SMALL) {
            return openSmall(ch, pos, storedLength);
        }
        Region region = new Region(ch, pos, storedLength);
        PushbackInputStream in = new PushbackInputStream(region, 1);
        int first = in.read();
        switch (first) {
            case 'x':
                in.unread(first);
                return new Decoded(new InflaterInputStream(in), region);
            case '(':
                in.unread(first);
                return new Decoded(ZstdCodec.DEFAULT.decompress(in, Chunks.MAX_ZSTD_WINDOW_LOG), region);
            case 'u':
                return in;
            case 0:
                in.unread(first);
                return in;
            default:
                throw unknownType(first);
        }
    }

    /** Stored chunks up to this size are read in one call, which saves streams and read calls; larger ones are streamed. */
    private static final int SMALL = 1 << 20;

    private static InputStream openSmall(FileChannel ch, long pos, int len) throws IOException {
        byte[] raw = new byte[len];
        ByteBuffer b = ByteBuffer.wrap(raw);
        long at = pos;
        while (b.hasRemaining()) {
            int n = ch.read(b, at);
            if (n <= 0) {
                throw new EOFException("revlog data is shorter than the index says");
            }
            at += n;
        }
        switch (raw[0]) {
            case 'x':
                return new Decoded(new InflaterInputStream(new java.io.ByteArrayInputStream(raw)), null);
            case '(':
                // single-shot decode when the frame header announces a small size; otherwise fall back to the stream decoder
                byte[] one = ZstdCodec.DEFAULT.decompressSmall(raw, SMALL * 4);
                if (one != null) {
                    return new java.io.ByteArrayInputStream(one);
                }
                return new Decoded(ZstdCodec.DEFAULT.decompress(new java.io.ByteArrayInputStream(raw), Chunks.MAX_ZSTD_WINDOW_LOG), null);
            case 'u':
                return new java.io.ByteArrayInputStream(raw, 1, len - 1);
            case 0:
                return new java.io.ByteArrayInputStream(raw);
            default:
                throw unknownType(raw[0]);
        }
    }

}
