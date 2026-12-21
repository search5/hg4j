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
package io.github.search5.hg4j.internal.common;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Growable byte sink that keeps its data in a list of blocks.
 *
 * <p>Growing never copies what was already collected, and a range can be written to another stream without an
 * intermediate copy. Not thread-safe; the caller synchronizes writes.
 *
 * @implNote Intended for places such as hook output that hold several MiB per request: the peak heap stays close to the
 *     collected size. The first block is 256 bytes and each next block is as large as the data so far, capped at 64 KiB.
 */
public final class ByteBlocks {
    private static final int FIRST = 256;
    private static final int BLOCK = 64 * 1024;

    private final List<byte[]> blocks = new ArrayList<>();
    private int size;
    /** Free bytes left in the last block. */
    private int room;

    /**
     * Returns the size.
     *
     * @return the number of bytes collected so far
     */
    public int size() {
        return size;
    }

    /**
     * Appends one byte.
     *
     * @param b the low eight bits are written
     */
    public void write(int b) {
        write(new byte[] {(byte) b}, 0, 1);
    }

    /**
     * Appends a slice of an array.
     *
     * @param b source array
     * @param off first index to copy
     * @param len number of bytes to copy
     */
    public void write(byte[] b, int off, int len) {
        while (len > 0) {
            if (room == 0) {
                byte[] next = new byte[Math.max(FIRST, Math.min(size, BLOCK))];
                blocks.add(next);
                room = next.length;
            }
            byte[] last = blocks.get(blocks.size() - 1);
            int n = Math.min(len, room);
            System.arraycopy(b, off, last, last.length - room, n);
            room -= n;
            size += n;
            off += n;
            len -= n;
        }
    }

    /**
     * Returns the last byte.
     *
     * @return the last byte as an unsigned value, or -1 if nothing was written
     */
    public int last() {
        if (size == 0) {
            return -1;
        }
        byte[] b = blocks.get(blocks.size() - 1);
        return b[b.length - room - 1] & 0xff;
    }

    /**
     * Writes the bytes in {@code [from, to)} to {@code out} without copying them first.
     *
     * @param out destination
     * @param from first offset, inclusive
     * @param to end offset, exclusive; at most {@link #size()}
     * @throws IOException if {@code out} fails
     */
    public void writeTo(OutputStream out, int from, int to) throws IOException {
        int at = 0;
        for (byte[] b : blocks) {
            int end = Math.min(at + b.length, size);
            int lo = Math.max(from, at);
            int hi = Math.min(to, end);
            if (lo < hi) {
                out.write(b, lo - at, hi - lo);
            }
            at += b.length;
            if (at >= to) {
                break;
            }
        }
    }

    /**
     * Writes all collected bytes to {@code out}.
     *
     * @param out destination
     * @throws IOException if {@code out} fails
     */
    public void writeTo(OutputStream out) throws IOException {
        writeTo(out, 0, size);
    }

    /**
     * Returns a copy of the collected bytes.
     *
     * @return a new array of {@link #size()} bytes
     */
    public byte[] toByteArray() {
        byte[] all = new byte[size];
        int at = 0;
        for (byte[] b : blocks) {
            int n = Math.min(b.length, size - at);
            System.arraycopy(b, 0, all, at, n);
            at += n;
        }
        return all;
    }
}
