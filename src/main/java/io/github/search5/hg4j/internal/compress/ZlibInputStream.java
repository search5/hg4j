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
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Decompresses <b>one</b> zlib stream (RFC 1950) while streaming.
 *
 * <p>When the stream ends, no more input is read and {@code -1} is returned, even if another stream follows.
 *
 * @apiNote Input that ends before the stream is complete raises {@link EOFException}; corrupt data, or a stream that needs a
 *     preset dictionary, raises {@link IOException}. Closing releases the native inflater and closes the underlying input. Not
 *     thread safe.
 * @implNote The buffer has a fixed size of 8 KiB, so heap use does not grow with the decompressed size.
 */
public final class ZlibInputStream extends InputStream {
    private final InputStream in;
    private final Inflater inflater = new Inflater();
    private final byte[] buf = new byte[8192];
    private boolean ended;
    private boolean closed;

    /**
     * Creates the stream.
     *
     * @param in the compressed input; closed by {@link #close()}
     */
    public ZlibInputStream(InputStream in) {
        this.in = in;
    }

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
        if (ended) {
            return -1;
        }
        try {
            while (true) {
                int n = inflater.inflate(b, off, len);
                if (n > 0) {
                    return n;
                }
                if (inflater.finished()) {
                    ended = true;
                    return -1;
                }
                if (inflater.needsDictionary()) {
                    throw new IOException("zlib stream needs a preset dictionary");
                }
                if (inflater.needsInput()) {
                    int r = in.read(buf, 0, buf.length);
                    if (r < 0) {
                        throw new EOFException("zlib stream ended unexpectedly");
                    }
                    inflater.setInput(buf, 0, r);
                }
            }
        } catch (DataFormatException e) {
            throw new IOException("zlib data is corrupt: " + e.getMessage(), e);
        }
    }

    @Override
    public void close() throws IOException {
        if (!closed) {
            closed = true;
            inflater.end();
            in.close();
        }
    }
}
