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

import io.github.search5.hg4j.internal.query.ObsMarker;
import io.github.search5.hg4j.internal.query.ObsStore;
import io.github.search5.hg4j.internal.txn.Transaction;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;

/**
 * Appends obsolescence markers to {@code <store>/obsstore} inside a transaction.
 *
 * <p>A marker already in the file (every field equal) is not appended again, and the same marker twice in one request is
 * appended once. A marker is written in the version of the existing file; a new file is created as version 1. The
 * transaction journal records the length before the first byte is appended, so an abort or rollback cuts the file back.
 *
 * @implNote Duplicates are found with an index of 16-byte record hashes (open addressing, 16 bytes per slot), so memory use is
 *     a constant per record and does not hold the markers themselves.
 */
public final class ObsStoreWriter implements AutoCloseable {
    private static final String LOGICAL = "obsstore";

    private final Transaction tx;
    private final int version;
    private boolean fresh;
    private final long startOffset;
    private long[] precursors = new long[64];
    private int precursorCount;
    private long[] table;
    private int used;
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
    private long added;

    private ObsStoreWriter(Transaction tx, int version, boolean fresh, int expected, long size) {
        this.tx = tx;
        this.startOffset = fresh ? 1 : size;
        this.version = version;
        this.fresh = fresh;
        int cap = Integer.highestOneBit(Math.max(16, expected) * 2 - 1) << 1;
        this.table = new long[cap * 2];
    }

    /**
     * Opens the writer: reads the existing file to find its version and to index its markers.
     *
     * @param tx the open transaction that owns the append
     * @return the writer; the caller finishes with {@link #close()}
     * @throws IOException if the existing file is damaged or cannot be read
     */
    public static ObsStoreWriter open(Transaction tx) throws IOException {
        Path file = tx.storeFile(LOGICAL);
        long size = Files.exists(file) ? Files.size(file) : 0;
        int version = 1;
        if (size > 0) {
            try (var in = Files.newInputStream(file)) {
                int v = in.read();
                if (v == 0 || v == 1) {
                    version = v;
                } else {
                    // let the reader report the damage the way every other read does
                    ObsStore.scanRaw(file, (m, raw) -> {});
                    throw new IOException("unknown obsstore version");
                }
            }
        }
        ObsStoreWriter w = new ObsStoreWriter(tx, version, size <= 0, (int) Math.min(1 << 20, size / 40 + 16), size);
        if (size > 1) {
            ObsStore.scanRaw(file, (m, raw) -> {
                byte[] canon;
                try {
                    canon = w.encode(m);
                } catch (ObsMarkerRefusedException e) {
                    canon = raw;
                }
                w.insert(canon);
                w.notePrecursor(m.precursor());
            });
        }
        return w;
    }

    private byte[] encode(ObsMarker m) throws ObsMarkerRefusedException {
        return version == 1 ? ObsMarkerCodec.encodeV1(m) : ObsMarkerCodec.encodeV0(m);
    }

    /**
     * Adds one marker unless it is already stored.
     *
     * @param m the marker
     * @return {@code true} if it is new
     * @throws ObsMarkerRefusedException if the file's version cannot hold the marker
     * @throws IOException on write failure
     */
    public boolean add(ObsMarker m) throws IOException {
        byte[] rec = encode(m);
        if (!insert(rec)) {
            return false;
        }
        pending.writeBytes(rec);
        added++;
        if (pending.size() >= FLUSH_BYTES) {
            flush();
        }
        return true;
    }

    private static final int FLUSH_BYTES = 1 << 20;

    /**
     * Tells whether a marker that was stored before this writer was opened already names this precursor (so its changeset was
     * obsolete already). A match on the first eight bytes of the node counts; a false match can only make a count smaller.
     *
     * @param node the precursor node
     * @return {@code true} if an earlier marker has this precursor
     */
    public boolean hadPrecursor(byte[] node) {
        long key = key(node);
        int slots = precursors.length;
        for (int i = (int) ((key ^ (key >>> 31)) & (slots - 1));; i = (i + 1) & (slots - 1)) {
            if (precursors[i] == 0) {
                return false;
            }
            if (precursors[i] == key) {
                return true;
            }
        }
    }

