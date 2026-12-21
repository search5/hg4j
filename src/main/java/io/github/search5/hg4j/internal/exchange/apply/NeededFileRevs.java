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
package io.github.search5.hg4j.internal.exchange.apply;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * Ledger of the entries (path and file revision node) that changed lines of newly received manifests refer to.
 *
 * <p>After the whole changegroup is received, the caller checks that every one of these file revisions exists in the
 * repository. Thread safe.
 *
 * @implNote The ledger can grow with the number of revisions, so at most {@link #MAX_HEAP} bytes are kept on the heap and the
 *     rest is appended to a temporary file. One record is 4 + path length + 20 bytes (length, path, binary node). The temporary
 *     file is reported through {@code register} so that the caller deletes it.
 */
final class NeededFileRevs {
    static final int MAX_HEAP = 4 << 20;

    /** Receives one entry. */
    @FunctionalInterface
    interface Visitor {
        /** Called for each entry with the path bytes and the 20-byte node. */
        void entry(byte[] path, byte[] node) throws IOException;
    }

    private static final java.util.HexFormat HEX = java.util.HexFormat.of();

    private final Path dir;
    private final Consumer<Path> register;
    private final java.io.ByteArrayOutputStream heap = new java.io.ByteArrayOutputStream();
    private DataOutputStream heapOut = new DataOutputStream(heap);
    private Path spillFile;
    private OutputStream spillOut;
    private long count;

    NeededFileRevs(Path dir, Consumer<Path> register) {
        this.dir = dir;
        this.register = register;
    }

    /** Adds an entry: the path is {@code text[pathFrom, pathTo)} and the node is 40 hex characters starting at {@code nodeFrom}. */
    synchronized void add(byte[] text, int pathFrom, int pathTo, int nodeFrom) {
        try {
            heapOut.writeInt(pathTo - pathFrom);
            heapOut.write(text, pathFrom, pathTo - pathFrom);
            heapOut.write(HEX.parseHex(new String(text, nodeFrom, 40, java.nio.charset.StandardCharsets.ISO_8859_1)));
            count++;
            if (heap.size() >= MAX_HEAP) {
                spill();
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private void spill() throws IOException {
        if (spillOut == null) {
            spillFile = Files.createTempFile(dir, "recv-needed-", ".tmp");
            register.accept(spillFile);
            spillOut = new BufferedOutputStream(Files.newOutputStream(spillFile), 1 << 16);
        }
        heapOut.flush();
        heap.writeTo(spillOut);
        heap.reset();
    }

    /** Closes the open temporary file; the caller deletes the file. */
    synchronized void close() {
        if (spillOut != null) {
            try {
                spillOut.close();
            } catch (IOException e) {
                // cleanup is best effort
            }
            spillOut = null;
        }
    }

    /** Returns the number of entries held. */
    synchronized long count() {
        return count;
    }

    /** Reports every entry in insertion order and then empties the ledger; the temporary file is deleted. */
    synchronized void drain(Visitor v) throws IOException {
        heapOut.flush();
        if (spillOut != null) {
            spillOut.close();
            try (InputStream in = new BufferedInputStream(Files.newInputStream(spillFile), 1 << 16)) {
                read(in, v);
            }
            Files.deleteIfExists(spillFile);
            spillOut = null;
            spillFile = null;
        }
        try (InputStream in = new java.io.ByteArrayInputStream(heap.toByteArray())) {
            read(in, v);
        }
        heap.reset();
        heapOut = new DataOutputStream(heap);
        count = 0;
    }

    private static void read(InputStream raw, Visitor v) throws IOException {
        DataInputStream in = new DataInputStream(raw);
        while (true) {
            int n;
            try {
                n = in.readInt();
            } catch (EOFException e) {
                return;
            }
            byte[] path = new byte[n];
            in.readFully(path);
            byte[] node = new byte[20];
            in.readFully(node);
            v.entry(path, node);
        }
    }
}
