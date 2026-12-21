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
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;

/**
 * Writes {@code dirstate-v2}. All entries are written to a <b>new data file with a new id</b>, then the docket is replaced by a
 * rename and the old data file is deleted. Unused bytes are 0, the ignore hash is 20 zero bytes, and mtime, mode and size are
 * not recorded (omitting them is valid). The invariants of the format are: siblings sorted by the bytes of their last name
 * component, the two counts in the docket, the descendant counts in every node, and a node for every intermediate directory.
 * The file is always rewritten completely, never appended to.
 *
 * @apiNote The caller must hold the working directory lock ({@code wlock}) while calling. A repository without the
 *     {@code dirstate-v2} requirement is refused, because writing the v1 format is not supported.
 * @implNote Crash safety: the data file is written and fsynced first, then the docket goes to a temporary file, is fsynced and
 *     moved over {@code dirstate} (atomically when the file system supports it), and only then is the previous data file
 *     removed. A reader therefore sees either the old pair or the new pair. If the docket step fails, the temporary file and the
 *     new data file are removed. The whole tree and data buffer are held on the heap, proportional to the number of entries.
 *     The data size is limited to what fits in an {@code int}.
 */
public final class DirstateWriter {
    private static final int NODE = 44;
    private static final int DOCKET = 125;
    private static final byte[] MARKER = "dirstate-v2\n".getBytes(StandardCharsets.US_ASCII);
    private static final int WDIR_TRACKED = 1;
    private static final int P1_TRACKED = 2;
    private static final int P2_INFO = 4;
    private static final SecureRandom RANDOM = new SecureRandom();

    private DirstateWriter() {}

