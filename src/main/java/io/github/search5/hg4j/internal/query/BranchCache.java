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
package io.github.search5.hg4j.internal.query;

import io.github.search5.hg4j.internal.dirstate.Dirstate;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.CreateModes;
import java.io.ByteArrayOutputStream;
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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * Cache of the head and branch tables of the scope that a server shows, stored in {@code .hg/cache/hg4j-branchcache}.
 *
 * <p>The writer is a command that changes the repository (after its commit point, while holding the write lock); the readers
 * are the server's {@code branchmap} and {@code heads} answers. Readers never write. If the key of the file is not exactly
 * equal to the current key, the file is ignored without an error.
 *
 * @implNote The file is private to this library; it is not Mercurial's own branch cache. Format: a magic line, the key
 *     ({@code idx}, {@code ctx}), counts, the global heads, the branches with their heads, and a final {@code end <SHA-256>}
 *     line that covers everything before it. Files above {@link #MAX_BYTES} (16 MiB) are neither read nor written, and any
 *     parse failure counts as a miss. The file is replaced atomically through a temporary file; if the file system cannot move
 *     atomically the write is skipped. Failures of {@link #refresh} are only logged at debug level and never change a command
 *     result.
 */
public final class BranchCache {
    /** Name of the cache file in {@code .hg/cache}. */
    public static final String FILE_NAME = "hg4j-branchcache";
    static final String TEMP_NAME = "hg4j-branchcache.tmp";
    /** Upper bound on the size of the file that is read or written. */
    static final long MAX_BYTES = 16L << 20;
    private static final int TAIL = 4096;
    private static final int ENTRY = 64;
    private static final String MAGIC = "hg4j-branchcache 1";
    private static final HexFormat HEX = HexFormat.of();
    private static final System.Logger LOG = System.getLogger(BranchCache.class.getName());

    private static final java.util.concurrent.atomic.AtomicInteger INCREMENTAL = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger FULL = new java.util.concurrent.atomic.AtomicInteger();

    private BranchCache() {}

    /** Test counter: number of incremental updates done by the write path. */
    public static int incrementalUpdates() {
        return INCREMENTAL.get();
    }

    /** Test counter: number of full recomputations done by the write path. */
    public static int fullUpdates() {
        return FULL.get();
    }

    /**
     * One head.
     *
     * @param rev revision number
     * @param node node bytes
     * @param closed {@code true} for a closing head; always {@code false} in the global head table
     */
    public record Head(int rev, byte[] node, boolean closed) {}

    /**
     * One branch.
     *
     * @param name name bytes (UTF-8)
     * @param heads heads in ascending revision order
     */
    public record Branch(byte[] name, List<Head> heads) {}

    /**
     * The value held by the cache.
     *
     * @param count number of revisions covered
     * @param nonVisible number of non-visible revisions among the first {@code count}
     * @param obsolete number of obsolete revisions among the first {@code count}; with {@code nonVisible} it lets an
     *     incremental update check that the hiding decisions are unchanged
     * @param heads global heads
     * @param branches branch table sorted by name
     */
    public record Data(int count, int nonVisible, int obsolete, List<Head> heads, List<Branch> branches) {}

    /**
     * Repository key.
     *
     * @param idx size of the changelog index (8 bytes) followed by its last entry (64 bytes)
     * @param ctx SHA-256 of the inputs that decide the visible scope (phase roots, bookmarks, requires, local tags, working
     *     directory parents and the tail of the obsstore)
     */
    public record Key(byte[] idx, byte[] ctx) {
        @Override
        public boolean equals(Object o) {
            return o instanceof Key k && Arrays.equals(idx, k.idx) && Arrays.equals(ctx, k.ctx);
        }

        @Override
        public int hashCode() {
            return 31 * Arrays.hashCode(idx) + Arrays.hashCode(ctx);
        }

        /** Both parts as one byte array, for use as a key of an in-process memo. */
        public byte[] joined() {
            byte[] out = Arrays.copyOf(idx, idx.length + ctx.length);
            System.arraycopy(ctx, 0, out, idx.length, ctx.length);
            return out;
        }

        long size() {
            return ByteBuffer.wrap(idx).getLong();
        }
    }

    // ---- key ----

    /**
     * Computes the key of the repository as it is now.
     *
     * @param layout repository layout
     * @return the key, or {@code null} if the repository cannot use the cache (an index that is not a v1 non-inline index, a
     *     transaction in progress, or an unreadable working directory parent)
     * @throws IOException on read failure
     */
    public static @Nullable Key key(RepoLayout layout) throws IOException {
        Path store = layout.storeDir();
        if (Files.exists(store.resolve("journal")) || Files.exists(store.resolve("00changelog.i.a"))
                || Files.exists(store.resolve("phaseroots.pending"))
                || Files.exists(RepoState.bookmarksFile(layout).resolveSibling("bookmarks.pending"))) {
            return null;
        }
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            return null;
        }
        byte[] idx = lastEntry(store.resolve("00changelog.i"));
        if (idx == null) {
            return null;
        }
        md.update(MAGIC.getBytes(StandardCharsets.US_ASCII));
        whole(store.resolve("phaseroots"), md);
        whole(RepoState.bookmarksFile(layout), md);
        whole(layout.hgDir().resolve("requires"), md);
        whole(layout.hgDir().resolve("localtags"), md);
        byte[][] parents;
        try {
            parents = Dirstate.readParents(layout);
        } catch (IOException e) {
            return null; // if the parents cannot be trusted, neither can the cache
        }
        for (byte[] p : parents) {
            md.update(p);
        }
        tail(store.resolve("obsstore"), md);
        return new Key(idx, md.digest());
    }

    /** Index size (8 bytes) and last entry (64 bytes); {@code null} if the index is not v1 non-inline or is empty. */
    private static byte @Nullable [] lastEntry(Path index) throws IOException {
        try (FileChannel ch = FileChannel.open(index, StandardOpenOption.READ)) {
            long size = ch.size();
            if (size < ENTRY || size % ENTRY != 0) {
                return null;
            }
            ByteBuffer head = ByteBuffer.allocate(4);
            readFully(ch, head, 0);
            int header = head.getInt(0);
            if ((header & 0xffff) != 1 || (header >>> 16) != 0) {
                return null;
            }
            ByteBuffer last = ByteBuffer.allocate(8 + ENTRY);
            last.putLong(size);
            ByteBuffer entry = ByteBuffer.allocate(ENTRY);
            readFully(ch, entry, size - ENTRY);
            last.put(entry.array());
            return last.array();
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    private static void whole(Path file, MessageDigest md) throws IOException {
        try {
            byte[] b = Files.readAllBytes(file);
            md.update((byte) 1);
            md.update(ByteBuffer.allocate(8).putLong(b.length).array());
            md.update(b);
        } catch (NoSuchFileException e) {
            md.update((byte) 0);
        }
    }

    private static void tail(Path file, MessageDigest md) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            int n = (int) Math.min(size, TAIL);
            ByteBuffer buf = ByteBuffer.allocate(n);
            readFully(ch, buf, size - n);
            md.update((byte) 1);
            md.update(ByteBuffer.allocate(8).putLong(size).array());
            md.update(buf.array());
        } catch (NoSuchFileException e) {
            md.update((byte) 0);
        }
    }

    private static void readFully(FileChannel ch, ByteBuffer buf, long pos) throws IOException {
        long p = pos;
        while (buf.hasRemaining()) {
            int r = ch.read(buf, p);
            if (r < 0) {
                throw new IOException("short read");
            }
            p += r;
        }
    }

    // ---- computation ----

    /**
     * Computes the value from scratch, without the cache; answers that do not use the cache are built from this as well.
     *
     * @param st repository state
     * @return the heads and branches of the default (non-secret) scope
     * @throws IOException on read failure
     */
    public static Data compute(RepoState st) throws IOException {
        Revlog cl = st.revlog();
        int n = cl.count();
        Query q = Query.of(st, io.github.search5.hg4j.HgScope.VISIBLE);
        Map<String, Branch> byName = new TreeMap<>();
        for (Query.BranchHeads b : q.branchHeads()) {
            List<Head> heads = new ArrayList<>(b.revs().length);
            for (int i = 0; i < b.revs().length; i++) {
                heads.add(new Head(b.revs()[i], cl.node(b.revs()[i]), b.closed()[i]));
            }
            byte[] name = b.name().getBytes(StandardCharsets.UTF_8);
            byName.put(new String(name, StandardCharsets.ISO_8859_1), new Branch(name, heads));
        }
        int[] counts = hiddenCounts(st, n);
        return new Data(n, counts[0], counts[1], globalHeads(st, n), sortedBranches(byName));
    }

    private static List<Head> globalHeads(RepoState st, int n) {
        Revlog cl = st.revlog();
        boolean[] hasChild = new boolean[n];
        for (int r = 0; r < n; r++) {
            if ((r & 4095) == 0) {
                StopCheck.poll();
            }
            if (st.isServed(r)) {
                int a = cl.p1(r);
                int b = cl.p2(r);
                if (a >= 0) {
                    hasChild[a] = true;
                }
                if (b >= 0) {
                    hasChild[b] = true;
                }
            }
        }
        List<Head> out = new ArrayList<>();
        for (int r = n - 1; r >= 0; r--) {
            if ((r & 4095) == 0) {
                StopCheck.poll();
            }
            if (st.isServed(r) && !hasChild[r]) {
                out.add(new Head(r, cl.node(r), false));
            }
        }
        return out;
    }

    private static int[] hiddenCounts(RepoState st, int upTo) {
        int nonVisible = 0;
        int obsolete = 0;
        for (int r = 0; r < upTo; r++) {
            if ((r & 4095) == 0) {
                StopCheck.poll();
            }
            if (!st.isServed(r)) {
                nonVisible++;
            }
            if (st.isObsolete(r)) {
                obsolete++;
            }
        }
        return new int[] {nonVisible, obsolete};
    }

    private static List<Branch> sortedBranches(Map<String, Branch> byName) {
        List<Branch> out = new ArrayList<>(byName.values());
        out.sort((a, b) -> Arrays.compareUnsigned(a.name(), b.name()));
        return out;
    }

    /**
     * Applies only the new revisions to the previous value {@code old} (built under the same {@code ctx}). Returns
     * {@code null} if the old value does not match the first part of the current repository; the caller then recomputes from
     * scratch.
     */
    static @Nullable Data update(RepoState st, Data old) throws IOException {
        Revlog cl = st.revlog();
        int n = cl.count();
        if (old.count() <= 0 || old.count() >= n) {
            return null;
        }
        for (Head h : old.heads()) {
            if (h.rev() >= old.count() || !Arrays.equals(cl.node(h.rev()), h.node())) {
                return null;
            }
        }
        for (Branch b : old.branches()) {
            for (Head h : b.heads()) {
                if (h.rev() >= old.count() || !Arrays.equals(cl.node(h.rev()), h.node())) {
                    return null;
                }
            }
        }
        int[] before = hiddenCounts(st, old.count());
        if (before[0] != old.nonVisible() || before[1] != old.obsolete()) {
            return null; // the visible scope changed (for example a pin to a then-unknown revision now matches)
        }
        // global heads
        TreeSet<Integer> gh = new TreeSet<>();
        Map<Integer, byte[]> nodes = new HashMap<>();
        for (Head h : old.heads()) {
            gh.add(h.rev());
            nodes.put(h.rev(), h.node());
        }
        List<Integer> fresh = new ArrayList<>();
        for (int r = old.count(); r < n; r++) {
            if ((r & 4095) == 0) {
                StopCheck.poll();
            }
            if (st.isServed(r)) {
                remove(gh, cl.p1(r));
                remove(gh, cl.p2(r));
                gh.add(r);
                nodes.put(r, cl.node(r));
            }
            if (st.isServed(r) && !st.isObsolete(r)) {
                fresh.add(r);
            }
        }
        List<Head> heads = new ArrayList<>();
        for (Integer r : gh.descendingSet()) {
            heads.add(new Head(r, nodes.get(r), false));
        }
        // branch table
        Map<String, TreeSet<Integer>> sets = new HashMap<>();
        Map<String, byte[]> names = new HashMap<>();
        Map<Integer, Head> info = new HashMap<>();
        for (Branch b : old.branches()) {
            String key = new String(b.name(), StandardCharsets.ISO_8859_1);
            names.put(key, b.name());
            TreeSet<Integer> set = new TreeSet<>();
            for (Head h : b.heads()) {
                set.add(h.rev());
                info.put(h.rev(), h);
            }
            sets.put(key, set);
        }
        Map<String, Boolean> touched = new HashMap<>();
        int[] revs = fresh.stream().mapToInt(Integer::intValue).toArray();
        Query q = Query.of(st, io.github.search5.hg4j.HgScope.VISIBLE);
        Query.RevBranches rb = q.revBranches(revs);
        for (int k = 0; k < revs.length; k++) {
            int r = revs[k];
            byte[] name = rb.names()[k].getBytes(StandardCharsets.UTF_8);
            String key = new String(name, StandardCharsets.ISO_8859_1);
            names.putIfAbsent(key, name);
            TreeSet<Integer> set = sets.computeIfAbsent(key, x -> new TreeSet<>());
            remove(set, cl.p1(r));
            remove(set, cl.p2(r));
            set.add(r);
            info.put(r, new Head(r, cl.node(r), rb.closes()[k]));
            touched.put(key, Boolean.TRUE);
        }
        Map<String, Branch> out = new TreeMap<>();
        for (Map.Entry<String, TreeSet<Integer>> e : sets.entrySet()) {
            TreeSet<Integer> set = e.getValue();
            if (touched.containsKey(e.getKey()) && set.size() > 1) {
                q.removeAncestors(set);
            }
            List<Head> hs = new ArrayList<>(set.size());
            for (int r : set) {
                hs.add(info.get(r));
            }
            out.put(e.getKey(), new Branch(names.get(e.getKey()), hs));
        }
        int[] counts = hiddenCounts(st, n);
        return new Data(n, counts[0], counts[1], heads, sortedBranches(out));
    }

    private static void remove(TreeSet<Integer> set, int rev) {
        if (rev >= 0) {
            set.remove(rev);
        }
    }

    // ---- reading the file ----

    private static Path file(RepoLayout layout) {
        return layout.hgDir().resolve("cache").resolve(FILE_NAME);
    }

    /**
     * Reads the cached value.
     *
     * @param layout repository layout
     * @param key the current key
     * @return the value, or {@code null} if the file is missing, has a different key, is too large or is damaged (ignored
     *     without an error)
     */
    public static @Nullable Data read(RepoLayout layout, Key key) {
        Parsed p = parseFile(layout);
        return p != null && p.key.equals(key) ? p.data : null;
    }

    record Parsed(Key key, Data data) {}

    private static @Nullable Parsed parseFile(RepoLayout layout) {
        Path f = file(layout);
        try {
            if (!Files.isRegularFile(f)) {
                return null;
            }
            long size = Files.size(f);
            if (size > MAX_BYTES) {
                return null;
            }
            return parse(Files.readAllBytes(f));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    static @Nullable Parsed parse(byte[] all) {
        try {
            return parseStrict(all);
        } catch (IllegalArgumentException | IndexOutOfBoundsException | NullPointerException e) {
            return null;
        }
    }

    private static @Nullable Parsed parseStrict(byte[] all) {
        // last line: `end <hash>\n`
        int endLine = lastLineStart(all);
        if (endLine < 0) {
            return null;
        }
        String end = new String(all, endLine, all.length - endLine, StandardCharsets.ISO_8859_1);
        if (!end.startsWith("end ") || !end.endsWith("\n") || end.length() != 4 + 64 + 1) {
            return null;
        }
        MessageDigest md = sha();
        if (md == null) {
            return null;
        }
        md.update(all, 0, endLine);
        if (!HEX.formatHex(md.digest()).equals(end.substring(4, 68))) {
            return null;
        }
        String[] lines = new String(all, 0, endLine, StandardCharsets.ISO_8859_1).split("\n", -1);
        int i = 0;
        if (!lines[i++].equals(MAGIC)) {
            return null;
        }
        String[] idxLine = lines[i++].split(" ", -1);
        if (idxLine.length != 3 || !idxLine[0].equals("idx") || idxLine[2].length() != 2 * ENTRY) {
            return null;
        }
        long size = Long.parseLong(idxLine[1]);
        byte[] idx = ByteBuffer.allocate(8 + ENTRY).putLong(size).put(HEX.parseHex(idxLine[2])).array();
        String[] ctxLine = lines[i++].split(" ", -1);
        if (ctxLine.length != 2 || !ctxLine[0].equals("ctx") || ctxLine[1].length() != 64) {
            return null;
        }
        byte[] ctx = HEX.parseHex(ctxLine[1]);
        int count = field(lines[i++], "count");
        int nonVisible = field(lines[i++], "nonvisible");
        int obsolete = field(lines[i++], "obsolete");
        int nHeads = field(lines[i++], "heads");
        if (count < 0 || nHeads < 0 || nHeads > lines.length - i || size != (long) count * ENTRY) {
            return null;
        }
        List<Head> heads = new ArrayList<>(nHeads);
        for (int k = 0; k < nHeads; k++) {
            heads.add(head(lines[i++], false, count));
        }
        int nBranches = field(lines[i++], "branches");
        if (nBranches < 0 || nBranches > lines.length - i) {
            return null;
        }
        List<Branch> branches = new ArrayList<>(nBranches);
        for (int b = 0; b < nBranches; b++) {
            String[] h = lines[i++].split(" ", -1);
            if (h.length != 3 || !h[0].equals("b")) {
                return null;
            }
            byte[] name = HEX.parseHex(h[1]);
            int k = Integer.parseInt(h[2]);
            if (k <= 0 || k > lines.length - i) {
                return null;
            }
            List<Head> hs = new ArrayList<>(k);
            for (int j = 0; j < k; j++) {
                hs.add(head(lines[i++], true, count));
            }
            branches.add(new Branch(name, hs));
        }
        if (i != lines.length - 1 || !lines[i].isEmpty()) {
            return null;
        }
        return new Parsed(new Key(idx, ctx), new Data(count, nonVisible, obsolete, heads, branches));
    }

    private static int lastLineStart(byte[] all) {
        if (all.length < 2 || all[all.length - 1] != '\n') {
            return -1;
        }
        int p = all.length - 2;
        while (p >= 0 && all[p] != '\n') {
            p--;
        }
        return p + 1;
    }

    private static int field(String line, String name) {
        String[] p = line.split(" ", -1);
        if (p.length != 2 || !p[0].equals(name)) {
            throw new IllegalArgumentException("field " + name);
        }
        return Integer.parseInt(p[1]);
    }

    private static Head head(String line, boolean withClosed, int count) {
        String[] p = line.split(" ", -1);
        if (p.length != (withClosed ? 3 : 2) || p[1].length() != 40) {
            throw new IllegalArgumentException("head");
        }
        int rev = Integer.parseInt(p[0]);
        if (rev < 0 || rev >= count) {
            throw new IllegalArgumentException("rev");
        }
        boolean closed = false;
        if (withClosed) {
            if (p[2].equals("c")) {
                closed = true;
            } else if (!p[2].equals("o")) {
                throw new IllegalArgumentException("flag");
            }
        }
        return new Head(rev, HEX.parseHex(p[1]), closed);
    }

    private static @Nullable MessageDigest sha() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            return null;
        }
    }

    // ---- writing the file ----

    static byte @Nullable [] serialize(Key key, Data d) {
        MessageDigest md = sha();
        if (md == null) {
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        StringBuilder sb = new StringBuilder();
        sb.append(MAGIC).append('\n');
        sb.append("idx ").append(key.size()).append(' ')
                .append(HEX.formatHex(key.idx(), 8, key.idx().length)).append('\n');
        sb.append("ctx ").append(HEX.formatHex(key.ctx())).append('\n');
        sb.append("count ").append(d.count()).append('\n');
        sb.append("nonvisible ").append(d.nonVisible()).append('\n');
        sb.append("obsolete ").append(d.obsolete()).append('\n');
        sb.append("heads ").append(d.heads().size()).append('\n');
        for (Head h : d.heads()) {
            sb.append(h.rev()).append(' ').append(HEX.formatHex(h.node())).append('\n');
        }
        sb.append("branches ").append(d.branches().size()).append('\n');
        for (Branch b : d.branches()) {
            sb.append("b ").append(HEX.formatHex(b.name())).append(' ').append(b.heads().size()).append('\n');
            for (Head h : b.heads()) {
                sb.append(h.rev()).append(' ').append(HEX.formatHex(h.node())).append(' ')
                        .append(h.closed() ? 'c' : 'o').append('\n');
            }
            if (sb.length() > MAX_BYTES) {
                return null;
            }
        }
        out.writeBytes(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        md.update(out.toByteArray());
        out.writeBytes(("end " + HEX.formatHex(md.digest()) + "\n").getBytes(StandardCharsets.ISO_8859_1));
        return out.size() > MAX_BYTES ? null : out.toByteArray();
    }

    /** Writes to a temporary file and replaces the cache atomically; the caller swallows failures. */
    private static boolean write(RepoLayout layout, byte[] bytes) throws IOException {
        Path dir = layout.hgDir().resolve("cache");
        boolean madeDir = !Files.isDirectory(dir);
        Files.createDirectories(dir);
        CreateModes modes = CreateModes.of(layout.storeDir());
        if (madeDir && modes != null) {
            modes.applyDir(dir);
        }
        Path tmp = dir.resolve(TEMP_NAME);
        try {
            Files.write(tmp, bytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
            if (modes != null) {
                modes.applyFile(tmp);
            }
            try {
                Files.move(tmp, dir.resolve(FILE_NAME), StandardCopyOption.ATOMIC_MOVE);
                return true;
            } catch (AtomicMoveNotSupportedException e) {
                Files.deleteIfExists(tmp); // no atomic replace on this file system: skip
                return false;
            }
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException | RuntimeException e) {
                // if it cannot be deleted, the next write overwrites it
            }
        }
    }

    /**
     * Updates the cache; called by the write path after the commit point while holding the write lock. No failure affects the
     * result of the command (failures are logged at debug level).
     *
     * @param repo repository that was just written
     */
    public static void refresh(OpenRepo repo) {
        try {
            refreshOrThrow(repo);
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "the branch cache was not updated", e);
        } catch (OutOfMemoryError e) {
            LOG.log(System.Logger.Level.DEBUG, "the branch cache was not updated: not enough memory");
        }
    }

    /** Outcome of {@link #warm}. */
    public enum Warm { /** The cache file did not exist and was created. */ CREATED, /** An existing file was replaced with a newer value. */ UPDATED, /** The file already matches the current key. */ UNCHANGED, /** The repository cannot use the cache right now, or the file could not be written. */ UNAVAILABLE }

    static void refreshOrThrow(OpenRepo repo) throws IOException {
        refreshState(repo);
    }

    static Warm refreshState(OpenRepo repo) throws IOException {
        if (repo.pending()) {
            return Warm.UNAVAILABLE;
        }
        RepoLayout layout = repo.layout();
        Key key = key(layout);
        if (key == null) {
            return Warm.UNAVAILABLE;
        }
        Parsed cur = parseFile(layout);
        if (cur != null && cur.key.equals(key)) {
            return Warm.UNCHANGED;
        }
        RepoState st = RepoState.of(repo);
        Data d = null;
        if (cur != null && Arrays.equals(cur.key.ctx(), key.ctx()) && cur.data.count() < st.revlog().count()) {
            d = update(st, cur.data);
        }
        if (d != null) {
            INCREMENTAL.incrementAndGet();
        } else {
            FULL.incrementAndGet();
            d = compute(st);
        }
        Key again = key(layout);
        if (again == null || !again.equals(key) || d.count() != key.size() / ENTRY) {
            return Warm.UNAVAILABLE; // the repository changed while computing: key and value no longer match, do not write
        }
        StopCheck.poll(); // if the deadline passed or the call was cancelled, write nothing
        byte[] bytes = serialize(key, d);
        if (bytes == null || !write(layout, bytes)) {
            return Warm.UNAVAILABLE;
        }
        return cur == null ? Warm.CREATED : Warm.UPDATED;
    }

    /**
     * Explicit warm-up called by the application: takes the write lock, passes the pending-transaction gate, and then creates or
     * updates the cache file. Unlike {@link #refresh}, a write failure is reported as {@code IOException}.
     *
     * @param repo repository
     * @param lockWaitMillis how long to wait for the write lock, in milliseconds
     * @param cancelled polled while waiting for the lock; when true the wait is abandoned
     * @return what happened to the file
     * @throws IOException if the lock cannot be taken, a pending transaction blocks writing, or writing fails
     * @implNote {@link Warm#UNAVAILABLE} means the repository cannot use the cache right now (a transaction in progress, an
     *     unsupported index, a change while computing, or a file that would exceed the size limit).
     */
    @SuppressWarnings("try")
    public static Warm warm(OpenRepo repo, long lockWaitMillis, java.util.function.BooleanSupplier cancelled) throws IOException {
        try (io.github.search5.hg4j.internal.txn.StoreLocks l =
                io.github.search5.hg4j.internal.txn.StoreLocks.acquireCancellable(repo.layout(), lockWaitMillis, cancelled)) {
            io.github.search5.hg4j.internal.txn.WriteGuard.check(repo.layout(), l.brokeStale());
            return refreshState(repo);
        }
    }

    /** Called by commands such as rollback and recover that finish outside the write lock: takes the lock again and updates the cache. */
    @SuppressWarnings("try")
    public static void refreshLocked(OpenRepo repo, long lockWaitMillis) {
        try (io.github.search5.hg4j.internal.txn.StoreLocks l =
                io.github.search5.hg4j.internal.txn.StoreLocks.acquire(repo.layout(), lockWaitMillis, null)) {
            refresh(repo);
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "the branch cache was not updated", e);
        }
    }
}
