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

/**
 * Builds the delta of a large text as a stream. While the base text flows in through this {@link OutputStream}, the new text is
 * read at the same positions and compared byte by byte, and only the differing ranges are collected as fragments.
 *
 * @implNote Heap use is a fixed buffer plus the delta itself. Because the comparison is positional, text inserted in the middle
 *     shifts everything after it and makes the delta large, so the builder gives up with {@link TooLarge} once the delta exceeds
 *     {@link #LIMIT}. The delta format is a sequence of {@code (start, end, length)} 12-byte headers followed by the new bytes.
 *     Not thread safe.
 */
final class StreamDelta extends OutputStream {
    /** Upper bound of the delta size in bytes. */
    static final int LIMIT = 32 << 20;
    /** A run of this many equal bytes ends the current fragment (a fragment header costs 12 bytes). */
    private static final int GAP = 32;

    /** The delta exceeded {@link #LIMIT}. */
    static final class TooLarge extends IOException {
        private static final long serialVersionUID = 1L;

        TooLarge() {
            super("delta too large");
        }
    }

    private final InputStream newIn;
    private final ByteArrayOutputStream delta = new ByteArrayOutputStream();
    private final ByteArrayOutputStream frag = new ByteArrayOutputStream();
    private final ByteArrayOutputStream gap = new ByteArrayOutputStream();
    private boolean open;
    private long fragStart;
    private long basePos;
    private boolean newEof;
    private boolean forceEnd;

    StreamDelta(InputStream newIn) {
        this.newIn = newIn;
    }

    @Override
    public void write(int b) throws IOException {
        write(new byte[] {(byte) b}, 0, 1);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
        byte[] cmp = newEof ? new byte[0] : newIn.readNBytes(len);
        int n = cmp.length;
        for (int i = 0; i < n; i++) {
            long pos = basePos + i;
            if (b[off + i] == cmp[i]) {
                if (open) {
                    gap.write(b[off + i]);
                    if (gap.size() >= GAP) {
                        close(pos + 1 - gap.size());
                    }
                }
            } else {
                if (!open) {
                    open = true;
                    fragStart = pos;
                    frag.reset();
                } else {
                    gap.writeTo(frag);
                }
                gap.reset();
                frag.write(cmp[i]);
                if (frag.size() > LIMIT) {
                    throw new TooLarge();
                }
            }
        }
        if (n < len && !newEof) {
            // the new text ended first: the rest of the base is removed
            newEof = true;
            if (!open) {
                open = true;
                fragStart = basePos + n;
                frag.reset();
            } else {
                // pending equal bytes are the tail of the new text, so they go into the fragment (it replaces the base up to its end)
                gap.writeTo(frag);
                gap.reset();
            }
            forceEnd = true;
        }
        basePos += len;
    }

    private void close(long end) throws IOException {
        if (!open) {
            return;
        }
        ByteBuffer h = ByteBuffer.allocate(12);
        h.putInt((int) fragStart).putInt((int) end).putInt(frag.size());
        delta.write(h.array());
        frag.writeTo(delta);
        if (delta.size() > LIMIT) {
            throw new TooLarge();
        }
        open = false;
        frag.reset();
        gap.reset();
    }

    /**
     * Called after the whole base has flowed in: collects the rest of the new text (when it is longer than the base) and returns
     * the delta bytes.
     *
     * @throws TooLarge if the delta exceeds the limit
     */
    byte[] finish() throws IOException {
        if (!newEof) {
            byte[] rest = newIn.readNBytes(1 << 16);
            if (rest.length > 0) {
                if (!open) {
                    open = true;
                    fragStart = basePos;
                    frag.reset();
                } else {
                    gap.writeTo(frag);
                    gap.reset();
                }
                forceEnd = true;
                frag.write(rest);
                byte[] buf = new byte[1 << 16];
                int r;
                while ((r = newIn.read(buf)) > 0) {
                    frag.write(buf, 0, r);
                    if (frag.size() > LIMIT) {
                        throw new TooLarge();
                    }
                }
            }
        }
        close(forceEnd ? basePos : basePos - gap.size());
        return delta.toByteArray();
    }
}