    /**
     * Writes the parents and entries.
     *
     * @param layout the repository layout
     * @param p1 first parent, 20 bytes
     * @param p2 second parent, 20 bytes
     * @param entries entries in any order; paths are non-empty components separated by {@code /}, 1 to 65535 bytes long, and
     *     every entry needs at least one of its three flags
     * @throws RepoFormatException with {@code UNSUPPORTED_REQUIREMENT} when the repository has no {@code dirstate-v2}
     *     requirement
     * @throws IllegalArgumentException when a parent is not 20 bytes, a path or copy source has an invalid length, a path has
     *     an empty component, a path occurs twice, a path is both a file and a directory, or the data is too large
     * @throws IOException when writing fails
     */
    public static void write(RepoLayout layout, byte[] p1, byte[] p2, List<DirstateEntry> entries) throws IOException {
        if (!layout.has("dirstate-v2")) {
            throw new RepoFormatException(HgErrorKind.UNSUPPORTED_REQUIREMENT, "this repository has no dirstate-v2 requirement");
        }
        if (p1.length != 20 || p2.length != 20) {
            throw new IllegalArgumentException("a parent must be 20 bytes");
        }
        Node root = new Node(new byte[0]);
        long withEntry = 0;
        long withCopy = 0;
        for (DirstateEntry e : entries) {
            insert(root, e);
            withEntry++;
            withCopy += e.copySource() != null ? 1 : 0;
        }
        Data data = new Data();
        assignPaths(root, data);
        count(root);
        long rootPos = emitArray(new ArrayList<>(root.children.values()), data);
        long rootCount = root.children.size();

        Path hgDir = layout.hgDir();
        Path docketPath = hgDir.resolve("dirstate");
        String oldId = oldDataId(docketPath);
        String id;
        Path dataPath;
        do {
            byte[] r = new byte[4];
            RANDOM.nextBytes(r);
            id = HexFormat.of().formatHex(r);
            if (injectId != null) {
                id = injectId;
            }
            dataPath = hgDir.resolve("dirstate." + id);
        } while (Files.exists(dataPath) || id.equals(oldId));

        byte[] docket = new byte[DOCKET + id.length()];
        System.arraycopy(MARKER, 0, docket, 0, MARKER.length);
        System.arraycopy(p1, 0, docket, 12, 20);
        System.arraycopy(p2, 0, docket, 44, 20);
        ByteBuffer d = ByteBuffer.wrap(docket);
        d.putInt(76, (int) rootPos);
        d.putInt(80, (int) rootCount);
        d.putInt(84, (int) withEntry);
        d.putInt(88, (int) withCopy);
        d.putInt(120, (int) data.size());
        docket[124] = (byte) id.length();
        System.arraycopy(id.getBytes(StandardCharsets.US_ASCII), 0, docket, DOCKET, id.length());

        Path tmp = hgDir.resolve("dirstate.tmp-" + id);
        boolean[] made = new boolean[2]; // the files this call created: only those are removed after a failure
        try {
            writeFile(dataPath, data.bytes(), data.size(), made, 0);
            writeFile(tmp, docket, docket.length, made, 1);
            try {
                Files.move(tmp, docketPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, docketPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            // a failed write leaves neither a partial data file nor a temporary docket of this call; a file that
            // already existed (the creation failed with FileAlreadyExistsException) belongs to someone else and stays
            if (made[1]) {
                Files.deleteIfExists(tmp);
            }
            if (made[0]) {
                Files.deleteIfExists(dataPath);
            }
            throw e;
        }
        if (oldId != null) {
            Files.deleteIfExists(hgDir.resolve("dirstate." + oldId));
        }
    }

    /** The id of the data file the current docket points to, or {@code null} when the docket is missing or unusable (then no old file is deleted). */
    private static String oldDataId(Path docketPath) throws IOException {
        byte[] d;
        try {
            d = Files.readAllBytes(docketPath);
        } catch (NoSuchFileException e) {
            return null;
        }
        if (d.length < DOCKET || !Arrays.equals(Arrays.copyOf(d, MARKER.length), MARKER)) {
            return null;
        }
        int n = d[124] & 0xff;
        if (d.length < DOCKET + n) {
            return null;
        }
        String id = new String(d, DOCKET, n, StandardCharsets.ISO_8859_1);
        boolean plain = !id.isEmpty() && id.chars().allMatch(c -> c > ' ' && c < 0x7f && c != '/' && c != '\\');
        return plain && !id.equals("..") ? id : null;
    }

    /** Test seam: when set, every file write fails right after the file was created. */
    static volatile boolean injectWriteFailure;

    /** Test seam: when set, the new data file id is this text (used to meet an existing temporary docket). */
    static volatile String injectId;

    /** Creates a new file (it must not exist), writes {@code len} bytes and forces them to disk. */
    private static void writeFile(Path p, byte[] b, long len, boolean[] made, int slot) throws IOException {
        try (FileChannel ch = FileChannel.open(p, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            made[slot] = true;
            if (injectWriteFailure) {
                throw new IOException("injected write failure");
            }
            ByteBuffer bb = ByteBuffer.wrap(b, 0, (int) len);
            while (bb.hasRemaining()) {
                ch.write(bb);
            }
            ch.force(true);
        }
    }

    /** A path component in the tree; {@code entry} is set when a dirstate entry ends here, and the counts cover descendants only. */
    private static final class Node {
        final byte[] name;
        byte[] fullPath = new byte[0];
        @org.jspecify.annotations.Nullable DirstateEntry entry;
        final TreeMap<byte[], Node> children = new TreeMap<>(Arrays::compareUnsigned);
        long pathPos;
        long copyPos;
        long descWithEntry;
        long descTracked;

        Node(byte[] name) {
            this.name = name;
        }
    }

    /** Adds an entry, creating intermediate directory nodes, and validates the path rules. */
    private static void insert(Node root, DirstateEntry e) {
        byte[] path = e.path();
        if (path.length == 0 || path.length > 0xffff) {
            throw new IllegalArgumentException("path length must be 1..65535");
        }
        byte[] copy = e.copySource();
        if (copy != null && (copy.length == 0 || copy.length > 0xffff)) {
            throw new IllegalArgumentException("copy source length must be 1..65535");
        }
        if (!e.wdirTracked() && !e.p1Tracked() && !e.p2Info()) {
            throw new IllegalArgumentException("an entry needs at least one of the tracked bits");
        }
        Node n = root;
        int start = 0;
        for (int i = 0; i <= path.length; i++) {
            if (i == path.length || path[i] == '/') {
                if (i == start) {
                    throw new IllegalArgumentException("empty path component");
                }
                byte[] comp = Arrays.copyOfRange(path, start, i);
                Node c = n.children.get(comp);
                if (c == null) {
                    c = new Node(comp);
                    c.fullPath = Arrays.copyOf(path, i);
                    n.children.put(comp, c);
                }
                if (c.entry != null && i != path.length) {
                    throw new IllegalArgumentException("a file and a directory share a path");
                }
                n = c;
                start = i + 1;
            }
        }
        if (n.entry != null || !n.children.isEmpty()) {
            throw new IllegalArgumentException(n.entry != null ? "duplicate path" : "a file and a directory share a path");
        }
        n.entry = e;
    }

    /** Counts descendants (those with an entry, and those tracked in the working directory), not including the node itself. */
    private static long[] count(Node n) {
        long entries = 0;
        long tracked = 0;
        for (Node c : n.children.values()) {
            long[] sub = count(c);
            entries += sub[0] + (c.entry != null ? 1 : 0);
            tracked += sub[1] + (c.entry != null && c.entry.wdirTracked() ? 1 : 0);
        }
        n.descWithEntry = entries;
        n.descTracked = tracked;
        return new long[] {entries, tracked};
    }

    /** Writes all path bytes first: every node's full path and its copy source. */
    private static void assignPaths(Node n, Data data) {
        for (Node c : n.children.values()) {
            c.pathPos = data.append(c.fullPath);
            DirstateEntry e = c.entry;
            if (e != null && e.copySource() != null) {
                c.copyPos = data.append(e.copySource());
            }
            assignPaths(c, data);
        }
    }

    /**
     * Writes a sibling array, children first so that their array positions are known, and returns the position of this array
     * (0 for an empty one). Each 44-byte node holds the path position and length, the length of the directory part, the copy
     * source position and length, the child array position and count, the two descendant counts and the flags.
     */
    private static long emitArray(List<Node> siblings, Data data) {
        if (siblings.isEmpty()) {
            return 0;
        }
        long[] childPos = new long[siblings.size()];
        for (int i = 0; i < siblings.size(); i++) {
            Node s = siblings.get(i);
            childPos[i] = emitArray(new ArrayList<>(s.children.values()), data);
        }
        long pos = data.size();
        ByteBuffer b = ByteBuffer.allocate(NODE * siblings.size());
        for (int i = 0; i < siblings.size(); i++) {
            Node s = siblings.get(i);
            int o = i * NODE;
            b.putInt(o, (int) s.pathPos);
            b.putShort(o + 4, (short) s.fullPath.length);
            int lastSlash = -1;
            for (int k = s.fullPath.length - 1; k >= 0; k--) {
                if (s.fullPath[k] == '/') {
                    lastSlash = k;
                    break;
                }
            }
            b.putShort(o + 6, (short) (lastSlash + 1));
            DirstateEntry e = s.entry;
            byte[] copy = e == null ? null : e.copySource();
            b.putInt(o + 8, copy == null ? 0 : (int) s.copyPos);
            b.putShort(o + 12, (short) (copy == null ? 0 : copy.length));
            b.putInt(o + 14, (int) childPos[i]);
            b.putInt(o + 18, s.children.size());
            b.putInt(o + 22, (int) s.descWithEntry);
            b.putInt(o + 26, (int) s.descTracked);
            int flags = 0;
            if (e != null) {
                flags |= e.wdirTracked() ? WDIR_TRACKED : 0;
                flags |= e.p1Tracked() ? P1_TRACKED : 0;
                flags |= e.p2Info() ? P2_INFO : 0;
            }
            b.putShort(o + 30, (short) flags);
        }
        data.append(b.array());
        return pos;
    }

    /** Growable byte buffer; {@code append} returns the start position of the appended bytes. */
    private static final class Data {
        private byte[] buf = new byte[1 << 12];
        private int len;

        long append(byte[] b) {
            if (len + b.length > Integer.MAX_VALUE - 8) {
                throw new IllegalArgumentException("dirstate data is too large");
            }
            if (len + b.length > buf.length) {
                buf = Arrays.copyOf(buf, (int) Math.min(Integer.MAX_VALUE - 8L, Math.max(buf.length * 2L, (long) len + b.length)));
            }
            System.arraycopy(b, 0, buf, len, b.length);
            long pos = len;
            len += b.length;
            return pos;
        }

        long size() {
            return len;
        }

        byte[] bytes() {
            return buf;
        }
    }
}
