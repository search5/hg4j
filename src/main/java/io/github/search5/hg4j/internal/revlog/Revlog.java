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
package io.github.search5.hg4j.internal.revlog;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.common.DeclaredBuffer;
import io.github.search5.hg4j.internal.common.DeltaCodec;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Objects;

/**
 * Read-only view of one revlog (an index file plus an optional data file).
 *
 * <p>Opening scans the index once and keeps a few numbers per revision in primitive arrays, plus a hash table from node to
 * revision; no object is created per revision (54 bytes of arrays per revision plus a hash table of 4-byte slots sized to a power of two of at least twice the count, about 62 MB for one million revisions). File content is read on demand,
 * only the chunks that a request needs. Both revlog versions 0 and 1 are read, with inline or separate data, and with or
 * without {@code generaldelta}.
 *
 * <p>After opening, the in-memory index never changes; a file that changed on disk is seen by opening it again.
 *
 * @apiNote Thread safe for reading: several threads may read the same instance, because every read opens its own data
 *     channel. A {@link TextCache} is the exception and belongs to one thread at a time. Read failures that mean damaged
 *     stored data are raised as {@link RepoFormatException} with {@code CORRUPT} (or {@code CENSORED} for censored
 *     revisions in {@link Filelog}); other I/O failures stay {@link IOException}. A {@code rev} argument outside
 *     {@code [0, count())} raises {@link IndexOutOfBoundsException}.
 * @implNote Integrity: whole-text reads check the node against SHA-1 of the parents and the text, and the text length
 *     against the index, except for censored and externally stored revisions. Reading is cancellable through
 *     {@code StopPoint}, which is polled while following delta chains.
 */
public final class Revlog {
    /** Revision flag: the revision was censored. */
    public static final int FLAG_CENSORED = 0x8000;
    /** Revision flag: the text is stored externally (LFS); the revlog holds the pointer. */
    public static final int FLAG_EXTSTORED = 0x2000;
    /** Flag bits {@code 0x0040} through {@code 0x1000}, which are ignored when reading. */
    public static final int IGNORED_FLAGS = 0x1fc0;
    /** Flag bits that make a revision unreadable: {@code 0x4000} and {@code 0x0001} through {@code 0x0020}. */
    private static final int BAD_FLAGS = 0x403f;

    private static final int ENTRY_V1 = 64;
    private static final int ENTRY_V0 = 76;
    private static final int NODE = 20;

    private final String name;
    private final Path index;
    private final Path data;
    private final int version;
    private final boolean inline;
    private final boolean generalDelta;
    /** Info bits {@code 0x0004} and {@code 0x0008} of the header flags (revlogs with the delta-info requirement); no meaning when reading. Set once while opening. */
    private int infoBits;
    private final int count;
    private final long[] filePos;
    private final int[] stored;
    private final int[] full;
    private final int[] baseRev;
    private final int[] link;
    private final int[] parent1;
    private final int[] parent2;
    private final char[] flags;
    private final byte[] nodes;
    private final int[] table;

    private Revlog(String name, Path index, Path data, int version, boolean inline, boolean generalDelta, Builder b) {
        this.name = name;
        this.index = index;
        this.data = data;
        this.version = version;
        this.inline = inline;
        this.generalDelta = generalDelta;
        this.count = b.n;
        b.trim();
        this.filePos = b.filePos;
        this.stored = b.stored;
        this.full = b.full;
        this.baseRev = b.base;
        this.link = b.link;
        this.parent1 = b.p1;
        this.parent2 = b.p2;
        this.flags = b.flags;
        this.nodes = b.nodes;
        this.table = b.table;
    }

    /** Arrays filled while opening; trimmed to the revision count when the revlog is built. */
    private static final class Builder {
        int n;
        long[] filePos = new long[16];
        int[] stored = new int[16];
        int[] full = new int[16];
        int[] base = new int[16];
        int[] link = new int[16];
        int[] p1 = new int[16];
        int[] p2 = new int[16];
        char[] flags = new char[16];
        byte[] nodes = new byte[16 * NODE];
        int[] table = new int[32];

        Builder() {}

        /** Allocates every array and the node table at their final size when the revision count is known (separate data), so growing copies do not double the heap. */
        Builder(int capacity) {
            int cap = Math.max(capacity, 1);
            filePos = new long[cap];
            stored = new int[cap];
            full = new int[cap];
            base = new int[cap];
            link = new int[cap];
            p1 = new int[cap];
            p2 = new int[cap];
            flags = new char[cap];
            nodes = new byte[cap * NODE];
            int t = 32;
            while (t < cap * 2L) {
                t <<= 1;
            }
            table = new int[t];
        }

        /** Shrinks the arrays to the used size; nothing is copied if they already fit. */
        void trim() {
            if (stored.length == n) {
                return;
            }
            filePos = Arrays.copyOf(filePos, n);
            stored = Arrays.copyOf(stored, n);
            full = Arrays.copyOf(full, n);
            base = Arrays.copyOf(base, n);
            link = Arrays.copyOf(link, n);
            p1 = Arrays.copyOf(p1, n);
            p2 = Arrays.copyOf(p2, n);
            flags = Arrays.copyOf(flags, n);
            nodes = Arrays.copyOf(nodes, n * NODE);
        }

        void reserve(int want) {
            if (want <= stored.length) {
                return;
            }
            int cap = Math.max(want, stored.length + (stored.length >> 1));
            filePos = Arrays.copyOf(filePos, cap);
            stored = Arrays.copyOf(stored, cap);
            full = Arrays.copyOf(full, cap);
            base = Arrays.copyOf(base, cap);
            link = Arrays.copyOf(link, cap);
            p1 = Arrays.copyOf(p1, cap);
            p2 = Arrays.copyOf(p2, cap);
            flags = Arrays.copyOf(flags, cap);
            nodes = Arrays.copyOf(nodes, cap * NODE);
        }

        /** Adds revision {@code rev}, the newest one, to the node table, growing and rehashing it to keep the load at or below one half. */
        void index(int rev) {
            if ((rev + 1) * 2 > table.length) {
                int[] bigger = new int[table.length * 2];
                int mask = bigger.length - 1;
                for (int r = 0; r < rev; r++) {
                    int i = hash(nodes, r * NODE) & mask;
                    boolean seen = false;
                    while (bigger[i] != 0) {
                        int o = (bigger[i] - 1) * NODE;
                        if (Arrays.equals(nodes, o, o + NODE, nodes, r * NODE, r * NODE + NODE)) {
                            seen = true; // a later revision of the same node was skipped by index(); it needs no slot
                            break;
                        }
                        i = (i + 1) & mask;
                    }
                    if (!seen) {
                        bigger[i] = r + 1;
                    }
                }
                table = bigger;
            }
            int mask = table.length - 1;
            int i = hash(nodes, rev * NODE) & mask;
            while (table[i] != 0) {
                if (Arrays.equals(nodes, (table[i] - 1) * NODE, (table[i] - 1) * NODE + NODE, nodes, rev * NODE,
                        rev * NODE + NODE)) {
                    return; // with two revisions of the same node, the earlier one wins
                }
                i = (i + 1) & mask;
            }
            table[i] = rev + 1;
        }

