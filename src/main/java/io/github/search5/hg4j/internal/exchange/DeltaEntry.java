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

import java.io.IOException;
import java.io.InputStream;

/**
 * One entry of a delta group: the header fields and a stream of delta data.
 *
 * <p>The data is streamed as chunks are read and is never collected whole. Byte arrays returned by accessors are copies.
 */
public final class DeltaEntry {
    private final byte[] node;
    private final byte[] p1;
    private final byte[] p2;
    private final byte[] base;
    private final byte[] linknode;
    private final int flags;
    private final long dataLength;
    private final InputStream data;

    DeltaEntry(byte[] node, byte[] p1, byte[] p2, byte[] base, byte[] linknode, int flags, long dataLength,
            InputStream data) {
        this.node = node;
        this.p1 = p1;
        this.p2 = p2;
        this.base = base;
        this.linknode = linknode;
        this.flags = flags;
        this.dataLength = dataLength;
        this.data = data;
    }

    /** Returns the node id. */
    public byte[] node() {
        return node.clone();
    }

    /** Returns the first parent node id. */
    public byte[] p1() {
        return p1.clone();
    }

    /** Returns the second parent node id. */
    public byte[] p2() {
        return p2.clone();
    }

    /**
     * Returns the delta base.
     *
     * @implNote For version 01 the base is the previous entry of the same group, or p1 for the first entry. The null node is
     *     returned as an empty array.
     */
    public byte[] base() {
        return base.clone();
    }

    /** Returns the node of the changeset this revision belongs to. */
    public byte[] linknode() {
        return linknode.clone();
    }

    /** Returns the revision flags (version 03 only; 0 for versions 01 and 02). */
    public int flags() {
        return flags;
    }

    /** Returns the length of the delta data in bytes. */
    public long dataLength() {
        return dataLength;
    }

    /** Returns the delta data; it can be read only while this entry's chunk is current. */
    public InputStream data() {
        return data;
    }

    /** Returns an entry with the same header and another data stream (used when the data was read ahead for another thread). */
    public DeltaEntry withData(InputStream replacement) {
        return new DeltaEntry(node, p1, p2, base, linknode, flags, dataLength, replacement);
    }

    /** Reads and discards the remaining data. */
    void skipData() throws IOException {
        data.transferTo(java.io.OutputStream.nullOutputStream());
    }
}
