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
package io.github.search5.hg4j.internal.dirstate;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Reads the parents and entries of {@code .hg/dirstate}. A server never changes the dirstate, so this class only reads.
 * The format is chosen by the presence of the {@code dirstate-v2} requirement: with it, a v2 docket plus a separate data file;
 * without it, the single-file v1 format. Stateless and thread-safe.
 *
 * @implNote Corrupt input is reported as {@link RepoFormatException} with {@code HgErrorKind.CORRUPT}. The v1 file is read
 *     completely into memory; the v2 docket is limited to 1 MiB and the data file is memory-mapped read-only and must fit in
 *     a Java {@code int} offset range. The v2 node walk has a node budget derived from the data file size, so a node tree
 *     that loops back on itself is detected as corrupt instead of running forever. The data file id from the docket is
 *     rejected when it is empty, contains a path separator or NUL, or is {@code ..}, so a hostile docket cannot make the
 *     reader open a file outside {@code .hg}.
 */
public final class Dirstate {
    private static final int V2_DOCKET_MIN = 125;
    private static final int V2_NODE = 44;
    private static final byte[] V2_MARKER = "dirstate-v2\n".getBytes(StandardCharsets.US_ASCII);
    private static final int WDIR_TRACKED = 1;
    private static final int P1_TRACKED = 2;
    private static final int P2_INFO = 4;

    private Dirstate() {}