        /** Looks up a node among the revisions added so far (version 0 resolves parent nodes with it). */
        int find(byte[] node) {
            int mask = table.length - 1;
            int i = hash(node, 0) & mask;
            while (table[i] != 0) {
                int r = table[i] - 1;
                if (Arrays.equals(nodes, r * NODE, r * NODE + NODE, node, 0, NODE)) {
                    return r;
                }
                i = (i + 1) & mask;
            }
            return -1;
        }
    }

    /** Hashes the first four bytes of the node at {@code off}; the node is already a uniformly distributed digest. */
    private static int hash(byte[] b, int off) {
        int h = ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16) | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
        return (h * 0x9E3779B1) >>> 7 ^ h;
    }

    private static String flagText(int flags) {
        return String.format("0x%02x", flags & 0xffff);
    }

    /**
     * Opens a revlog.
     *
     * @param index index file ({@code .i}); a missing or empty file gives a revlog with no revisions
     * @param data data file ({@code .d}); may not exist; it is only read when the revlog is not inline
     * @return the opened revlog
     * @throws RepoFormatException {@code CORRUPT} for an unknown version or flags, a truncated header or index entry, a
     *     negative inline chunk length, or a version 0 parent that is not an earlier revision
     * @throws IOException on a read failure
     */
    public static Revlog open(Path index, Path data) throws IOException {
        return open(index, data, false);
    }

    /**
     * Opens a revlog for a reader that does not hold the repository lock.
     *
     * <p>If a writer is mid-transaction, the tail of the index may be half written. When the first attempt finds the file
     * corrupt, the index is read once more: if the {@code journal} file exists, an incomplete last entry (for an inline
     * revlog also an incomplete last chunk) is treated as not there; if it does not exist, the first failure may have
     * been a write that finished in between, so the second attempt is strict again and a repeated failure is real damage.
     *
     * @param index index file ({@code .i})
     * @param data data file ({@code .d}); may not exist
     * @param journal the transaction {@code journal} file whose existence marks an unfinished write
     * @return the opened revlog
     * @throws RepoFormatException {@code CORRUPT} if the index is damaged beyond an incomplete tail; other error kinds are
     *     passed on from the first attempt
     * @throws IOException on a read failure
     */
    public static Revlog openForRead(Path index, Path data, Path journal) throws IOException {
        try {
            return open(index, data, false);
        } catch (RepoFormatException e) {
            if (e.kind() != HgErrorKind.CORRUPT) {
                throw e;
            }
            return open(index, data, Files.exists(journal));
        }
    }

    /**
     * Reads the index header and dispatches to the version 0 or version 1 reader.
     *
     * @implNote A header word of zero means version 0 (no header, the first entry starts at byte 0). Otherwise the low 16
     *     bits are the version (only 1 is accepted) and the high 16 bits the flags: bit 0 inline data, bit 1
     *     generaldelta, bits 2 and 3 info bits kept for later appends; any other flag bit is {@code CORRUPT}. A missing
     *     index file is an empty revlog.
     */
    private static Revlog open(Path index, Path data, boolean dropTail) throws IOException {
        String name = String.valueOf(index.getFileName());
        try (FileChannel ch = FileChannel.open(index, StandardOpenOption.READ)) {
            long size = ch.size();
            if (size == 0) {
                return new Revlog(name, index, data, 1, false, false, new Builder());
            }
            if (size < 4) {
                if (dropTail) {
                    return new Revlog(name, index, data, 1, false, false, new Builder());
                }
                throw corrupt("truncated revlog header in " + name);
            }
            ByteBuffer h = ByteBuffer.allocate(4);
            readFully(ch, h, 0);
            int header = h.getInt(0);
            int version = header & 0xffff;
            int fl = header >>> 16;
            if (header == 0) {
                return openV0(name, index, data, ch, size, dropTail);
            }
            if (version == 0) {
                throw corrupt("unknown flags (" + flagText(fl) + ") in version 0 revlog " + name);
            }
            if (version != 1 && !(version == 0xdead && fl != 0)) {
                throw corrupt("unknown version (" + version + ") in revlog " + name);
            }
            if (version != 1 || (fl & ~0x000f) != 0) {
                throw corrupt("unknown flags (" + flagText(fl) + ") in version " + version + " revlog " + name);
            }
            Revlog opened = openV1(name, index, data, ch, size, (fl & 1) != 0, (fl & 2) != 0, dropTail);
            opened.infoBits = fl & 0x000c;
            return opened;
        } catch (NoSuchFileException e) {
            return new Revlog(String.valueOf(index.getFileName()), index, data, 1, false, false, new Builder());
        }
    }

    private static RepoFormatException corrupt(String msg) {
        return new RepoFormatException(HgErrorKind.CORRUPT, msg);
    }

    /**
     * Classifies an I/O exception raised while decoding a stored revision: data shorter than the index says and a
     * malformed delta are damaged stored data ({@code CORRUPT}); any other failure, such as a file read error, is passed
     * on unchanged.
     */
    private static IOException damaged(IOException e) {
        if (e instanceof java.io.EOFException || e instanceof DeltaCodec.BadDelta) {
            return new RepoFormatException(HgErrorKind.CORRUPT, e.getMessage(), e);
        }
        return e;
    }

    private RepoFormatException undecodable(int rev, RuntimeException e) {
        return new RepoFormatException(HgErrorKind.CORRUPT, "revlog " + name + " rev " + rev + " could not be decoded", e);
    }

    private static void readFully(FileChannel ch, ByteBuffer buf, long pos) throws IOException {
        long p = pos;
        while (buf.hasRemaining()) {
            int n = ch.read(buf, p);
            if (n < 0) {
                throw corrupt("revlog is shorter than expected");
            }
            p += n;
        }
    }

    /** Reads the index file in 1 MiB blocks and hands out entries from the current block. */
    private static final class Window {
        private final FileChannel ch;
        private final long size;
        private final byte[] buf = new byte[1 << 20];
        private long start;
        private int len;

        Window(FileChannel ch, long size) {
            this.ch = ch;
            this.size = size;
        }

        /** Makes sure {@code need} bytes from {@code pos} are in the block (reloading it if not) and returns their offset in {@link #array()}. */
        int at(long pos, int need) throws IOException {
            if (pos < start || pos + need > start + len) {
                ByteBuffer bb = ByteBuffer.wrap(buf);
                int want = (int) Math.min(buf.length, size - pos);
                bb.limit(want);
                readFully(ch, bb, pos);
                start = pos;
                len = want;
            }
            return (int) (pos - start);
        }

        byte[] array() {
            return buf;
        }
    }

    /**
     * Reads a version 1 index (64-byte entries).
     *
     * @implNote Entry layout: 8 bytes of offset (high 48 bits) and flags (low 16 bits), stored length, full length, base
     *     revision, link revision, two parents, then the 20-byte node. For separate data the chunk position is the offset
     *     (revision 0 is at 0, because its offset field overlaps the file header); for inline data a chunk follows its
     *     entry, so entries are walked by adding the stored length. With {@code dropTail}, an incomplete last entry or
     *     inline chunk ends the scan instead of failing.
     */
    private static Revlog openV1(String name, Path index, Path data, FileChannel ch, long size, boolean inline,
            boolean gd, boolean dropTail) throws IOException {
        Builder b = inline ? new Builder() : new Builder((int) (size / ENTRY_V1));
        Window w = new Window(ch, size);
        long pos = 0;
        while (pos < size) {
            if (size - pos < ENTRY_V1) {
                if (dropTail) {
                    break;
                }
                throw corrupt("truncated index entry in revlog " + name);
            }
            int o = w.at(pos, ENTRY_V1);
            ByteBuffer e = ByteBuffer.wrap(w.array(), o, ENTRY_V1);
            int rev = b.n;
            b.reserve(rev + 1);
            long offsetFlags = e.getLong(o);
            b.flags[rev] = (char) (offsetFlags & 0xffff);
            b.stored[rev] = e.getInt(o + 8);
            b.full[rev] = e.getInt(o + 12);
            b.base[rev] = e.getInt(o + 16);
            b.link[rev] = e.getInt(o + 20);
            b.p1[rev] = e.getInt(o + 24);
            b.p2[rev] = e.getInt(o + 28);
            if (inline && dropTail && b.stored[rev] > size - pos - ENTRY_V1) {
                break;
            }
            System.arraycopy(w.array(), o + 32, b.nodes, rev * NODE, NODE);
            b.n = rev + 1;
            b.index(rev);
            if (inline) {
                b.filePos[rev] = pos + ENTRY_V1;
                if (b.stored[rev] < 0) {
                    throw corrupt("negative chunk length in revlog " + name);
                }
                pos += ENTRY_V1 + (long) b.stored[rev];
            } else {
                b.filePos[rev] = rev == 0 ? 0 : offsetFlags >>> 16;
                pos += ENTRY_V1;
            }
        }
        return new Revlog(name, index, data, 1, inline, gd, b);
    }

    /**
     * Reads a version 0 index (76-byte entries, always separate data).
     *
     * @implNote Entry layout: 4-byte offset, stored length, base, link, two 20-byte parent nodes and the node. There are
     *     no flags and no full length (recorded as {@code -1}). Parents are given by node, so they are resolved through the
     *     table of revisions read so far; a parent that is not an earlier revision is {@code CORRUPT}. With
     *     {@code dropTail} a partial last entry is ignored.
     */
    private static Revlog openV0(String name, Path index, Path data, FileChannel ch, long fileSize, boolean dropTail)
            throws IOException {
        long size = dropTail ? fileSize - fileSize % ENTRY_V0 : fileSize;
        if (size % ENTRY_V0 != 0) {
            throw corrupt("truncated index entry in revlog " + name);
        }
        Builder b = new Builder((int) (size / ENTRY_V0));
        Window w = new Window(ch, size);
        byte[] zero = new byte[NODE];
        for (long pos = 0; pos < size; pos += ENTRY_V0) {
            int o = w.at(pos, ENTRY_V0);
            ByteBuffer e = ByteBuffer.wrap(w.array(), o, ENTRY_V0);
            int rev = b.n;
            b.reserve(rev + 1);
            b.filePos[rev] = rev == 0 ? 0 : e.getInt(o) & 0xffffffffL;
            b.stored[rev] = e.getInt(o + 4);
            b.base[rev] = e.getInt(o + 8);
            b.link[rev] = e.getInt(o + 12);
            b.full[rev] = -1;
            b.flags[rev] = 0;
            byte[] pn1 = Arrays.copyOfRange(w.array(), o + 16, o + 36);
            byte[] pn2 = Arrays.copyOfRange(w.array(), o + 36, o + 56);
            b.p1[rev] = Arrays.equals(pn1, zero) ? -1 : b.find(pn1);
            b.p2[rev] = Arrays.equals(pn2, zero) ? -1 : b.find(pn2);
            if ((b.p1[rev] < 0 && !Arrays.equals(pn1, zero)) || (b.p2[rev] < 0 && !Arrays.equals(pn2, zero))) {
                throw corrupt("revlog " + name + " has a parent that is not an earlier revision");
            }
            System.arraycopy(w.array(), o + 56, b.nodes, rev * NODE, NODE);
            b.n = rev + 1;
            b.index(rev);
        }
        return new Revlog(name, index, data, 0, false, false, b);
    }

    /**
     * Tells whether the index file still holds the entry that was last when this revlog was opened.
     *
     * <p>This detects a file that was shortened and refilled with other entries after opening. Entries appended later do
     * not matter.
     *
     * @return {@code true} if the last entry is still at the same position with the same node, or if the revlog has no
     *     revisions; {@code false} if it is not, or if the file cannot be read
     */
    public boolean lastEntryUnchanged() {
        int n = count;
        if (n == 0) {
            return true;
        }
        int last = n - 1;
        int size = version == 0 ? ENTRY_V0 : ENTRY_V1;
        int nodeAt = version == 0 ? 56 : 32;
        long start = version == 0 ? (long) last * ENTRY_V0 : inline ? filePos[last] - ENTRY_V1 : (long) last * ENTRY_V1;
        try (FileChannel ch = FileChannel.open(index, StandardOpenOption.READ)) {
            ByteBuffer buf = ByteBuffer.allocate(size);
            long p = start;
            while (buf.hasRemaining()) {
                int r = ch.read(buf, p);
                if (r < 0) {
                    return false;
                }
                p += r;
            }
            return Arrays.equals(buf.array(), nodeAt, nodeAt + NODE, nodes, last * NODE, last * NODE + NODE);
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Returns the number of revisions.
     *
     * @return revision count, zero for an empty or missing revlog
     */
    public int count() {
        return count;
    }

    /**
     * Returns the revlog format version.
     *
     * @return 0 or 1; an empty or missing revlog reports 1
     */
    public int version() {
        return version;
    }

    /**
     * Tells whether chunks are stored inside the index file.
     *
     * @return {@code true} for an inline revlog
     */
    public boolean inline() {
        return inline;
    }

    /**
     * Returns the info bits of the header flags.
     *
     * @return the bits {@code 0x0004} and {@code 0x0008} as read from the header, zero if none or for a new revlog;
     *     writers keep them unchanged when appending to an existing revlog
     */
    public int infoBits() {
        return infoBits;
    }

    /**
     * Tells whether delta bases are given by the base field (generaldelta) instead of always being the previous revision.
     *
     * @return {@code true} for a generaldelta revlog
     */
    public boolean generalDelta() {
        return generalDelta;
    }

    private void check(int rev) {
        Objects.checkIndex(rev, count);
    }

    /**
     * Returns the node of a revision.
     *
     * @param rev revision number
     * @return a fresh 20-byte copy
     * @throws IndexOutOfBoundsException if {@code rev} is out of range
     */
    public byte[] node(int rev) {
        check(rev);
        return Arrays.copyOfRange(nodes, rev * NODE, rev * NODE + NODE);
    }

    /**
     * Returns the first parent as recorded in the index.
     *
     * @param rev revision number
     * @return the parent revision number or -1 for none; the value is not range-checked here (reading the text rejects a
     *     parent that is not an earlier revision)
     * @throws IndexOutOfBoundsException if {@code rev} is out of range
     */
    public int p1(int rev) {
        check(rev);
        return parent1[rev];
    }

    /**
     * Returns the second parent as recorded in the index.
     *
     * @param rev revision number
     * @return the parent revision number or -1 for none; not range-checked, see {@link #p1}
     * @throws IndexOutOfBoundsException if {@code rev} is out of range
     */
    public int p2(int rev) {
        check(rev);
        return parent2[rev];
    }

    /**
     * Returns the changelog revision this revision belongs to.
     *
     * @param rev revision number
     * @return the link revision as recorded in the index
     * @throws IndexOutOfBoundsException if {@code rev} is out of range
     */
    public int linkRev(int rev) {
        check(rev);
        return link[rev];
    }

    /**
     * Returns the revision flags.
     *
     * @param rev revision number
     * @return the 16 flag bits of the index entry; always zero in version 0
     * @throws IndexOutOfBoundsException if {@code rev} is out of range
     */
    public int flags(int rev) {
        check(rev);
        return flags[rev];
    }

    /**
     * Returns the base field of the index entry.
     *
     * @param rev revision number
     * @return the delta base for generaldelta, otherwise the revision that starts the chain; equal to {@code rev} for a
     *     revision stored as a full text
     * @throws IndexOutOfBoundsException if {@code rev} is out of range
     */
    public int base(int rev) {
        check(rev);
        return baseRev[rev];
    }

    /**
     * Returns the stored (compressed) length of the chunk.
     *
     * @param rev revision number
     * @return the length in bytes as recorded in the index
     * @throws IndexOutOfBoundsException if {@code rev} is out of range
     */
    public int storedLength(int rev) {
        check(rev);
        return stored[rev];
    }

    /**
     * Returns the full text length recorded in the index.
     *
     * @param rev revision number
     * @return the length in bytes, or -1 in version 0, which does not record it
     * @throws IndexOutOfBoundsException if {@code rev} is out of range
     */
    public int fullLength(int rev) {
        check(rev);
        return full[rev];
    }

    /** Cross-check of a node lookup against the persistent nodemap (strict nodemap mode); a mismatch ends the read with an {@code UncheckedIOException}. */
    @FunctionalInterface
    public interface NodeCheck {
        /**
         * Compares the index's answer with the nodemap.
         *
         * @param node the 20-byte node that was looked up
         * @param foundByIndex the revision the index found, or -1
         */
        void check(byte[] node, int foundByIndex);
    }

    private volatile NodeCheck nodeCheck;

    /**
     * Installs the strict nodemap cross-check used by {@link #find}.
     *
     * @param check the check, or {@code null} to answer from the index alone
     */
    public void setNodeCheck(NodeCheck check) {
        this.nodeCheck = check;
    }

    /**
     * Finds the revision of a node.
     *
     * @param node a 20-byte node; any other length is not found
     * @return the revision number, or -1 if the node is unknown or is the null node (twenty zero bytes)
     * @apiNote With a {@link NodeCheck} installed the index's answer is compared with the nodemap, and the check may throw.
     */
    public int find(byte[] node) {
        int r = findByIndex(node);
        NodeCheck c = nodeCheck;
        if (c != null && node.length == NODE) {
            c.check(node, r);
        }
        return r;
    }

    /**
     * Finds the revision of a node using the in-memory hash table only, never the nodemap.
     *
     * @param node a 20-byte node; any other length is not found
     * @return the revision number, or -1 if the node is unknown or is the null node
     */
    public int findByIndex(byte[] node) {
        if (node.length != NODE) {
            return -1;
        }
        boolean zero = true;
        for (byte x : node) {
            if (x != 0) {
                zero = false;
                break;
            }
        }
        if (zero || count == 0) {
            return -1;
        }
        int mask = table.length - 1;
        int i = hash(node, 0) & mask;
        while (table[i] != 0) {
            int r = table[i] - 1;
            if (Arrays.equals(nodes, r * NODE, r * NODE + NODE, node, 0, NODE)) {
                return r;
            }
            i = (i + 1) & mask;
        }
        return -1;
    }

    /**
     * Finds all revisions whose node starts with a hex prefix.
     *
     * @param hexPrefix lower-case hexadecimal digits; the empty prefix matches every revision
     * @return the matching revision numbers in ascending order (the caller tells no, one or several matches by the length);
     *     empty if the prefix has a character that is not a lower-case hex digit or is longer than 40 characters
     * @implNote Scans every node linearly; no index is used.
     */
    public int[] findByPrefix(String hexPrefix) {
        int len = hexPrefix.length();
        if (len > 2 * NODE) {
            return new int[0];
        }
        int[] want = new int[len];
        for (int i = 0; i < len; i++) {
            int c = Character.digit(hexPrefix.charAt(i), 16);
            if (c < 0 || Character.isUpperCase(hexPrefix.charAt(i))) {
                return new int[0];
            }
            want[i] = c;
        }
        int[] out = new int[16];
        int n = 0;
        for (int r = 0; r < count; r++) {
            boolean ok = true;
            for (int i = 0; i < len && ok; i++) {
                int b = nodes[r * NODE + (i >> 1)] & 0xff;
                ok = ((i & 1) == 0 ? b >> 4 : b & 15) == want[i];
            }
            if (ok) {
                if (n == out.length) {
                    out = Arrays.copyOf(out, n * 2);
                }
                out[n++] = r;
            }
        }
        return Arrays.copyOf(out, n);
    }

    /**
     * Returns the revision a stored delta applies to.
     *
     * @param rev revision number
     * @return the base field for generaldelta, otherwise {@code rev - 1}; -1 if the revision is stored as a full text
     * @throws IndexOutOfBoundsException if {@code rev} is out of range
     */
    public int deltaParent(int rev) {
        check(rev);
        if (baseRev[rev] == rev) {
            return -1;
        }
        return generalDelta ? baseRev[rev] : rev - 1;
    }

    /**
     * Reads the stored delta of a revision, decompressed.
     *
     * @param rev revision number
     * @return the delta bytes, which apply to {@link #deltaParent}; {@code null} if the revision is stored as a full text
     * @throws RepoFormatException {@code CORRUPT} for an invalid index entry, damaged or oversized stored data
     * @throws IOException on a read failure
     * @throws IndexOutOfBoundsException if {@code rev} is out of range
     * @apiNote Opens and closes the data file for each call; use {@link #storedDeltaCached} when reading many revisions.
     */
    public byte @org.jspecify.annotations.Nullable [] storedDelta(int rev) throws IOException {
        check(rev);
        validateEntry(rev);
        if (baseRev[rev] == rev) {
            return null;
        }
        try (Data d = openData()) {
            return readDelta(d, rev);
        }
    }

    /**
     * Reconstructs the stored full text of a revision (for a filelog, with its metadata header).
     *
     * @param rev revision number
     * @return the text; the node and the text length are verified, except for censored and externally stored revisions
     * @throws RepoFormatException {@code CORRUPT} for an invalid index entry, an unknown flag, damaged stored data, a wrong
     *     length or a failed node check
     * @throws IOException on a read failure
     * @throws IndexOutOfBoundsException if {@code rev} is out of range
     * @implNote The buffer is sized from the declared text length once real data has arrived (see {@code DeclaredBuffer}),
     *     so a large text does not need a doubling buffer next to its final copy, which would reach the heap limit.
     */
    public byte[] rawText(int rev) throws IOException {
        check(rev);
        DeclaredBuffer out = new DeclaredBuffer(full[rev]);
        rawText(rev, out);
        return out.toByteArray();
    }

    /**
     * Streams the stored full text of a revision.
     *
     * @param rev revision number
     * @param out destination; not closed
     * @return the number of bytes written
     * @throws RepoFormatException {@code CORRUPT} as for {@link #rawText(int)}; the node check runs after the last byte was
     *     written, so on failure {@code out} already holds the data and the caller discards it
     * @throws IOException on a read failure; a failure of {@code out} itself is rethrown unchanged and is never mapped to
     *     {@code CORRUPT}
     * @throws IndexOutOfBoundsException if {@code rev} is out of range
     * @apiNote Cancellation requested through {@code StopPoint} surfaces as its own runtime exception, also unchanged.
     * @implNote A {@code CallerOutput} wrapper remembers failures thrown by {@code out}, so they are not confused with damaged
     *     stored data when the exception is classified.
     */
    public long rawText(int rev, OutputStream out) throws IOException {
        check(rev);
        validateEntry(rev);
        int fl = flags[rev];
        boolean verify = (fl & (FLAG_CENSORED | FLAG_EXTSTORED)) == 0;
        MessageDigest sha = verify ? sha1WithParents(rev) : null;
        CallerOutput caller = new CallerOutput(out);
        OutputStream sink = verify ? new DigestingOutput(caller, sha) : caller;
        long written;
        Data ch = openData();
        try {
            written = writeText(ch, rev, sink);
        } catch (IOException e) {
            throw caller.failed(e) ? e : damaged(e);
        } catch (RuntimeException e) {
            if (caller.failed(e) || io.github.search5.hg4j.internal.common.StopPoint.isStop(e)) {
                throw e;
            }
            throw undecodable(rev, e);
        } finally {
            ch.close();
        }
        if (full[rev] >= 0 && written != full[rev]) {
            throw corrupt("revlog " + name + " rev " + rev + " has an unexpected text length");
        }
        if (verify && !Arrays.equals(sha.digest(), Arrays.copyOfRange(nodes, rev * NODE, rev * NODE + NODE))) {
            throw corrupt("integrity check failed on " + name + ":" + rev);
        }
        return written;
    }

    /**
     * Cache of decoded texts that lets callers reading revisions in order (verify, annotate) avoid rebuilding each delta
     * chain from its start.
     *
     * <p>Entries are evicted least recently used first. A text longer than {@code maxText} bytes is not kept, and older
     * entries are evicted while the total exceeds {@code maxBytes}; the entry that was just added is never evicted by its
     * own insertion, so the total can exceed {@code maxBytes} by one text.
     *
     * @apiNote Not thread safe; one thread at a time. Must be closed: it holds a data file channel from its first use.
     *     Arrays returned through the cache are shared and must not be modified.
     */
    public static final class TextCache implements AutoCloseable {
        private final long maxBytes;
        private final int maxText;
        /** Data file channel, opened on first use and kept until the cache is closed so no file is opened per revision; its channel is {@code null} if a separate data file does not exist. */
        private Data channel;
        private byte[] lastDelta;
        private int lastDeltaRev = -1;
        private final java.util.LinkedHashMap<Integer, byte[]> map = new java.util.LinkedHashMap<>(16, 0.75f, true);
        private long bytes;
        /** Revisions inserted since {@link #beginCall()}, so that a failed call can remove them. */
        private int[] fresh = new int[8];
        private int freshCount;

        /**
         * Creates an empty cache.
         *
         * @param maxBytes soft limit for the total size of the kept texts, in bytes
         * @param maxText longest single text that is kept, in bytes
         */
        public TextCache(long maxBytes, int maxText) {
            this.maxBytes = maxBytes;
            this.maxText = maxText;
        }

        byte @org.jspecify.annotations.Nullable [] get(int rev) {
            return map.get(rev);
        }

        /**
         * Closes the data file channel and drops all cached texts.
         *
         * @throws IOException if closing the channel fails
         */
        @Override
        public void close() throws IOException {
            if (channel != null) {
                channel.close();
                channel = null;
            }
            map.clear();
            bytes = 0;
            lastDelta = null;
            lastDeltaRev = -1;
        }

        /** The revision whose stored delta is remembered, or -1 (for tests). */
        int rememberedDeltaRev() {
            return lastDeltaRev;
        }

        void beginCall() {
            freshCount = 0;
        }

        /** Removes the texts inserted since {@link #beginCall()} and forgets the remembered delta of {@code rev}. */
        void discardCall(int rev) {
            for (int i = 0; i < freshCount; i++) {
                byte[] t = map.remove(fresh[i]);
                if (t != null) {
                    bytes -= t.length;
                }
            }
            freshCount = 0;
            if (lastDeltaRev == rev) {
                lastDelta = null;
                lastDeltaRev = -1;
            }
        }

        void put(int rev, byte[] text) {
            if (text.length > maxText || map.containsKey(rev)) {
                return;
            }
            if (freshCount == fresh.length) {
                fresh = Arrays.copyOf(fresh, freshCount * 2);
            }
            fresh[freshCount++] = rev;
            map.put(rev, text);
            bytes += text.length;
            var it = map.entrySet().iterator();
            while (bytes > maxBytes && it.hasNext()) {
                var e = it.next();
                if (e.getKey() == rev) {
                    continue;
                }
                bytes -= e.getValue().length;
                it.remove();
            }
        }
    }

    /** Base texts up to this size get the deltas applied one by one instead of composing the chain first. */
    private static final int SEQUENTIAL_APPLY_MAX = 256 << 10;

    /**
     * Reconstructs the same text as {@link #rawText(int)} with the same checks, but starts from a base revision found in
     * the cache and applies only the remaining deltas.
     *
     * <p>Reading revisions in order then avoids decoding the whole chain for each revision (a cost that grows with the
     * square of the chain length).
     *
     * @param rev revision number
     * @param cache the cache; texts of the revision and of intermediate revisions are added to it
     * @return the text; if the revision is cached the cached array itself, which the caller must not modify
     * @throws RepoFormatException {@code CORRUPT} as for {@link #rawText(int)}
     * @throws IOException on a read failure
     * @throws IndexOutOfBoundsException if {@code rev} is out of range
     * @apiNote Holds the whole text in memory; check {@link #fullLength} first and stream large revisions with
     *     {@link #rawText(int, OutputStream)}. A cache hit is returned without a new node check.
     * @implNote The chain is walked back from {@code rev} until a cached base or a full-text revision is reached. For a
     *     small base text (up to 256 KiB) the deltas are applied one after the other and every intermediate text is
     *     cached, so the next revision finds a near base; otherwise the deltas are composed first and applied once. The
     *     last delta of {@code rev} is remembered for {@link #storedDeltaCached}. Intermediate texts and a base text read
     *     from disk are cached without their own node check; only the requested revision is verified. When the call
     *     fails, every text it added to the cache (and the remembered delta) is removed again, so a later read of an
     *     intermediate revision with the same cache is checked and cannot return a damaged text from the cache.
     */
    public byte[] rawTextCached(int rev, TextCache cache) throws IOException {
        check(rev);
        byte[] hit = cache.get(rev);
        if (hit != null) {
            return hit;
        }
        cache.beginCall();
        boolean done = false;
        try {
            byte[] text = rawTextCachedMiss(rev, cache);
            done = true;
            return text;
        } finally {
            if (!done) {
                cache.discardCall(rev); // the texts this call cached were not verified; a failure must not leave them behind
            }
        }
    }

    private byte[] rawTextCachedMiss(int rev, TextCache cache) throws IOException {
        validateEntry(rev);
        int fl = flags[rev];
        // walk the chain back to a cached base, or to the full-text revision if none is cached
        int[] chain = new int[8];
        int n = 0;
        int r = rev;
        byte[] baseText = null;
        while (baseRev[r] != r) {
            int next = generalDelta ? baseRev[r] : r - 1;
            if (next < 0 || next >= r) {
                throw corrupt("revlog " + name + " rev " + r + " has an invalid delta base");
            }
            if (n == chain.length) {
                chain = Arrays.copyOf(chain, n * 2);
            }
            chain[n++] = r;
            r = next;
            if ((n & 1023) == 0) {
                io.github.search5.hg4j.internal.common.StopPoint.poll(); // very long chain, before any delta is read
            }
            baseText = cache.get(r);
            if (baseText != null) {
                break;
            }
            if (!generalDelta && n > 1_000_000) {
                throw corrupt("revlog " + name + " rev " + rev + " has an invalid delta chain");
            }
        }
        byte[] text;
        if (cache.channel == null) {
            cache.channel = openData();
        }
        Data ch = cache.channel;
        try {
            if (baseText == null) {
                validateEntry(r);
                byte[] first = readFullChunk(ch, r);
                baseText = first;
                if (n > 0) {
                    cache.put(r, first);
                }
            }
            if (n > 1 && baseText.length <= SEQUENTIAL_APPLY_MAX) {
                // for small texts applying in sequence is cheaper than composing, and intermediate texts stay cached for the next revision
                byte[] cur = baseText;
                for (int k = n - 1; k >= 0; k--) {
                    int dr = chain[k];
                    validateEntry(dr);
                    byte[] delta = readDelta(ch, dr);
                    stopAfterDelta(k, delta.length);
                    if (dr == rev) {
                        cache.lastDelta = delta;
                        cache.lastDeltaRev = rev;
                    }
                    cur = DeltaCodec.apply(cur, delta);
                    if (k > 0) {
                        cache.put(dr, cur);
                    }
                }
                text = cur;
            } else {
                byte[] patch = null;
                for (int k = n - 1; k >= 0; k--) {
                    int dr = chain[k];
                    validateEntry(dr);
                    byte[] delta = readDelta(ch, dr);
                    stopAfterDelta(k, delta.length);
                    if (dr == rev) {
                        cache.lastDelta = delta;
                        cache.lastDeltaRev = rev;
                    }
                    patch = patch == null ? delta : DeltaCodec.compose(patch, delta);
                }
                text = patch == null ? baseText : DeltaCodec.apply(baseText, patch);
            }
        } catch (IOException e) {
            throw damaged(e);
        } catch (RuntimeException e) {
            if (io.github.search5.hg4j.internal.common.StopPoint.isStop(e)) {
                throw e;
            }
            throw undecodable(rev, e);
        }
        if (full[rev] >= 0 && text.length != full[rev]) {
            throw corrupt("revlog " + name + " rev " + rev + " has an unexpected text length");
        }
        if ((fl & (FLAG_CENSORED | FLAG_EXTSTORED)) == 0
                && !Arrays.equals(NodeHash.of(parentNode(parent1[rev]), parentNode(parent2[rev]), text), Arrays.copyOfRange(nodes, rev * NODE, rev * NODE + NODE))) {
            throw corrupt("integrity check failed on " + name + ":" + rev);
        }
        cache.put(rev, text);
        return text;
    }

    /**
     * Reads the stored delta of a revision like {@link #storedDelta}, reusing the delta that the preceding
     * {@link #rawTextCached} call already decoded for this revision.
     *
     * @param rev revision number
     * @param cache the cache also used for {@link #rawTextCached}; its data channel is used for reading
     * @return the delta bytes (the cached array may be returned, do not modify it); {@code null} if the revision is stored as
     *     a full text
     * @throws RepoFormatException {@code CORRUPT} for an invalid index entry, damaged or oversized stored data
     * @throws IOException on a read failure
     * @throws IndexOutOfBoundsException if {@code rev} is out of range
     */
    public byte @org.jspecify.annotations.Nullable [] storedDeltaCached(int rev, TextCache cache) throws IOException {
        check(rev);
        if (baseRev[rev] == rev) {
            return null;
        }
        if (cache.lastDeltaRev == rev && cache.lastDelta != null) {
            return cache.lastDelta;
        }
        validateEntry(rev);
        if (cache.channel == null) {
            cache.channel = openData();
        }
        // read through the channel held by the cache; no data file is opened per revision
        return readDelta(cache.channel, rev);
    }

    /**
     * Where chunks are read from. {@code moved} means the revlog was opened as inline but has since been converted to
     * separate data, so the chunks are in the {@code .d} file at the sum of the preceding chunk lengths.
     */
    private record Data(FileChannel ch, boolean moved) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            if (ch != null) {
                ch.close();
            }
        }
    }

    /** Chunk position in the channel: the inline offset minus the index entries that precede it when the data has moved to the {@code .d} file. */
    private long chunkPos(Data d, int rev) {
        return d.moved() ? filePos[rev] - (long) ENTRY_V1 * (rev + 1) : filePos[rev];
    }

    /**
     * Opens the file that holds the chunks.
     *
     * @return the data source; its channel is {@code null} when a separate data file does not exist, in which case only
     *     zero-length chunks can be read (others fail as {@code CORRUPT})
     * @implNote For a revlog opened as inline, the index header is read again: if the inline bit has been cleared by a
     *     writer in the meantime, the revlog was converted to separate data and the {@code .d} file matching the index
     *     already read is opened. An open channel is not disturbed by later renames of the file.
     */
    private Data openData() throws IOException {
        try {
            if (!inline) {
                return new Data(FileChannel.open(data, StandardOpenOption.READ), false);
            }
        } catch (NoSuchFileException e) {
            return new Data(null, false);
        }
        FileChannel ch;
        try {
            ch = FileChannel.open(index, StandardOpenOption.READ);
        } catch (NoSuchFileException e) {
            throw corrupt("revlog index disappeared: " + name);
        }
        boolean keep = false;
        try {
            ByteBuffer h = ByteBuffer.allocate(4);
            readFully(ch, h, 0);
            if ((h.getInt(0) >>> 16 & 1) != 0) {
                keep = true;
                return new Data(ch, false);
            }
        } finally {
            if (!keep) {
                ch.close();
            }
        }
        try {
            return new Data(FileChannel.open(data, StandardOpenOption.READ), true);
        } catch (NoSuchFileException e) {
            return new Data(null, false);
        }
    }

    /**
     * Streams the text of a revision into {@code sink}: the chain of deltas is composed into one patch, which is then applied
     * to the full-text base while the base is read from disk in a stream.
     *
     * @return the number of bytes written
     * @implNote A chain that leaves the valid range (a base that is negative or not before the revision) is {@code CORRUPT}.
     */
    private long writeText(Data ch, int rev, OutputStream sink) throws IOException {
        // collect the delta revisions from rev down to the base, newest first
        int[] chain = new int[16];
        int n = 0;
        int r = rev;
        if (generalDelta) {
            while (baseRev[r] != r) {
                if (n == chain.length) {
                    chain = Arrays.copyOf(chain, n * 2);
                }
                chain[n++] = r;
                if ((n & 1023) == 0) {
                    io.github.search5.hg4j.internal.common.StopPoint.poll();
                }
                int next = baseRev[r];
                if (next < 0 || next >= r) {
                    throw corrupt("revlog " + name + " rev " + r + " has an invalid delta base");
                }
                r = next;
            }
        } else {
            int first = baseRev[rev];
            if (first < 0 || first > rev) {
                throw corrupt("revlog " + name + " rev " + rev + " has an invalid delta base");
            }
            while (r > first) {
                if (n == chain.length) {
                    chain = Arrays.copyOf(chain, n * 2);
                }
                chain[n++] = r;
                if ((n & 1023) == 0) {
                    io.github.search5.hg4j.internal.common.StopPoint.poll();
                }
                r--;
            }
        }
        // r is now the full-text revision
        validateEntry(r);
        long baseLen = full[r];
        // stack the deltas like a binary counter and compose equal-sized levels: composing one by one grows the patch and costs
        // time proportional to the square of the chain length; this costs n log n and keeps only log n patches at once
        java.util.ArrayList<byte[]> stack = new java.util.ArrayList<>();
        java.util.ArrayList<Integer> levels = new java.util.ArrayList<>();
        for (int k = n - 1; k >= 0; k--) {
            int dr = chain[k];
            validateEntry(dr);
            byte[] delta = readDelta(ch, dr);
            stopAfterDelta(k, delta.length);
            int level = 0;
            while (!levels.isEmpty() && levels.get(levels.size() - 1) == level) {
                delta = DeltaCodec.compose(stack.remove(stack.size() - 1), delta);
                levels.remove(levels.size() - 1);
                level++;
            }
            stack.add(delta);
            levels.add(level);
        }
        byte[] patch = stack.isEmpty() ? null : stack.get(0);
        for (int i = 1; i < stack.size(); i++) {
            io.github.search5.hg4j.internal.common.StopPoint.poll();
            patch = DeltaCodec.compose(patch, stack.get(i));
        }
        try (InputStream in = ChunkStreams.open(ch.ch(), chunkPos(ch, r), stored[r])) {
            if (patch == null) {
                return copyFull(in, r, sink);
            }
            return DeltaCodec.applyForward(in, baseLen, new ByteArrayInputStream(patch), sink);
        }
    }

    /**
     * Reads the leading bytes of the stored full text of a revision.
     *
     * @param rev revision number
     * @param limit number of leading bytes wanted
     * @return the first {@code limit} bytes, or the whole text if it is shorter
     * @throws RepoFormatException {@code CORRUPT} for an invalid index entry or damaged stored data
     * @throws IOException on a read failure
     * @throws IndexOutOfBoundsException if {@code rev} is out of range
     * @apiNote The node and the text length are not verified, because the full text is never built; reading the whole text
     *     with {@link #rawText(int, OutputStream)} does that.
     * @implNote The wanted prefix length is traced backwards through the delta chain ({@code baseNeeded}), only that many
     *     bytes of the base are read, and the deltas are then applied to the prefix ({@code applyPrefix}). The cost follows
     *     the prefix and the delta sizes, not the text size.
     */
    public byte[] rawPrefix(int rev, int limit) throws IOException {
        check(rev);
        validateEntry(rev);
        int[] chain = new int[16];
        int n = 0;
        int r = rev;
        if (generalDelta) {
            while (baseRev[r] != r) {
                if (n == chain.length) {
                    chain = Arrays.copyOf(chain, n * 2);
                }
                chain[n++] = r;
                if ((n & 1023) == 0) {
                    io.github.search5.hg4j.internal.common.StopPoint.poll();
                }
                int next = baseRev[r];
                if (next < 0 || next >= r) {
                    throw corrupt("revlog " + name + " rev " + r + " has an invalid delta base");
                }
                r = next;
            }
        } else {
            int first = baseRev[rev];
            if (first < 0 || first > rev) {
                throw corrupt("revlog " + name + " rev " + rev + " has an invalid delta base");
            }
            while (r > first) {
                if (n == chain.length) {
                    chain = Arrays.copyOf(chain, n * 2);
                }
                chain[n++] = r;
                if ((n & 1023) == 0) {
                    io.github.search5.hg4j.internal.common.StopPoint.poll();
                }
                r--;
            }
        }
        validateEntry(r);
        Data ch = openData();
        try {
            long[] lim = new long[n + 1];
            lim[0] = full[rev] >= 0 ? Math.min(limit, full[rev]) : limit;
            byte[][] deltas = new byte[n][];
            for (int k = 0; k < n; k++) {
                validateEntry(chain[k]);
                deltas[k] = readDelta(ch, chain[k]);
                stopAfterDelta(k, deltas[k].length);
                lim[k + 1] = DeltaCodec.baseNeeded(deltas[k], lim[k]);
            }
            long want = full[r] >= 0 ? Math.min(lim[n], full[r]) : lim[n];
            byte[] cur;
            try (InputStream in = ChunkStreams.open(ch.ch(), chunkPos(ch, r), stored[r])) {
                cur = in.readNBytes((int) want);
            }
            for (int k = n - 1; k >= 0; k--) {
                cur = DeltaCodec.applyPrefix(cur, deltas[k], lim[k]);
            }
            return cur;
        } catch (IOException e) {
            throw damaged(e);
        } catch (RuntimeException e) {
            if (io.github.search5.hg4j.internal.common.StopPoint.isStop(e)) {
                throw e;
            }
            throw undecodable(rev, e);
        } finally {
            ch.close();
        }
    }

    /**
     * Cancellation checkpoint after reading one delta: every eighth small delta (a checkpoint costs about a tenth of reading
     * and applying a small delta) and every delta of 64 KiB or more (decoding and composing it costs far more than a
     * checkpoint).
     */
    private static void stopAfterDelta(int k, int deltaLength) {
        if ((k & 7) == 0 || deltaLength >= 65536) {
            io.github.search5.hg4j.internal.common.StopPoint.poll();
        }
    }

    /** Decodes the stored delta of {@code rev}; one that exceeds the bound given by the base and result lengths is {@code CORRUPT}. */
    private byte[] readDelta(Data ch, int rev) throws IOException {
        int base = generalDelta ? baseRev[rev] : rev - 1;
        long baseLen = base >= 0 && base < rev ? full[base] : -1;
        try (InputStream in = ChunkStreams.open(ch.ch(), chunkPos(ch, rev), stored[rev])) {
            return DeltaCodec.readStored(in, baseLen, full[rev]);
        } catch (DeltaCodec.OversizedDelta e) {
            throw corrupt("revlog " + name + " rev " + rev + " has an oversized delta");
        } catch (IOException e) {
            throw damaged(e);
        }
    }

    /** Streams a full-text chunk; stops with {@code CORRUPT} as soon as the output exceeds the length in the index (version 0 has no length, so no bound). */
    private long copyFull(InputStream in, int rev, OutputStream out) throws IOException {
        long max = full[rev] < 0 ? Long.MAX_VALUE : full[rev];
        byte[] buf = new byte[1 << 14];
        long total = 0;
        int n;
        while ((n = in.read(buf)) >= 0) {
            total += n;
            if (total > max) {
                throw corrupt("revlog " + name + " rev " + rev + " has an unexpected text length");
            }
            out.write(buf, 0, n);
        }
        return total;
    }

    private byte[] readFullChunk(Data ch, int rev) throws IOException {
        DeclaredBuffer out = new DeclaredBuffer(full[rev]);
        try (InputStream in = ChunkStreams.open(ch.ch(), chunkPos(ch, rev), stored[rev])) {
            copyFull(in, rev, out);
        }
        return out.toByteArray();
    }

    /**
     * Rejects an index entry that must not be read: negative lengths, a flag that cannot be processed, a parent that is not an
     * earlier revision, or a delta base after the revision. All are {@code CORRUPT}.
     */
    private void validateEntry(int rev) throws IOException {
        if (stored[rev] < 0 || (version == 1 && full[rev] < 0)) {
            throw corrupt("revlog " + name + " rev " + rev + " has a negative length");
        }
        int fl = flags[rev];
        if ((fl & 0x4000) != 0) {
            throw corrupt("missing processor for flag '0x4000'");
        }
        if ((fl & BAD_FLAGS) != 0) {
            throw corrupt("incompatible revision flag '0x" + Integer.toHexString(fl & 0x3f) + "'");
        }
        int p1 = parent1[rev];
        int p2 = parent2[rev];
        if (p1 < -1 || p1 >= rev || p2 < -1 || p2 >= rev) {
            throw corrupt("revlog " + name + " rev " + rev + " has an invalid parent");
        }
        if (baseRev[rev] < 0 || baseRev[rev] > rev) {
            throw corrupt("revlog " + name + " rev " + rev + " has an invalid delta base");
        }
    }

    private MessageDigest sha1WithParents(int rev) {
        return NodeHash.start(parentNode(parent1[rev]), parentNode(parent2[rev]));
    }

    private byte[] parentNode(int p) {
        return p < 0 ? new byte[NODE] : Arrays.copyOfRange(nodes, p * NODE, p * NODE + NODE);
    }

    /** Remembers the failure thrown by the caller's output so it can be told apart from damaged stored data. */
    private static final class CallerOutput extends OutputStream {
        private final OutputStream out;
        private Exception failure;

        CallerOutput(OutputStream out) {
            this.out = out;
        }

        boolean failed(Exception e) {
            return failure == e;
        }

        @Override
        public void write(int b) throws IOException {
            try {
                out.write(b);
            } catch (IOException | RuntimeException e) {
                failure = e;
                throw e;
            }
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            try {
                out.write(b, off, len);
            } catch (IOException | RuntimeException e) {
                failure = e;
                throw e;
            }
        }
    }

    /** Feeds everything written into a digest before passing it on. */
    private static final class DigestingOutput extends OutputStream {
        private final OutputStream out;
        private final MessageDigest md;

        DigestingOutput(OutputStream out, MessageDigest md) {
            this.out = out;
            this.md = md;
        }

        @Override
        public void write(int b) throws IOException {
            md.update((byte) b);
            out.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            md.update(b, off, len);
            out.write(b, off, len);
        }
    }
}
