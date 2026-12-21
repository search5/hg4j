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

/**
 * A framing checker that passes zstd input through <b>only up to the end of the first frame</b>.
 *
 * <p>It reads only the frame header and the block headers to find the last byte of the frame; the content is not decoded. At
 * the end it returns {@code -1}, so a decompressor stacked on top does not continue into a following frame.
 *
 * @apiNote A frame whose window size exceeds {@code 2^maxWindowLog} raises {@link CompressLimitException} before the bytes
 *     reach the decompressor. Input that ends inside the frame raises {@link EOFException}; a structural error (wrong magic,
 *     reserved bit set, reserved block type, block above 128 KiB) raises {@link IOException}. Not thread safe.
 * @implNote It is a small state machine: header, then block header, block body, an optional 4-byte content checksum, done. The
 *     bytes are passed through to the caller unchanged while being inspected. The window size is taken from the window
 *     descriptor, or from the content size for a single-segment frame. A dictionary id is skipped, never resolved. State is
 *     constant size; nothing is buffered beyond the 14-byte header and the 3-byte block header.
 */
public final class ZstdSingleFrameInput extends InputStream {
    private enum State { HEADER, BLOCK_HEADER, BLOCK_BODY, CHECKSUM, DONE }

    private final InputStream in;
    private final long maxWindow;
    private State state = State.HEADER;
    private final byte[] head = new byte[14];
    private int headHave;
    private int headNeed = 5;
    private final byte[] bh = new byte[3];
    private int bhHave;
    private long left;
    private boolean lastBlock;
    private boolean checksum;

    /**
     * Creates the checker.
     *
     * @param in the compressed input; closed by {@link #close()}
     * @param maxWindowLog the largest accepted window size, as a power of two
     */
    public ZstdSingleFrameInput(InputStream in, int maxWindowLog) {
        this.in = in;
        this.maxWindow = 1L << maxWindowLog;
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
        while (true) {
            switch (state) {
                case DONE -> {
                    return -1;
                }
                case HEADER -> {
                    int want = headNeed - headHave;
                    int n = take(b, off, Math.min(len, want));
                    for (int i = 0; i < n; i++) {
                        head[headHave++] = b[off + i];
                    }
                    if (headHave >= 5) {
                        headNeed = frameHeaderLength();
                    }
                    if (headHave == headNeed && headHave >= 5) {
                        finishHeader();
                        state = State.BLOCK_HEADER;
                        bhHave = 0;
                    }
                    return n;
                }
                case BLOCK_HEADER -> {
                    int n = take(b, off, Math.min(len, 3 - bhHave));
                    for (int i = 0; i < n; i++) {
                        bh[bhHave++] = b[off + i];
                    }
                    if (bhHave == 3) {
                        int v = (bh[0] & 0xff) | (bh[1] & 0xff) << 8 | (bh[2] & 0xff) << 16;
                        lastBlock = (v & 1) != 0;
                        int type = (v >> 1) & 3;
                        long size = v >> 3;
                        if (type == 3 || size > (128 << 10)) {
                            throw new IOException("bad zstd block");
                        }
                        left = type == 1 ? 1 : size;
                        state = left > 0 ? State.BLOCK_BODY : afterBlock();
                    }
                    return n;
                }
                case BLOCK_BODY -> {
                    int n = take(b, off, (int) Math.min(len, left));
                    left -= n;
                    if (left == 0) {
                        state = afterBlock();
                    }
                    return n;
                }
                case CHECKSUM -> {
                    int n = take(b, off, (int) Math.min(len, left));
                    left -= n;
                    if (left == 0) {
                        state = State.DONE;
                    }
                    return n;
                }
                default -> throw new IllegalStateException();
            }
        }
    }

    private State afterBlock() {
        if (!lastBlock) {
            bhHave = 0;
            return State.BLOCK_HEADER;
        }
        if (checksum) {
            left = 4;
            return State.CHECKSUM;
        }
        return State.DONE;
    }

    private int take(byte[] b, int off, int len) throws IOException {
        int n = in.read(b, off, len);
        if (n < 0) {
            throw new EOFException("zstd frame ended unexpectedly");
        }
        return n;
    }

    /** Determines the total header length from the first 5 bytes (4 magic bytes and 1 descriptor byte). */
    private int frameHeaderLength() throws IOException {
        if ((head[0] & 0xff) != 0x28 || (head[1] & 0xff) != 0xb5 || (head[2] & 0xff) != 0x2f || (head[3] & 0xff) != 0xfd) {
            throw new IOException("not a zstd frame");
        }
        int fhd = head[4] & 0xff;
        if ((fhd & 0x08) != 0) {
            throw new IOException("bad zstd frame header");
        }
        int fcsFlag = fhd >> 6;
        boolean single = (fhd & 0x20) != 0;
        int dict = switch (fhd & 3) {
            case 0 -> 0;
            case 1 -> 1;
            case 2 -> 2;
            default -> 4;
        };
        int fcs = switch (fcsFlag) {
            case 0 -> single ? 1 : 0;
            case 1 -> 2;
            case 2 -> 4;
            default -> 8;
        };
        return 5 + (single ? 0 : 1) + dict + fcs;
    }

    private void finishHeader() throws IOException {
        int fhd = head[4] & 0xff;
        checksum = (fhd & 0x04) != 0;
        boolean single = (fhd & 0x20) != 0;
        long window;
        int pos = 5;
        if (!single) {
            int wd = head[pos++] & 0xff;
            long base = 1L << (10 + (wd >> 3));
            window = base + (base >> 3) * (wd & 7);
        } else {
            window = 0;
        }
        int dict = switch (fhd & 3) {
            case 0 -> 0;
            case 1 -> 1;
            case 2 -> 2;
            default -> 4;
        };
        pos += dict;
        if (single) {
            int fcsFlag = fhd >> 6;
            int n = fcsFlag == 0 ? 1 : fcsFlag == 1 ? 2 : fcsFlag == 2 ? 4 : 8;
            long v = 0;
            for (int i = n - 1; i >= 0; i--) {
                v = (v << 8) | (head[pos + i] & 0xff);
            }
            if (n == 2) {
                v += 256;
            }
            window = v;
        }
        if (window > maxWindow || window < 0) {
            throw new CompressLimitException("zstd window is too large");
        }
    }

    @Override
    public void close() throws IOException {
        in.close();
    }
}
