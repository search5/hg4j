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
package io.github.search5.hg4j.internal.ssh;

import java.io.IOException;
import java.io.InputStream;

/**
 * Body of a two-step request: chunks of {@code <length>\n<bytes>} followed by a final {@code 0\n}. Lengths are pure decimal and
 * a length line is at most 1 KiB. Data is streamed without allocating the declared chunk size. A malformed length line, or
 * input that ends before the {@code 0\n} marker, raises {@link SshWire.Violation}. Not thread-safe.
 */
final class ChunkedBody extends InputStream {
    private final SshWire wire;
    private long left;
    private boolean finished;
    /** Set when reading the connection stream failed with an I/O error, to tell it from a server-side failure. */
    boolean streamFailed;

    ChunkedBody(SshWire wire) {
        this.wire = wire;
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        int n = read(one, 0, 1);
        return n < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        try {
            return readChunk(b, off, len);
        } catch (SshWire.Violation v) {
            throw v;
        } catch (IOException e) {
            streamFailed = true;
            throw e;
        }
    }

    private int readChunk(byte[] b, int off, int len) throws IOException {
        if (len == 0) {
            return 0;
        }
        while (left == 0) {
            if (finished) {
                return -1;
            }
            SshWire.Line line = wire.readLine(1024);
            if (line == null || line.overflow()) {
                throw new SshWire.Violation("bad chunk length line");
            }
            left = SshWire.decimal(line.bytes(), 0, line.bytes().length);
            if (left == 0) {
                finished = true;
                return -1;
            }
        }
        int n = wire.in().read(b, off, (int) Math.min(len, left));
        if (n < 0) {
            throw new SshWire.Violation("input ended inside a chunk");
        }
        left -= n;
        return n;
    }

    /** Reads and discards everything up to the end marker, so the stream is positioned after the body. */
    void drain() throws IOException {
        byte[] buf = new byte[65536];
        while (read(buf, 0, buf.length) >= 0) {
            // discard
        }
    }
}