    private static long key(byte[] node) {
        long k = 0;
        for (int i = 0; i < 8 && i < node.length; i++) {
            k = (k << 8) | (node[i] & 0xff);
        }
        return k == 0 ? 1 : k;
    }

    private void notePrecursor(byte[] node) {
        if (precursorCount * 2 >= precursors.length) {
            long[] old = precursors;
            precursors = new long[old.length * 2];
            precursorCount = 0;
            for (long k : old) {
                if (k != 0) {
                    putKey(k);
                }
            }
        }
        putKey(key(node));
    }

    private void putKey(long key) {
        int slots = precursors.length;
        for (int i = (int) ((key ^ (key >>> 31)) & (slots - 1));; i = (i + 1) & (slots - 1)) {
            if (precursors[i] == key) {
                return;
            }
            if (precursors[i] == 0) {
                precursors[i] = key;
                precursorCount++;
                return;
            }
        }
    }

    /** The file offset where this writer's first new record starts (the version byte of a new file is before it). */
    public long startOffset() {
        return startOffset;
    }

    /**
     * Writes the records collected so far.
     *
     * @throws IOException on write failure
     */
    public void flush() throws IOException {
        if (pending.size() == 0) {
            return;
        }
        byte[] data = pending.toByteArray();
        if (fresh) {
            ByteBuffer b = ByteBuffer.allocate(1 + data.length);
            b.put((byte) version).put(data);
            data = b.array();
            fresh = false;
        }
        tx.append(LOGICAL, data);
        pending.reset();
    }

    /** The number of markers that were new so far. */
    public long added() {
        return added;
    }

    /**
     * Writes the new records. Nothing is written for a request without new markers.
     *
     * @throws IOException on write failure
     */
    @Override
    public void close() throws IOException {
        flush();
    }

    /**
     * Appends the markers that are not stored yet.
     *
     * @param markers the markers
     * @param tx the open transaction
     * @return how many were new
     * @throws IOException on read or write failure
     * @throws ObsMarkerRefusedException if a marker cannot be written in the file's version; nothing is appended
     */
    public static long append(Collection<ObsMarker> markers, Transaction tx) throws IOException {
        try (ObsStoreWriter w = open(tx)) {
            for (ObsMarker m : markers) {
                w.add(m);
            }
            return w.added();
        }
    }

    private boolean insert(byte[] record) {
        long[] h = hash(record);
        if (used * 2 >= table.length / 2) {
            grow();
        }
        boolean fresh = place(table, h[0], h[1]);
        if (fresh) {
            used++;
        }
        return fresh;
    }

    private static boolean place(long[] t, long a, long b) {
        int slots = t.length / 2;
        int i = (int) ((a ^ (a >>> 32)) & (slots - 1));
        while (true) {
            long x = t[2 * i];
            long y = t[2 * i + 1];
            if (x == 0 && y == 0) {
                t[2 * i] = a == 0 && b == 0 ? 1 : a;
                t[2 * i + 1] = b;
                return true;
            }
            if (x == (a == 0 && b == 0 ? 1 : a) && y == b) {
                return false;
            }
            i = (i + 1) & (slots - 1);
        }
    }

    private void grow() {
        long[] n = new long[table.length * 2];
        for (int i = 0; i < table.length; i += 2) {
            if (table[i] != 0 || table[i + 1] != 0) {
                place(n, table[i], table[i + 1]);
            }
        }
        table = n;
    }

    private static long[] hash(byte[] record) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(record);
            ByteBuffer b = ByteBuffer.wrap(d);
            return new long[] {b.getLong(), b.getLong()};
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