    /**
     * Reads the two working directory parents.
     *
     * @param layout the repository layout
     * @return two 20-byte node ids; both are 20 zero bytes when the file is missing or empty
     * @throws IOException when the file is shorter than its parents, or for v2 when the docket is invalid (the parents of an
     *     invalid docket are not trusted); a {@link RepoFormatException} of kind {@code CORRUPT} for format errors
     */
    public static byte[][] readParents(RepoLayout layout) throws IOException {
        Path file = layout.hgDir().resolve("dirstate");
        if (layout.has("dirstate-v2")) {
            byte[] docket = readDocket(file);
            if (docket == null) {
                return nullParents();
            }
            Docket.parse(docket); // validate first: parents of a malformed docket are not trusted
            return new byte[][] {Arrays.copyOfRange(docket, 12, 32), Arrays.copyOfRange(docket, 44, 64)};
        }
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            if (size == 0) {
                return nullParents();
            }
            if (size < 40) {
                throw corrupt("dirstate is shorter than its parents");
            }
            ByteBuffer b = ByteBuffer.allocate(40);
            while (b.hasRemaining()) {
                if (ch.read(b, b.position()) < 0) {
                    throw corrupt("dirstate is shorter than its parents");
                }
            }
            return new byte[][] {Arrays.copyOfRange(b.array(), 0, 20), Arrays.copyOfRange(b.array(), 20, 40)};
        } catch (NoSuchFileException e) {
            return nullParents();
        }
    }

    /**
     * Reads all entries.
     *
     * @param layout the repository layout
     * @return the entries sorted by path bytes (unsigned lexicographic order); empty when the file is missing or empty
     * @throws IOException on an I/O error; a {@link RepoFormatException} of kind {@code CORRUPT} for format errors
     */
    public static List<DirstateEntry> readEntries(RepoLayout layout) throws IOException {
        Path file = layout.hgDir().resolve("dirstate");
        List<DirstateEntry> out;
        if (layout.has("dirstate-v2")) {
            byte[] docket = readDocket(file);
            if (docket == null) {
                return List.of();
            }
            out = readV2(layout.hgDir(), Docket.parse(docket));
        } else {
            byte[] all;
            try {
                all = Files.readAllBytes(file);
            } catch (NoSuchFileException e) {
                return List.of();
            }
            out = readV1(all);
        }
        out.sort(Comparator.comparing(DirstateEntry::path, Arrays::compareUnsigned));
        return out;
    }

    private static byte[][] nullParents() {
        return new byte[][] {new byte[20], new byte[20]};
    }

    private static RepoFormatException corrupt(String msg) {
        return new RepoFormatException(HgErrorKind.CORRUPT, msg);
    }

    /** The whole docket file (it is small), or {@code null} when it is missing or empty. */
    private static byte[] readDocket(Path file) throws IOException {
        try {
            long size = Files.size(file);
            if (size == 0) {
                return null;
            }
            if (size > (1 << 20)) {
                throw corrupt("dirstate docket is too large");
            }
            return Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    // ---- v1 ----

    /**
     * Parses a v1 file: 40 bytes of parents, then entries of state byte, mode, size, mtime and name length (17 bytes) followed
     * by the name. A NUL inside the name separates the path from the copy source. States map to flags: {@code n} is tracked
     * in the working directory and p1 (or p2-only when the size field is -2), {@code a} is added, {@code r} is removed, and
     * {@code m} is merged.
     */
    private static List<DirstateEntry> readV1(byte[] b) throws IOException {
        if (b.length == 0) {
            return new ArrayList<>();
        }
        if (b.length < 40) {
            throw corrupt("dirstate is shorter than its parents");
        }
        ByteBuffer bb = ByteBuffer.wrap(b);
        List<DirstateEntry> out = new ArrayList<>();
        int p = 40;
        while (p < b.length) {
            if (b.length - p < 17) {
                throw corrupt("dirstate entry is truncated");
            }
            char state = (char) (b[p] & 0xff);
            int size = bb.getInt(p + 5);
            int nameLen = bb.getInt(p + 13);
            p += 17;
            if (nameLen < 0 || nameLen > b.length - p) {
                throw corrupt("dirstate entry name is truncated");
            }
            byte[] name = Arrays.copyOfRange(b, p, p + nameLen);
            p += nameLen;
            byte[] copy = null;
            for (int i = 0; i < name.length; i++) {
                if (name[i] == 0) {
                    copy = Arrays.copyOfRange(name, i + 1, name.length);
                    name = Arrays.copyOf(name, i);
                    break;
                }
            }
            boolean wdir;
            boolean p1;
            boolean p2;
            switch (state) {
                case 'n':
                    wdir = true;
                    p2 = size == -2;
                    p1 = !p2;
                    break;
                case 'a':
                    wdir = true;
                    p1 = false;
                    p2 = false;
                    break;
                case 'r':
                    // For removed entries the size field carries merge info: -1 was merged, -2 came from the second parent, anything else equals 0.
                    wdir = false;
                    p1 = size != -2;
                    p2 = size == -1 || size == -2;
                    break;
                case 'm':
                    wdir = true;
                    p1 = true;
                    p2 = true;
                    break;
                default:
                    throw corrupt("dirstate entry has an unknown state");
            }
            out.add(new DirstateEntry(name, wdir, p1, p2, copy));
        }
        return out;
    }

    // ---- v2 ----

    /**
     * The docket fields this reader uses: root node array pointer and count, data file length, and the data file id. The
     * docket starts with the {@code dirstate-v2\n} marker, stores the parents in two 32-byte fields, and has a fixed 125-byte
     * header with the id length at offset 124.
     */
    private record Docket(long rootPtr, long rootCount, long dataLen, String id) {
        static Docket parse(byte[] d) throws IOException {
            if (d.length < V2_DOCKET_MIN) {
                throw corrupt("dirstate docket is too short");
            }
            if (!Arrays.equals(Arrays.copyOf(d, V2_MARKER.length), V2_MARKER)) {
                throw corrupt("dirstate docket marker is wrong");
            }
            ByteBuffer bb = ByteBuffer.wrap(d);
            int idLen = d[124] & 0xff;
            if (d.length < 125 + idLen) {
                throw corrupt("dirstate docket is shorter than its data file id");
            }
            String id = new String(d, 125, idLen, StandardCharsets.ISO_8859_1);
            if (id.isEmpty() || id.contains("/") || id.contains("\\") || id.contains("\0") || id.equals("..")) {
                throw corrupt("dirstate data file id is invalid");
            }
            return new Docket(bb.getInt(76) & 0xffffffffL, bb.getInt(80) & 0xffffffffL, bb.getInt(120) & 0xffffffffL, id);
        }
    }

    /** Reads entries from the data file named by the docket; the file may be longer than the docket's length (a concurrent append), but not shorter. */
    private static List<DirstateEntry> readV2(Path hgDir, Docket d) throws IOException {
        Path dataFile = hgDir.resolve("dirstate." + d.id());
        try (FileChannel ch = FileChannel.open(dataFile, StandardOpenOption.READ)) {
            if (ch.size() < d.dataLen()) {
                throw corrupt("dirstate data file is shorter than the docket says");
            }
            if (d.dataLen() > Integer.MAX_VALUE) {
                throw corrupt("dirstate data file is too large");
            }
            ByteBuffer data = ch.map(FileChannel.MapMode.READ_ONLY, 0, d.dataLen());
            List<DirstateEntry> out = new ArrayList<>();
            long[] budget = {d.dataLen() / V2_NODE + 1};
            walk(data, d.rootPtr(), d.rootCount(), out, budget);
            return out;
        } catch (NoSuchFileException e) {
            throw corrupt("dirstate data file is missing");
        }
    }

    /**
     * Walks a node array depth-first. Nodes are fixed 44-byte records with path, copy source, children and flags; only nodes
     * with at least one tracking flag produce an entry. A visited-node count above the limit given by the file size is
     * treated as a cycle.
     */
    private static void walk(ByteBuffer data, long ptr, long count, List<DirstateEntry> out, long[] budget)
            throws IOException {
        if (count == 0) {
            return;
        }
        long limit = data.limit();
        if (ptr > limit || count > (limit - ptr) / V2_NODE) {
            throw corrupt("dirstate node array is outside the data file");
        }
        for (long i = 0; i < count; i++) {
            if (--budget[0] < 0) {
                throw corrupt("dirstate nodes form a cycle or exceed the data file");
            }
            int o = (int) (ptr + i * V2_NODE);
            long pathOff = data.getInt(o) & 0xffffffffL;
            int pathLen = data.getShort(o + 4) & 0xffff;
            long copyOff = data.getInt(o + 8) & 0xffffffffL;
            int copyLen = data.getShort(o + 12) & 0xffff;
            long childOff = data.getInt(o + 14) & 0xffffffffL;
            long childCount = data.getInt(o + 18) & 0xffffffffL;
            int flags = data.getShort(o + 30) & 0xffff;
            if (pathOff + pathLen > limit || copyOff + copyLen > limit) {
                throw corrupt("dirstate path is outside the data file");
            }
            if ((flags & (WDIR_TRACKED | P1_TRACKED | P2_INFO)) != 0) {
                out.add(new DirstateEntry(slice(data, pathOff, pathLen), (flags & WDIR_TRACKED) != 0,
                        (flags & P1_TRACKED) != 0, (flags & P2_INFO) != 0,
                        copyLen == 0 ? null : slice(data, copyOff, copyLen)));
            }
            walk(data, childOff, childCount, out, budget);
        }
    }

    private static byte[] slice(ByteBuffer data, long off, int len) {
        byte[] r = new byte[len];
        data.get((int) off, r);
        return r;
    }
}
