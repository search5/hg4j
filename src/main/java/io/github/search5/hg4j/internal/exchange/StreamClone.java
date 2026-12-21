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

import io.github.search5.hg4j.internal.common.FileIdentity;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer.Compression;
import io.github.search5.hg4j.internal.format.ChangesetCodec;
import io.github.search5.hg4j.internal.query.PhaseRoots;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.Fncache;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.store.StoreFiles;
import io.github.search5.hg4j.internal.store.StorePathEncoder;
import io.github.search5.hg4j.internal.txn.LockWait;
import io.github.search5.hg4j.internal.txn.RepoLock;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Writes a stream clone: the revlog files of the repository are sent as they are. Version 1 is the answer of the wire command
 * {@code stream_out}; version 2 is the {@code STREAM2} part.
 *
 * <p>Under the repository lock the file list and sizes are fixed and, at the same moment, a hard link is made to each file to hold
 * its content as of listing time. The lock is released after the list is fixed and is not held while a slow receiver reads. When
 * another write to the repository changes a linked file, it replaces the file with a new one, so the link keeps the listed
 * content. The bytes sent are always the content at listing time up to the listed size.
 *
 * @apiNote The file system must support hard links; otherwise the call ends with a clean error and there is no fallback
 *     (Mercurial 7.2 does not link but streams under the lock, so it has no such requirement). The call never leaks an
 *     {@code Error} or an unclassified runtime exception.
 *
 * @implNote Files are opened one at a time and copied through a fixed buffer; nothing is opened in advance and no copy is made.
 *     The links live in a temporary folder inside the repository {@code store} folder and are removed by
 *     {@link Snapshot#close}. A folder in use is marked by an OS file lock on a marker file inside it; folders left by dead
 *     processes are removed by {@link #removeStaleSnapshots} under the repository lock.
 */
public final class StreamClone {
    private static final Set<String> FORMAT_REQUIREMENTS = Set.of("generaldelta", "revlog-compression-zstd", "revlogv1",
            "sparserevlog", "lfs", "largefiles", "delta-info-revlog", "exp-compression-zstd", "bookmarksinstore");

    private StreamClone() {}

    /**
     * One entry (as of listing time).
     *
     * @param v1Name name used by {@code stream_out} (with the {@code .hg} suffix added to directory components)
     * @param v2Name name used by STREAM2 (without the suffix)
     * @param size number of bytes to send
     */
    public record Entry(byte[] v1Name, byte[] v2Name, long size) {}

    /** An entry with its hard link made at listing time; {@code phaseroots} marks the entry that only version 2 may carry. */
    private record Item(Entry entry, Path source, boolean phaseroots) {}

    /**
     * The file list and sizes fixed under the lock, and the hard links that keep the content as of that moment.
     *
     * @apiNote Must be closed: closing deletes the link folder. Not thread safe.
     * @implNote A snapshot holds an open marker channel with an OS file lock for its whole life; it is the signal that tells
     *     other processes (and this JVM's cleanup) that the folder is in use. Disk use is only the directory entries, because
     *     hard links share the data blocks; a replaced file keeps its old blocks until the snapshot is closed.
     */
    public static final class Snapshot implements Closeable {
        private final List<Item> items;
        private final String requirements;
        private final Path linkDir;
        private final java.nio.channels.@org.jspecify.annotations.Nullable FileChannel alive;
        private boolean closed;

        private Snapshot(List<Item> items, String requirements, Path linkDir, java.nio.channels.@org.jspecify.annotations.Nullable FileChannel alive) {
            this.items = items;
            this.requirements = requirements;
            this.linkDir = linkDir;
            this.alive = alive;
        }

        /** The v1 entries (phaseroots does not exist in v1). */
        public List<Entry> entries() {
            List<Entry> out = new ArrayList<>();
            for (Item i : items) {
                if (!i.phaseroots()) {
                    out.add(i.entry());
                }
            }
            return out;
        }

        /** Returns the sum of the sizes of the version 1 entries. */
        public long totalBytes() {
            long t = 0;
            for (Entry e : entries()) {
                t += e.size();
            }
            return t;
        }

        /** The requirement names the receiver needs to read the files. */
        public String requirements() {
            return requirements;
        }

        /**
         * Writes the whole answer of the wire command {@code stream_out}: status line, count and total bytes, then the entries.
         *
         * @implNote Each entry is a name, a NUL, the decimal size and a newline, followed by exactly that many bytes. The count
         *     and the total are computed from the listing first, so nothing is buffered; a file that became shorter fails the
         *     write with an {@code IOException} rather than being padded.
         */
        public void writeV1(OutputStream out) throws IOException {
            List<Item> v1 = new ArrayList<>();
            long total = 0;
            for (Item i : items) {
                if (!i.phaseroots()) {
                    v1.add(i);
                    total += i.entry().size();
                }
            }
            out.write(("0\n" + v1.size() + " " + total + "\n").getBytes(StandardCharsets.ISO_8859_1));
            for (Item i : v1) {
                out.write(i.entry().v1Name());
                out.write(0);
                out.write((i.entry().size() + "\n").getBytes(StandardCharsets.ISO_8859_1));
                copy(i, out);
            }
        }

        /**
         * Writes one {@code STREAM2} part. If {@code includePhaseroots} is true, phaseroots is added as an {@code s} entry.
         *
         * @param w the bundle2 writer
         * @param includePhaseroots whether the {@code phaseroots} entry is included
         * @throws IOException if reading a linked file or writing fails; the part is then left open on purpose
         * @implNote The part parameters are {@code bytecount}, {@code filecount} and the quoted {@code requirements}. Each entry is
         *     {@code 's'}, the name length and the size as unsigned varints (7 bits per byte, low bits first), the name and the data.
         *     If writing fails, the part is not closed, so {@link Bundle2Writer#fail} can interrupt inside it.
         */
        public void writeV2Part(Bundle2Writer w, boolean includePhaseroots) throws IOException {
            List<Item> use = new ArrayList<>();
            long bytes = 0;
            for (Item i : items) {
                if (!i.phaseroots() || includePhaseroots) {
                    use.add(i);
                    bytes += i.entry().size();
                }
            }
            String req = new String(UrlQuote.quote(requirements.getBytes(StandardCharsets.ISO_8859_1)),
                    StandardCharsets.ISO_8859_1);
            List<PartParam> ps = List.of(PartParam.mandatory("bytecount", Long.toString(bytes)),
                    PartParam.mandatory("filecount", Integer.toString(use.size())), PartParam.mandatory("requirements", req));
            // on failure the part is not closed, so Bundle2Writer.fail can interrupt inside the part
            OutputStream p = w.beginPart("STREAM2", ps);
            for (Item i : use) {
                p.write('s');
                uvarint(p, i.entry().v2Name().length);
                uvarint(p, i.entry().size());
                p.write(i.entry().v2Name());
                copy(i, p);
            }
            p.close();
        }

        /** Writes an unsigned little-endian base-128 integer. */
        private static void uvarint(OutputStream o, long v) throws IOException {
            long x = v;
            while (x >= 0x80) {
                o.write((int) (x & 0x7f) | 0x80);
                x >>>= 7;
            }
            o.write((int) x);
        }

        /** Copies only up to the listed size of the listing-time content through a fixed buffer. A short file is an error (the missing length is not padded). */
        private void copy(Item i, OutputStream out) throws IOException {
            long left = i.entry().size();
            byte[] buf = new byte[1 << 16];
            try (InputStream in = Files.newInputStream(i.source())) {
                while (left > 0) {
                    int n = in.read(buf, 0, (int) Math.min(left, buf.length));
                    if (n < 0) {
                        throw new IOException("a store file became shorter than listed");
                    }
                    out.write(buf, 0, n);
                    left -= n;
                }
            }
        }

        /**
         * Deletes the link folder and releases the marker lock.
         *
         * @implNote Files are deleted while the marker lock is still held. Releasing it first would let another process's cleanup
         *     delete the same folder at the same time. The folder is also removed from the in-use set of this JVM.
         */
        @Override
        @SuppressWarnings("try") // the marker channel is held while deleting and closed at the end, on purpose
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            Object key = FileIdentity.of(linkDir);
            // delete while holding the lock: releasing first would let another process's cleanup delete the same folder concurrently
            try (java.nio.channels.FileChannel held = alive; Stream<Path> s = Files.list(linkDir)) {
                for (Path p : (Iterable<Path>) s::iterator) {
                    Files.deleteIfExists(p);
                }
                Files.deleteIfExists(linkDir);
            } finally {
                IN_USE.remove(key);
            }
        }
    }

    /** Returns the format requirements a stream can carry (the range the receiver may swap in when it satisfies requirements). */
    public static Set<String> formatRequirements() {
        return FORMAT_REQUIREMENTS;
    }

    /** Returns whether the requirement is one a stream can carry (the receiver checks against the same table). */
    public static boolean isFormatRequirement(String name) {
        return FORMAT_REQUIREMENTS.contains(name);
    }

    /** Returns the format requirements of the repository that the receiver needs to read the files, sorted and joined with commas. */
    public static String requirements(RepoLayout layout) {
        TreeSet<String> r = new TreeSet<>();
        for (String x : layout.requirements()) {
            if (FORMAT_REQUIREMENTS.contains(x)) {
                r.add(x);
            }
        }
        return String.join(",", r);
    }

    /** One file of the list: the entry and its source location in the store. */
    private record Listed(Entry entry, Path path, boolean phaseroots) {}

    /**
     * Fixes the list and sizes under the repository lock and makes the hard links. The lock is held only inside this call and is
     * released before returning. If {@code includePhaseroots} is true, phaseroots is placed in the list (whether the v2 writer uses it is chosen separately).
     *
     * @see #snapshot(RepoLayout, boolean, LockWait, LockedCheck, LockedCheck)
     */
    public static Snapshot snapshot(RepoLayout layout, boolean includePhaseroots, long lockWaitMillis) throws IOException {
        return snapshot(layout, includePhaseroots, lockWaitMillis, () -> { });
    }

    /** A check run inside the repository lock: the secret, internal and marker checks run under the same lock that fixes the list and sizes. */
    @FunctionalInterface
    public interface LockedCheck {
        /** Runs the check; throwing rejects the operation and releases the lock. */
        void run() throws IOException;
    }

    /** Like the three-argument overload; calls {@code check} after the lock is acquired and before the list is fixed (a rejection ends with an exception and the lock is released). */
    public static Snapshot snapshot(RepoLayout layout, boolean includePhaseroots, long lockWaitMillis, LockedCheck check)
            throws IOException {
        return snapshot(layout, includePhaseroots, lockWaitMillis, () -> { }, check);
    }

    /**
     * Same as above; calls {@code beforeLock} just before the repository lock is acquired (committing a stream clone takes only the
     * repository lock, so the {@code prelock} hook runs first; a rejection ends with an exception and nothing is acquired).
     */
    public static Snapshot snapshot(RepoLayout layout, boolean includePhaseroots, long lockWaitMillis, LockedCheck beforeLock,
            LockedCheck check) throws IOException {
        return snapshot(layout, includePhaseroots, LockWait.plain(lockWaitMillis), beforeLock, check);
    }

    /**
     * Fixes the list and sizes under the repository lock and makes the hard links; this is the main overload.
     *
     * @param layout the repository layout
     * @param includePhaseroots whether {@code phaseroots} is placed in the list
     * @param wait wait time, notice and cancellation of the repository lock wait
     * @param beforeLock run just before the lock is acquired
     * @param check run after the lock is acquired and before the list is fixed
     * @return the snapshot, which the caller must close
     * @throws IOException if a check rejects, the lock cannot be acquired (kind and cancellation come from {@code wait}), a
     *     store file is missing or shrinks, or the file system cannot make hard links
     * @implNote Order inside the lock: {@code check}, removal of stale snapshot folders, listing, creation of the folder with its
     *     locked marker, then one hard link per listed file. Any failure after the folder exists closes the snapshot, which
     *     removes the folder; the repository lock is always released in {@code finally}. Files are linked under sequence numbers
     *     because store file names can collide inside one folder. A link whose size is smaller than the listed size fails the call.
     */
    public static Snapshot snapshot(RepoLayout layout, boolean includePhaseroots, LockWait wait, LockedCheck beforeLock,
            LockedCheck check) throws IOException {
        Path store = layout.storeDir();
        beforeLock.run();
        RepoLock lock = wait.acquire(store.resolve("lock"), "lock");
        try {
            check.run();
            removeStaleSnapshots(layout); // under this lock: remove folders left by dead processes
            List<Listed> listed = collect(layout, includePhaseroots);
            Path dir = Files.createDirectory(store.resolve(SNAPSHOT_PREFIX + UUID.randomUUID().toString().substring(0, 8)));
            Object key = FileIdentity.of(dir);
            IN_USE.add(key);
            java.nio.channels.FileChannel alive;
            try {
                alive = java.nio.channels.FileChannel.open(dir.resolve(ALIVE), java.nio.file.StandardOpenOption.CREATE_NEW,
                        java.nio.file.StandardOpenOption.WRITE);
                lockMarker(alive);
            } catch (IOException e) {
                IN_USE.remove(key);
                Files.deleteIfExists(dir.resolve(ALIVE));
                Files.deleteIfExists(dir);
                throw e;
            }
            List<Item> items = new ArrayList<>();
            Snapshot snap = new Snapshot(items, requirements(layout), dir, alive);
            boolean ok = false;
            try {
                for (Listed l : listed) {
                    // source file names may collide within one folder, so link by sequence number instead of reusing the in-repository name
                    Path link = dir.resolve(Integer.toString(items.size()));
                    hardLink(link, l.path());
                    if (Files.size(link) < l.entry().size()) {
                        throw new IOException("a store file became shorter while listing");
                    }
                    items.add(new Item(l.entry(), link, l.phaseroots()));
                }
                ok = true;
            } finally {
                if (!ok) {
                    snap.close();
                }
            }
            return snap;
        } finally {
            lock.close();
        }
    }

    /** Prefix of snapshot folder names, and the marker file inside the folder whose file lock shows that the folder is in use. */
    public static final String SNAPSHOT_PREFIX = "hg4j-stream-";
    private static final String ALIVE = ".alive";
    /**
     * Snapshot folders this JVM is using (file identities). Cleanup never opens their marker: closing another channel of the same
     * file would release this process's OS lock and let another process delete the folder.
     */
    private static final Set<Object> IN_USE = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Locks the marker file. On a file system that cannot lock files (ENOLCK on NFS and the like) it continues without a lock:
     * cleanup cannot obtain the lock either and so does not delete, which keeps a folder in use (at the price that folders of dead processes are not removed automatically).
     */
    private static void lockMarker(java.nio.channels.FileChannel alive) throws IOException {
        java.nio.channels.FileLock lock;
        try {
            lock = alive.tryLock();
        } catch (java.nio.channels.ClosedChannelException e) {
            throw e;
        } catch (IOException e) {
            return;
        }
        if (lock == null) {
            alive.close();
            throw new IOException("cannot lock the stream snapshot marker");
        }
    }

    /**
     * Removes snapshot folders ({@code store/hg4j-stream-*}) left by dead processes. A snapshot in use holds the OS file lock of
     * the marker file in its folder (also when it belongs to this JVM), so a folder whose lock cannot be obtained is left alone.
     * Must be called while holding the repository lock (the same lock as snapshot creation, so it cannot meet a folder being created). Folders that cannot be removed are skipped.
     */
    public static void removeStaleSnapshots(RepoLayout layout) throws IOException {
        try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(layout.storeDir(), SNAPSHOT_PREFIX + "*")) {
            for (Path dir : ds) {
                if (!Files.isDirectory(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                Path marker = dir.resolve(ALIVE);
                try {
                    if (IN_USE.contains(FileIdentity.of(dir))) {
                        continue;
                    }
                } catch (IOException e) {
                    continue; // vanished in the meantime
                }
                try (java.nio.channels.FileChannel c = Files.exists(marker)
                        ? java.nio.channels.FileChannel.open(marker, java.nio.file.StandardOpenOption.WRITE) : null) {
                    java.nio.channels.FileLock l = c == null ? null : c.tryLock();
                    if (c != null && l == null) {
                        continue; // in use by another process
                    }
                    try (Stream<Path> s = Files.list(dir)) {
                        for (Path p : (Iterable<Path>) s::iterator) {
                            Files.deleteIfExists(p);
                        }
                    }
                    Files.deleteIfExists(dir);
                } catch (java.nio.channels.OverlappingFileLockException e) {
                    // in use by other code in this JVM (this library under another class loader)
                } catch (IOException e) {
                    // skip folders that cannot be removed
                }
            }
        }
    }

    /** The function that makes hard links. Replaced only by tests that simulate a file system without hard links. */
    @FunctionalInterface
    interface Linker {
        /** Makes {@code link} a hard link to {@code existing}. */
        void link(Path link, Path existing) throws IOException;
    }

    static volatile Linker linker = Files::createLink;

    /**
     * Holds a file as of listing time by a hard link. A file system without hard links (FAT and the like) or a ban on links
     * outside the repository ends with a clean error and no fallback: hard-link support is an installation requirement
     * (Mercurial 7.2 does not link but streams under the lock, so it has no such requirement). Never leaks an {@code Error} or an
     * unclassified runtime exception.
     */
    private static void hardLink(Path link, Path existing) throws IOException {
        try {
            linker.link(link, existing);
        } catch (UnsupportedOperationException | SecurityException e) {
            throw new IOException("the filesystem does not support hard links, which a stream clone snapshot needs", e);
        } catch (java.nio.file.FileAlreadyExistsException | java.nio.file.NoSuchFileException e) {
            throw e;
        } catch (java.nio.file.FileSystemException e) {
            throw new IOException("cannot hard-link a store file for a stream clone snapshot (" + e.getReason()
                    + "); the repository store must be on a filesystem that supports hard links", e);
        }
    }

    /**
     * Lists the files to send.
     *
     * @implNote Order: filelogs (for each name, the data file before the index file, in byte order of the name), phaseroots,
     *     manifest data then index, the manifest nodemap, the changelog nodemap, changelog data, changelog index. The changelog
     *     comes last. A missing file is skipped.
     */
    private static List<Listed> collect(RepoLayout layout, boolean includePhaseroots) throws IOException {
        List<Listed> out = new ArrayList<>();
        for (byte[] line : filelogLines(layout)) {
            byte[] v2 = v2Of(line);
            byte[] dLine = line.clone();
            dLine[dLine.length - 1] = 'd';
            byte[] d2 = v2.clone();
            d2[d2.length - 1] = 'd';
            addStoreFile(layout, out, dLine, d2, StorePathEncoder.encodeSuffixName(dLine, layout.storeLayout()));
            addStoreFile(layout, out, line, v2, StorePathEncoder.encodeSuffixName(line, layout.storeLayout()));
        }
        if (includePhaseroots) {
            addPlain(layout, out, "phaseroots", true); // after filelogs, before 00manifest; a length of 0 is included
        }
        addPlain(layout, out, "00manifest.d", false);
        addPlain(layout, out, "00manifest.i", false);
        addNodemap(layout, out, "00manifest");
        addNodemap(layout, out, "00changelog");
        addPlain(layout, out, "00changelog.d", false);
        addPlain(layout, out, "00changelog.i", false);
        return out;
    }

    /** The v2 name derived from a v1 name by removing the {@code .hg} suffix of directory components ({@code .i.hg}, {@code .d.hg}, {@code .hg.hg}). */
    private static byte[] v2Of(byte[] v1) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(v1.length);
        int start = 0;
        for (int i = 0; i < v1.length; i++) {
            if (v1[i] == '/') {
                int n = i - start;
                boolean suffixed = n >= 5 && v1[i - 3] == '.' && v1[i - 2] == 'h' && v1[i - 1] == 'g'
                        && (v1[i - 5] == '.' && (v1[i - 4] == 'i' || v1[i - 4] == 'd')
                                || n >= 6 && v1[i - 6] == '.' && v1[i - 5] == 'h' && v1[i - 4] == 'g');
                out.write(v1, start, suffixed ? n - 3 : n);
                out.write('/');
                start = i + 1;
            }
        }
        out.write(v1, start, v1.length - start);
        return out.toByteArray();
    }

    /** Adds a filelog file when it exists as a regular file; the size is the size at listing time. */
    private static void addStoreFile(RepoLayout layout, List<Listed> out, byte[] v1, byte[] v2, byte[] storeRelative)
            throws IOException {
        Path p = StoreFiles.resolve(layout, storeRelative);
        if (Files.isRegularFile(p)) {
            out.add(new Listed(new Entry(v1, v2, Files.size(p)), p, false));
        }
    }

    /** Adds a store file by plain name when it exists as a regular file. */
    private static void addPlain(RepoLayout layout, List<Listed> out, String name, boolean phaseroots) throws IOException {
        Path p = layout.storeDir().resolve(name);
        if (!Files.isRegularFile(p)) {
            return;
        }
        long size = Files.size(p);
        byte[] n = name.getBytes(StandardCharsets.ISO_8859_1);
        out.add(new Listed(new Entry(n, n, size), p, phaseroots));
    }

    /**
     * Adds the persistent-nodemap docket ({@code <base>.n}) and the data the docket points to ({@code <base>-<uid>.nd}).
     *
     * @throws IOException if the docket is too short, or its uid is empty or contains a path separator or NUL
     * @implNote The uid length is the second docket byte and the uid starts at offset 34; the checks keep a damaged docket from
     *     naming a file outside the store.
     */
    private static void addNodemap(RepoLayout layout, List<Listed> out, String base) throws IOException {
        Path docket = layout.storeDir().resolve(base + ".n");
        if (!Files.isRegularFile(docket)) {
            return;
        }
        byte[] d = Files.readAllBytes(docket);
        if (d.length < 34 || (d[1] & 0xff) + 34 > d.length) {
            throw new IOException("persistent nodemap docket is damaged");
        }
        String uid = new String(d, 34, d[1] & 0xff, StandardCharsets.ISO_8859_1);
        if (uid.isEmpty() || uid.contains("/") || uid.contains("\\") || uid.contains("\0")) {
            throw new IOException("persistent nodemap docket is damaged");
        }
        addPlain(layout, out, base + ".n", false);
        addPlain(layout, out, base + "-" + uid + ".nd", false);
    }

    /**
     * Index names of all filelogs (v1 style suffix names, in byte order).
     *
     * @implNote With an fncache the names come from it; without one, every changelog text is parsed and the touched files are
     *     collected, which reads the whole changelog and keeps the distinct names on the heap.
     */
    private static List<byte[]> filelogLines(RepoLayout layout) throws IOException {
        TreeSet<String> names = new TreeSet<>();
        if (layout.storeLayout().hasFncache()) {
            Fncache.forEachLine(layout, line -> {
                int n = line.length;
                if (n > 7 && line[n - 2] == '.' && line[n - 1] == 'i' && line[0] == 'd' && line[1] == 'a' && line[2] == 't'
                        && line[3] == 'a' && line[4] == '/') {
                    names.add(new String(line, StandardCharsets.ISO_8859_1));
                }
                return true;
            });
        } else {
            Revlog cl = Revlog.open(layout.storeDir().resolve("00changelog.i"), layout.storeDir().resolve("00changelog.d"));
            Set<String> seen = new HashSet<>();
            for (int r = 0; r < cl.count(); r++) {
                for (byte[] f : ChangesetCodec.parse(cl.rawText(r)).files()) {
                    if (seen.add(new String(f, StandardCharsets.ISO_8859_1))) {
                        names.add(new String(StorePathEncoder.fncacheLine(f, ".i"), StandardCharsets.ISO_8859_1));
                    }
                }
            }
        }
        List<byte[]> out = new ArrayList<>();
        for (String s : names) {
            out.add(s.getBytes(StandardCharsets.ISO_8859_1));
        }
        return out;
    }

    /**
     * Writes the answer of the wire command {@code stream_out} (status line {@code 0}). Markers are not carried.
     *
     * @param layout the repository layout
     * @param out the destination
     * @param lockWaitMillis how long to wait for the repository lock
     * @throws IOException if the lock, a file or the output fails
     */
    public static void streamOut(RepoLayout layout, OutputStream out, long lockWaitMillis) throws IOException {
        try (Snapshot s = snapshot(layout, false, lockWaitMillis)) {
            s.writeV1(out);
        }
    }

    /**
     * Server-side settings for a stream file.
     *
     * @param publishing {@code phases.publish}: if true, {@code phaseroots} is not sent
     * @param allowSecret {@code server.uncompressedallowsecret}: if true, the stream is served even when secret changesets exist
     */
    public record FilePolicy(boolean publishing, boolean allowSecret) {
        /** Value when no setting exists (the Mercurial default). */
        public static final FilePolicy DEFAULT = new FilePolicy(true, false);
    }

    /**
     * Writes a stream file ({@code HG20} with one {@code STREAM2} part). It cannot be produced for a repository that holds markers,
     * for one that has secret changesets without the allowing setting, or for one that has hidden phases (internal, archived).
     * The decision is made under the same repository lock that fixes the list; on rejection nothing is written. A non-publishing
     * repository sends {@code phaseroots}. No cache is sent. If sending fails, an {@code error:abort} part is emitted and no end marker is written.
     */
    public static void writeBundle(RepoLayout layout, Compression compression, OutputStream out, long lockWaitMillis)
            throws IOException {
        writeBundle(layout, compression, out, LockWait.plain(lockWaitMillis), FilePolicy.DEFAULT);
    }

    /**
     * Like {@link #writeBundle(RepoLayout, Compression, OutputStream, long)}; {@code wait} sets the notice and cancellation of the lock wait and {@code policy} the server settings.
     *
     * @throws BundleSpecException if secret changesets (without the allowing setting), hidden phases or obsolescence markers exist
     */
    public static void writeBundle(RepoLayout layout, Compression compression, OutputStream out, LockWait wait,
            FilePolicy policy) throws IOException {
        try (Snapshot s = snapshot(layout, !policy.publishing(), wait, () -> { }, () -> refuseHidden(layout, policy));
                Bundle2Writer w = Bundle2Writer.create(out, compression)) {
            try {
                s.writeV2Part(w, !policy.publishing());
                w.finish();
            } catch (IOException | RuntimeException e) {
                w.failAfter(e, "unexpected error: stream clone failed");
                throw e;
            }
        }
    }

    /**
     * The decision made inside the repository lock: looks at the current changelog, {@code phaseroots} and {@code obsstore} on disk.
     *
     * @throws BundleSpecException (marked as refusing secret) for a hidden phase (internal 96, archived 32), a secret phase
     *     without the allowing setting, or a non-empty marker store
     * @implNote Phases come from the effective phase of every root, so the check follows the same data the snapshot lists.
     */
    private static void refuseHidden(RepoLayout layout, FilePolicy policy) throws IOException {
        Path store = layout.storeDir();
        Revlog cl = Revlog.open(store.resolve("00changelog.i"), store.resolve("00changelog.d"));
        for (byte phase : PhaseRoots.effective(cl, store.resolve("phaseroots"))) {
            if (phase == 32 || phase == 96 || (phase == 2 && !policy.allowSecret())) {
                throw new BundleSpecException(
                        "stream data requested but server does not allow this feature (the client seems buggy)", true);
            }
        }
        try {
            if (Files.size(store.resolve("obsstore")) > 0) {
                throw new BundleSpecException(
                        "server has obsolescence markers, but client cannot receive them via stream clone", true);
            }
        } catch (NoSuchFileException e) {
            // no markers
        }
    }
}
