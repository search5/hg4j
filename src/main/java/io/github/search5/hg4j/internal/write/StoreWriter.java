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

import io.github.search5.hg4j.internal.common.Chunks;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.store.StorePathEncoder;
import io.github.search5.hg4j.internal.txn.Transaction;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Adds revisions to revlogs inside one transaction and updates the {@code fncache}.
 *
 * <p>An index name is the logical path before store encoding: {@code 00changelog.i}, {@code 00manifest.i}, or
 * {@code data/<repository path>.i}. A repository path is bytes that need not be UTF-8, so the logical path text uses one
 * character per byte (ISO-8859-1). Build the index name of a file with {@link #fileIndex(byte[])}, which does not go through a
 * string encoding, so the bytes are never altered.
 *
 * @apiNote Safe to call from several threads (as when receiving changes in parallel); every operation works on one revlog at
 *     a time under that revlog's gate. Everything written belongs to the transaction: nothing becomes visible before the
 *     transaction commits, and an abort or rollback discards it. Writes can be cancelled through {@link #setCancel}, which ends
 *     the call with {@link io.github.search5.hg4j.errors.HgErrorKind#CANCELLED} and rolls the transaction back.
 * @implNote At most {@value #MAX_LIVE_FILELOGS} filelog writers are kept open at once (so at most about twice that many file
 *     descriptors); the least recently used one is retired, which closes its files, drops its remembered texts, and keeps only
 *     the first revision number it added. A retired revlog is reopened on demand and its added revisions are read back from the
 *     file already written. Writers that switched from inline to split storage hold publication state and are never retired
 *     ("pinned"); at most {@value #MAX_OPEN_PINNED} of those keep files open. The recent texts remembered by all writers are
 *     limited to 24 MiB in total, evicting the least recently used writer's texts first.
 */
public final class StoreWriter {
    private final Transaction tx;
    private final RepoLayout layout;
    private final Chunks.Method method;
    private final boolean generalDelta;
    private final boolean strictNodemap;
    /** Only for the layout without a store: refuses to append to a file whose name the file system folded. */
    private final @org.jspecify.annotations.Nullable FlatNameGuard names;
    /** Upper bound of filelog writers kept open at the same time (file descriptors stay below twice this number). */
    static final int MAX_LIVE_FILELOGS = 32;
    /** Writers of revlogs that are not filelogs, such as changelog and manifest; kept until the transaction ends. */
    private final Map<String, RevlogAppender> open = new LinkedHashMap<>();
    /** Open filelog writers in access order, least recently used first; the front is retired when the limit is exceeded. */
    private final LinkedHashMap<String, RevlogAppender> files = new LinkedHashMap<>(64, 0.75f, true);
    /** Filelog writers that switched to split storage and hold publication state; never retired. */
    private final Map<String, RevlogAppender> pinned = new LinkedHashMap<>();
    /** First revision number a retired filelog writer added in this transaction (one small value per file; reopened from the file written so far when needed again). */
    private final Map<String, Integer> retiredFirstNew = new java.util.HashMap<>();
    private boolean closeHooks;
    /** Upper bound of pinned (split-storage) filelog writers that keep their files open; beyond it only the least recently used one's files are closed. */
    static final int MAX_OPEN_PINNED = 16;
    private final LinkedHashSet<RevlogAppender> pinnedStreams = new LinkedHashSet<>();
    /** Lines to add to the fncache and the order of the entry that added each line (so that parallel receiving yields the same line order as sequential processing). */
    private final List<String> fncacheNotes = new ArrayList<>();
    private long[] fncacheOrder = new long[16];
    private boolean fncacheRegistered;
    private final ThreadLocal<long[]> entryOrder = ThreadLocal.withInitial(() -> new long[] {-1});

    /**
     * Tells the order of the entry that the calling thread is adding; it decides the order of fncache lines when several threads
     * process the received changes in parallel. Without it, all lines share one order and keep the order in which they were added.
     *
     * @param order position of the entry in the sequential order
     */
    public void setEntryOrder(long order) {
        entryOrder.get()[0] = order;
    }

    /**
     * Marks the start ({@code true}) and the end ({@code false}) of a phase in which several threads receive changes in parallel.
     * The transaction journal lines written in between follow the order given to {@link #setEntryOrder}, so {@code undo} sees the
     * same line order as with sequential processing.
     *
     * @param parallel {@code true} at the start of the parallel phase, {@code false} at its end
     */
    public void orderListsByEntry(boolean parallel) {
        tx.setLineOrder(parallel ? () -> entryOrder.get()[0] : null);
    }

    /** Fingerprints of (index name, node) of the file revisions added so far; present only after {@link #rememberFileRevisions()}, otherwise {@code null}. */
    private io.github.search5.hg4j.internal.common.@org.jspecify.annotations.Nullable NodeTable addedKeys;

    /**
     * Starts remembering, as a 20-byte fingerprint per revision, every file revision added from now on, for the final check of
     * receiving ({@link #hasFileRevision}).
     *
     * @implNote The check asks about files in alternation; remembering fingerprints avoids rereading retired revlogs each time.
     */
    public synchronized void rememberFileRevisions() {
        if (addedKeys == null) {
            addedKeys = new io.github.search5.hg4j.internal.common.NodeTable();
        }
    }

    private static byte[] revisionKey(String logicalIndex, byte[] node) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
            md.update(logicalIndex.getBytes(StandardCharsets.ISO_8859_1));
            md.update((byte) 0);
            md.update(node);
            return md.digest();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Records that one file revision was written. */
    synchronized void noteAdded(String logicalIndex, byte[] node) {
        if (addedKeys != null) {
            addedKeys.add(revisionKey(logicalIndex, node));
        }
    }

    /**
     * Tells whether a file revlog has a revision with the node, counting both existing revisions and those added by this
     * transaction.
     *
     * @param logicalIndex logical index name of the file revlog
     * @param node revision node
     * @return {@code true} if the revision exists
     * @throws IOException if the revlog cannot be read
     */
    public boolean hasFileRevision(String logicalIndex, byte[] node) throws IOException {
        synchronized (this) {
            if (addedKeys != null && addedKeys.find(revisionKey(logicalIndex, node)) >= 0) {
                return true;
            }
        }
        return find(logicalIndex, node) >= 0;
    }

    /** Lock for the state that this writer shares between threads (transaction, fncache lines, table of open revlogs). */
    Object lock() {
        return this;
    }

    /** Called before a revlog file is touched for the first time. */
    void checkName(java.nio.file.Path file) throws IOException {
        if (names != null) {
            names.check(file);
        }
    }

    /**
     * Creates a writer for a transaction, without strict nodemap checking.
     *
     * @param tx open transaction; all writes belong to it
     */
    public StoreWriter(Transaction tx) {
        this(tx, false);
    }

    /**
     * Creates a writer for a transaction.
     *
     * @param tx open transaction; all writes belong to it
     * @param strictNodemap strict nodemap mode of the environment: when on, node lookups in the changelog and manifest opened by
     *     this transaction are also cross-checked against the trie
     * @implNote The compression method is zstd when the repository has {@code revlog-compression-zstd} or
     *     {@code exp-compression-zstd}, otherwise zlib; general delta follows {@code generaldelta}. Publication of the added
     *     revisions is registered as a before-close step of the transaction.
     */
    public StoreWriter(Transaction tx, boolean strictNodemap) {
        this.strictNodemap = strictNodemap;
        this.tx = tx;
        this.layout = tx.layout();
        this.names = layout.storeLayout().hasStore() ? null : new FlatNameGuard(layout.storeDir());
        this.method = layout.has("revlog-compression-zstd") || layout.has("exp-compression-zstd") ? Chunks.Method.ZSTD
                : Chunks.Method.ZLIB;
        this.generalDelta = layout.has("generaldelta");
        tx.onPreClose(t -> preparePublications());
    }

    private boolean prepared;

    /**
     * Registers the publication of the revisions added so far, once before the transaction closes (a second call does nothing).
     * The calling operation may call it early so that a {@code pretxncommit} hook sees the new revisions through
     * {@code HG_PENDING}.
     *
     * @throws IOException if streams cannot be closed or a publication cannot be registered
     * @implNote Also registers the persistent nodemap docket of the changelog and of a split root manifest.
     */
    public void preparePublications() throws IOException {
        if (prepared) {
            return;
        }
        prepared = true;
        for (RevlogAppender a : allLive()) {
            a.closeStreams();
            a.registerPublication();
        }
        for (RevlogAppender a : open.values()) {
            if (a.isChangelog()) {
                NodemapWriter.register(tx, layout, "00changelog", a.snapshot(), a.newNodes());
            } else if (a.isSplitRootManifest()) {
                NodemapWriter.register(tx, layout, "00manifest", a.snapshot(), a.newNodes());
            }
        }
    }

    /**
     * Intermediate preparation so that hooks run before close can see the revisions added so far (a {@code pretxnchangegroup}
     * hook per changegroup part). It closes open write streams, registers the changelog publication, and allows the pending
     * index to be rebuilt.
     *
     * @throws IOException if streams cannot be closed or a publication cannot be registered
     * @apiNote May be called any number of times, and more revisions may be received afterwards. The nodemap docket is
     *     published only once, by the final {@link #preparePublications()}. After the final call this method does nothing.
     */
    public void prepareInterim() throws IOException {
        if (prepared) {
            return;
        }
        for (RevlogAppender a : allLive()) {
            a.closeStreams();
            a.registerPublication();
        }
    }

    /** Every writer that is open now, in transaction order (changelog and manifest come first). */
    private synchronized List<RevlogAppender> allLive() {
        List<RevlogAppender> all = new ArrayList<>(open.size() + files.size() + pinned.size());
        all.addAll(open.values());
        all.addAll(files.values());
        all.addAll(pinned.values());
        return all;
    }

    /** Registers once that open write files are closed when the transaction closes or aborts. */
    void registerCloseHooks() {
        synchronized (this) {
            if (closeHooks) {
                return;
            }
            closeHooks = true;
        }
        synchronized (lock()) {
            tx.onPreClose(t -> closeAllStreams());
            tx.onAbort(t -> closeAllStreams());
        }
    }

    private void closeAllStreams() throws IOException {
        IOException first = null;
        for (RevlogAppender a : allLive()) {
            try {
                a.closeStreams();
            } catch (IOException e) {
                first = first == null ? e : first;
            }
        }
        if (first != null) {
            throw first;
        }
    }

    /** The writer switched to split storage and holds publication state: moves it out of the table of retirable writers. */
    synchronized void pin(RevlogAppender a) {
        if (files.get(a.logical) == a) {
            files.remove(a.logical);
            pinned.put(a.logical, a);
        }
    }

    /** Called after the pending files were shown to a hook and before more revisions are received: the pending index is rebuilt before the next hook. */
    public void invalidatePending() {
        for (RevlogAppender a : allLive()) {
            a.resetPending();
        }
    }

    /**
     * Returns the logical index name of the filelog of a file.
     *
     * @param repoPath repository path as the original bytes
     * @return {@code data/<path>.i}, one character per byte
     */
    public static String fileIndex(byte[] repoPath) {
        return "data/" + new String(repoPath, StandardCharsets.ISO_8859_1) + ".i";
    }

    /** Inverse of {@link #fileIndex(byte[])}: the repository path bytes of a logical name ({@code data/<path>.i}). */
    static byte[] repoPathOf(String fileIndex) {
        return fileIndex.substring(5, fileIndex.length() - 2).getBytes(StandardCharsets.ISO_8859_1);
    }

    /** Total limit of recent texts remembered by all open revlogs; protects the heap in a large receive that opens hundreds of revlogs. */
    private static final long RECENT_BUDGET = 24L << 20;
    private final java.util.LinkedHashSet<RevlogAppender> recentOrder = new java.util.LinkedHashSet<>();
    private long recentTotal;

    /** One revlog's remembered texts now total {@code bytes} (an absolute value; texts of another thread's revlog can be dropped safely even while that thread writes). When the total exceeds the limit, the least recently used revlogs' texts are dropped first. */
    synchronized void recentChanged(RevlogAppender a, long bytes) {
        recentTotal += bytes - a.recentAccounted;
        a.recentAccounted = bytes;
        recentOrder.remove(a);
        recentOrder.add(a);
        if (recentTotal <= RECENT_BUDGET) {
            return;
        }
        var it = recentOrder.iterator();
        while (it.hasNext() && recentTotal > RECENT_BUDGET) {
            RevlogAppender o = it.next();
            if (o == a) {
                continue;
            }
            recentTotal -= o.recentAccounted;
            o.recentAccounted = 0;
            o.dropRecent();
            it.remove();
        }
    }

    Transaction transaction() {
        return tx;
    }

    boolean strictNodemap() {
        return strictNodemap;
    }

    RepoLayout layout() {
        return layout;
    }

    private java.util.function.@org.jspecify.annotations.Nullable BooleanSupplier cancel;

    /**
     * Sets the cancellation signal that is polled periodically while a large text is streamed in (hashing, compression and delta
     * computation of {@link #addRevisionFromFile}). When it returns {@code true}, the call ends at once with
     * {@link io.github.search5.hg4j.errors.HgErrorKind#CANCELLED} and the transaction is rolled back.
     *
     * @param cancel the signal, or {@code null} for none
     */
    public void setCancel(java.util.function.@org.jspecify.annotations.Nullable BooleanSupplier cancel) {
        this.cancel = cancel;
    }

    /** Polls the cancellation signal, if any. */
    void checkCancelled() throws IOException {
        if (cancel != null && cancel.getAsBoolean()) {
            throw new io.github.search5.hg4j.internal.txn.TxnException(io.github.search5.hg4j.errors.HgErrorKind.CANCELLED, "cancelled");
        }
    }

    /** Wraps an input so that cancellation is polled after every 4 MiB read. */
    java.io.InputStream cancellable(java.io.InputStream in) {
        if (cancel == null) {
            return in;
        }
        return new java.io.FilterInputStream(in) {
            private long since;

            private void tick(long n) throws IOException {
                since += n;
                if (since >= (4 << 20)) {
                    since = 0;
                    checkCancelled();
                }
            }

            @Override
            public int read() throws IOException {
                int b = super.read();
                if (b >= 0) {
                    tick(1);
                }
                return b;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                int n = super.read(b, off, len);
                if (n > 0) {
                    tick(n);
                }
                return n;
            }

            @Override
            public long transferTo(java.io.OutputStream out) throws IOException {
                byte[] buf = new byte[1 << 16];
                long total = 0;
                int n;
                while ((n = read(buf)) >= 0) {
                    out.write(buf, 0, n);
                    total += n;
                }
                return total;
            }
        };
    }

    /** Wraps an output so that cancellation is polled after every 4 MiB written. */
    java.io.OutputStream cancellable(java.io.OutputStream out) {
        if (cancel == null) {
            return out;
        }
        return new java.io.FilterOutputStream(out) {
            private long since;

            private void tick(long n) throws IOException {
                since += n;
                if (since >= (4 << 20)) {
                    since = 0;
                    checkCancelled();
                }
            }

            @Override
            public void write(int b) throws IOException {
                out.write(b);
                tick(1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                out.write(b, off, len);
                tick(len);
            }
        };
    }

    Chunks.Method method() {
        return method;
    }

    boolean generalDelta() {
        return generalDelta;
    }

    private CompressionLevels levels = CompressionLevels.DEFAULT;

    /**
     * Sets the compression levels for new chunks; call it to apply the values read from {@code storage.revlog.zlib.level} and
     * {@code storage.revlog.zstd.level}. Without a call the defaults apply.
     *
     * @param levels levels to use
     */
    public void setLevels(CompressionLevels levels) {
        this.levels = levels;
    }

    CompressionLevels levels() {
        return levels;
    }

    /** Tells whether the repository has the {@code delta-info-revlog} requirement; if so, new revlog headers get the info bit. */
    boolean deltaInfo() {
        return layout.has("delta-info-revlog");
    }

    private synchronized @org.jspecify.annotations.Nullable RevlogAppender live(String logicalIndex) {
        RevlogAppender a = open.get(logicalIndex);
        if (a == null) {
            a = files.get(logicalIndex); // refreshes the access order
        }
        return a != null ? a : pinned.get(logicalIndex);
    }

    private synchronized RevlogAppender appender(String logicalIndex) throws IOException {
        RevlogAppender a = live(logicalIndex);
        if (a != null) {
            return a;
        }
        boolean filelog = logicalIndex.startsWith("data/");
        if (filelog) {
            trimFiles(MAX_LIVE_FILELOGS - 1);
        }
        Integer firstNew = retiredFirstNew.get(logicalIndex);
        a = new RevlogAppender(this, logicalIndex, firstNew == null ? -1 : firstNew);
        if (a.isFilelog()) {
            files.put(logicalIndex, a);
        } else {
            open.put(logicalIndex, a);
        }
        return a;
    }

    /**
     * Retires the least recently used filelog writers until at most {@code keep} remain: open files are closed and remembered
     * texts are dropped, and when this transaction added revisions only the first revision number is kept (the revisions are
     * already in the file and are visible after reopening). Writers in use by another thread are skipped.
     */
    private void trimFiles(int keep) throws IOException {
        if (files.size() <= keep) {
            return;
        }
        var it = files.entrySet().iterator();
        while (files.size() > keep && it.hasNext()) {
            var e = it.next();
            RevlogAppender v = e.getValue();
            if (!v.gate.tryLock()) {
                continue;
            }
            try {
                if (v.retired) {
                    it.remove();
                    continue;
                }
                if (!v.evictable()) {
                    continue;
                }
                v.retire();
                it.remove();
                recentTotal -= v.recentAccounted;
                v.recentAccounted = 0;
                recentOrder.remove(v);
                if (v.wrote()) {
                    retiredFirstNew.put(e.getKey(), v.firstNewRev());
                }
            } finally {
                v.gate.unlock();
            }
        }
    }

    /** Tells whether this transaction ever opened a writer for the revlog, including retired ones. */
    private synchronized boolean touched(String logicalIndex) {
        return open.containsKey(logicalIndex) || files.containsKey(logicalIndex) || pinned.containsKey(logicalIndex)
                || retiredFirstNew.containsKey(logicalIndex);
    }

    /** Runs an operation on one writer: it locks the writer so that no other thread retires it meanwhile, and gets the writer again if it was already retired. */
    private <T> T use(String logicalIndex, AppenderOp<T> op) throws IOException {
        while (true) {
            RevlogAppender a = appender(logicalIndex);
            a.gate.lock();
            try {
                if (!a.retired) {
                    T result = op.apply(a);
                    if (a.isPinned()) {
                        limitPinnedStreams(a);
                    }
                    return result;
                }
            } finally {
                a.gate.unlock();
            }
        }
    }

    /** Makes {@code a} the most recent and, when more pinned filelog writers than the limit keep files open, closes the files of the oldest (the next write reopens them). */
    private synchronized void limitPinnedStreams(RevlogAppender a) throws IOException {
        pinnedStreams.remove(a);
        pinnedStreams.add(a);
        var it = pinnedStreams.iterator();
        while (pinnedStreams.size() > MAX_OPEN_PINNED && it.hasNext()) {
            RevlogAppender v = it.next();
            if (v == a || !v.gate.tryLock()) {
                continue;
            }
            try {
                v.releaseStreams();
                it.remove();
            } finally {
                v.gate.unlock();
            }
        }
    }

    @FunctionalInterface
    private interface AppenderOp<T> {
        T apply(RevlogAppender a) throws IOException;
    }

    /**
     * Returns the number of revisions including those added by this transaction so far.
     *
     * @param logicalIndex logical index name of the revlog
     * @return revision count
     * @throws IOException if the revlog cannot be opened
     */
    public int count(String logicalIndex) throws IOException {
        return use(logicalIndex, a -> a.count());
    }

    /**
     * Returns the node of a revision.
     *
     * @param logicalIndex logical index name of the revlog
     * @param rev revision number
     * @return the node
     * @throws IOException if the revlog cannot be read
     */
    public byte[] node(String logicalIndex, int rev) throws IOException {
        return use(logicalIndex, a -> a.nodeOf(rev));
    }

    /**
     * Returns the stored text of a revision added by this transaction.
     *
     * @param logicalIndex logical index name of the revlog
     * @param node revision node
     * @return the stored text, or {@code null} if the revision was not added by this transaction, belongs to the changelog, or is
     *     too large to keep; a text that was evicted from memory is rebuilt from the file written so far
     * @throws IOException if the revlog cannot be read
     */
    public byte @org.jspecify.annotations.Nullable [] addedText(String logicalIndex, byte[] node) throws IOException {
        if (!touched(logicalIndex)) {
            return null;
        }
        return use(logicalIndex, a -> a.addedText(node));
    }

    /**
     * Returns the full text length recorded in the index for a node, covering existing revisions and those added by this
     * transaction.
     *
     * @param logicalIndex logical index name of the revlog
     * @param node revision node
     * @return the length in bytes, or -1 if there is no such revision
     * @throws IOException if the revlog cannot be read
     */
    public long fullLength(String logicalIndex, byte[] node) throws IOException {
        return use(logicalIndex, a -> a.fullLengthOfNode(node));
    }

    /**
     * Streams the stored text of a revision into {@code out}, covering existing revisions and those added by this transaction.
     *
     * @param logicalIndex logical index name of the revlog
     * @param node revision node
     * @param out receives the text
     * @return {@code false} if there is no such revision (nothing is written)
     * @throws IOException if reading or writing fails
     * @apiNote The changelog cannot read revisions added by the current transaction. During a transaction, use this method
     *     instead of opening the index file directly: the new index of a revlog that switched to split storage stays in a
     *     temporary file until publication.
     */
    public boolean copyText(String logicalIndex, byte[] node, OutputStream out) throws IOException {
        return use(logicalIndex, a -> a.copyText(node, out));
    }

    /**
     * Returns the nodes of the revisions that this transaction added to the revlog.
     *
     * @param logicalIndex logical index name of the revlog
     * @return the nodes in revision order, as a read-only view that copies on every read; empty if the revlog was not opened
     *     (no writer is created just to look)
     * @throws java.io.UncheckedIOException if the revlog cannot be read
     */
    public List<byte[]> addedNodes(String logicalIndex) {
        if (!touched(logicalIndex)) {
            return List.of(); // not opened means nothing was added (do not create a writer just to look)
        }
        try {
            return use(logicalIndex, a -> a.newNodes());
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /**
     * Finds the revision number of a node.
     *
     * @param logicalIndex logical index name of the revlog
     * @param node revision node
     * @return the revision number, or -1 if there is none
     * @throws IOException if the revlog cannot be read
     */
    public int find(String logicalIndex, byte[] node) throws IOException {
        return use(logicalIndex, a -> a.find(node));
    }

    /**
     * Adds a revision.
     *
     * @param logicalIndex logical index name of the revlog
     * @param text stored text, including the metadata header
     * @param p1 first parent revision number, or -1
     * @param p2 second parent revision number, or -1
     * @param linkrev changelog revision that introduces this revision
     * @return the node of the revision; if it already exists nothing is written and its node is returned
     * @throws IOException if writing fails or the transaction is cancelled
     */
    public byte[] addRevision(String logicalIndex, byte[] text, int p1, int p2, int linkrev) throws IOException {
        return use(logicalIndex, a -> a.add(text, p1, p2, linkrev));
    }

    /**
     * Adds an externally stored (LFS) revision.
     *
     * @param logicalIndex logical index name of the revlog
     * @param node node of the real content including its header, not of the pointer
     * @param raw stored text, that is the pointer
     * @param p1 first parent revision number, or -1
     * @param p2 second parent revision number, or -1
     * @param linkrev changelog revision that introduces this revision
     * @return the node; if it already exists nothing is written
     * @throws IOException if writing fails
     * @implNote The index entry gets the {@code 0x2000} (external storage) flag and the pointer is written as a full text.
     */
    public byte[] addExternalRevision(String logicalIndex, byte[] node, byte[] raw, int p1, int p2, int linkrev) throws IOException {
        return use(logicalIndex, a -> a.addExternal(node, raw, io.github.search5.hg4j.internal.revlog.Revlog.FLAG_EXTSTORED, p1,
                p2, linkrev));
    }

    /**
     * Adds a received revision.
     *
     * @param logicalIndex logical index name of the revlog
     * @param node node chosen by the sender
     * @param text stored text
     * @param p1 first parent revision number, or -1
     * @param p2 second parent revision number, or -1
     * @param linkrev changelog revision that introduces this revision
     * @param flags revision flags; when not 0 the caller has already checked them
     * @return the node; if it already exists nothing is written
     * @throws IOException if writing fails
     */
    public byte[] addReceived(String logicalIndex, byte[] node, byte[] text, int p1, int p2, int linkrev, int flags)
            throws IOException {
        return use(logicalIndex, a -> a.addNode(node, text, p1, p2, linkrev, flags));
    }

    /**
     * Same as {@link #addReceived(String, byte[], byte[], int, int, int, int)} and also passes the received delta, which the
     * caller has already applied to {@code deltaBase} and verified to give {@code text}.
     *
     * @param logicalIndex logical index name of the revlog
     * @param node node chosen by the sender
     * @param text stored text
     * @param p1 first parent revision number, or -1
     * @param p2 second parent revision number, or -1
     * @param linkrev changelog revision that introduces this revision
     * @param flags revision flags
     * @param deltaBase text that the received delta applies to
     * @param delta received delta
     * @return the node; if it already exists nothing is written
     * @throws IOException if writing fails
     * @implNote When the base equals the stored candidate and the delta is short and well formed, it is stored as it is instead
     *     of being computed again. Only the candidate computation is saved; if the received delta differs from what this
     *     library would compute, the received one is stored.
     */
    public byte[] addReceived(String logicalIndex, byte[] node, byte[] text, int p1, int p2, int linkrev, int flags,
            byte[] deltaBase, byte[] delta) throws IOException {
        return use(logicalIndex, a -> a.addNode(node, text, p1, p2, linkrev, flags, deltaBase, delta));
    }

    /**
     * Adds a large text from a file, streaming it without holding the whole text on the heap.
     *
     * @param logicalIndex logical index name of the revlog
     * @param text file holding the stored text
     * @param length length of the stored text in bytes
     * @param p1 first parent revision number, or -1
     * @param p2 second parent revision number, or -1
     * @param linkrev changelog revision that introduces this revision
     * @return the node; if it already exists nothing is written
     * @throws IOException if reading or writing fails, or the transaction is cancelled
     */
    public byte[] addRevisionFromFile(String logicalIndex, Path text, long length, int p1, int p2, int linkrev)
            throws IOException {
        return addRevisionFromFile(logicalIndex, text, length, p1, p2, linkrev, null, null);
    }

    /**
     * Same as {@link #addRevisionFromFile(String, Path, long, int, int, int)} and also passes a received delta as
     * {@link #addReceived} does.
     *
     * @param logicalIndex logical index name of the revlog
     * @param text file holding the stored text
     * @param length length of the stored text in bytes
     * @param p1 first parent revision number, or -1
     * @param p2 second parent revision number, or -1
     * @param linkrev changelog revision that introduces this revision
     * @param deltaBase text that the received delta applies to, or {@code null} (then {@code delta} is also {@code null})
     * @param delta received delta, or {@code null}
     * @return the node; if it already exists nothing is written
     * @throws IOException if reading or writing fails, or the transaction is cancelled
     */
    public byte[] addRevisionFromFile(String logicalIndex, Path text, long length, int p1, int p2, int linkrev,
            byte @org.jspecify.annotations.Nullable [] deltaBase, byte @org.jspecify.annotations.Nullable [] delta) throws IOException {
        return addRevisionFromFile(logicalIndex, text, length, p1, p2, linkrev, deltaBase, delta, null);
    }

    /**
     * Same as above; if the caller already computed the node from the text and the two parents and passes it, the large text is
     * not hashed again.
     *
     * @param logicalIndex logical index name of the revlog
     * @param text file holding the stored text
     * @param length length of the stored text in bytes
     * @param p1 first parent revision number, or -1
     * @param p2 second parent revision number, or -1
     * @param linkrev changelog revision that introduces this revision
     * @param deltaBase text that the received delta applies to, or {@code null}
     * @param delta received delta, or {@code null}
     * @param knownNode node already computed by the caller, or {@code null}
     * @return the node; if it already exists nothing is written
     * @throws IOException if reading or writing fails, or the transaction is cancelled
     */
    public byte[] addRevisionFromFile(String logicalIndex, Path text, long length, int p1, int p2, int linkrev,
            byte @org.jspecify.annotations.Nullable [] deltaBase, byte @org.jspecify.annotations.Nullable [] delta,
            byte @org.jspecify.annotations.Nullable [] knownNode) throws IOException {
        return use(logicalIndex, a -> a.addFile(text, length, p1, p2, linkrev, deltaBase, delta, knownNode));
    }

    /**
     * Same as {@link #addRevisionFromFile} but reads the text from a reopenable {@link TextSource} instead of a file: no
     * temporary file is made and the whole text is not held on the heap.
     *
     * @param logicalIndex logical index name of the revlog
     * @param text source of the stored text; it is opened more than once and must return the same bytes each time
     * @param length length of the stored text in bytes
     * @param p1 first parent revision number, or -1
     * @param p2 second parent revision number, or -1
     * @param linkrev changelog revision that introduces this revision
     * @param knownNode node already computed by the caller, which spares hashing the large text again, or {@code null}
     * @return the node; if it already exists nothing is written
     * @throws IOException if reading or writing fails, or the transaction is cancelled
     */
    public byte[] addRevisionStream(String logicalIndex, TextSource text, long length, int p1, int p2, int linkrev,
            byte @org.jspecify.annotations.Nullable [] knownNode) throws IOException {
        return use(logicalIndex, a -> a.addStream(text, length, p1, p2, linkrev, null, null, knownNode));
    }

    void noteNewIndex(String logicalIndex) {
        note(logicalIndex, ".i");
    }

    void noteNewData(String logicalIndex) {
        note(logicalIndex, ".d");
    }

    private synchronized void note(String logicalIndex, String ext) {
        if (!layout.storeLayout().hasFncache() || !logicalIndex.startsWith("data/")) {
            return;
        }
        byte[] repoPath = repoPathOf(logicalIndex);
        if (fncacheNotes.size() == fncacheOrder.length) {
            fncacheOrder = java.util.Arrays.copyOf(fncacheOrder, fncacheOrder.length * 2);
        }
        fncacheOrder[fncacheNotes.size()] = entryOrder.get()[0];
        fncacheNotes.add(new String(StorePathEncoder.fncacheLine(repoPath, ext), StandardCharsets.ISO_8859_1));
        if (!fncacheRegistered) {
            fncacheRegistered = true;
            tx.addPublication(Transaction.ORDER_FNCACHE, this::publishFncache, null);
        }
    }

    /** Collects the lines by entry order and, within one order, by the order of addition; a repeated line keeps only its first place. */
    private synchronized Set<String> orderedFncacheLines() {
        Integer[] idx = new Integer[fncacheNotes.size()];
        for (int i = 0; i < idx.length; i++) {
            idx[i] = i;
        }
        java.util.Arrays.sort(idx, java.util.Comparator.comparingLong(i -> fncacheOrder[i])); // stable sort
        Set<String> out = new LinkedHashSet<>();
        for (int i : idx) {
            out.add(fncacheNotes.get(i));
        }
        return out;
    }

    /**
     * Appends the collected lines to {@code fncache} through a temporary file moved over the target, after the original has been
     * backed up for the transaction. A missing final newline in the existing file is added first.
     */
    private void publishFncache() throws IOException {
        tx.backup("", "fncache");
        Path target = tx.storeFile("fncache");
        Path temp = tx.newTemp("", "fncache.tmp");
        List<byte[]> lines = new ArrayList<>();
        for (String l : orderedFncacheLines()) {
            lines.add(l.getBytes(StandardCharsets.ISO_8859_1));
        }
        try (OutputStream out = new FileOutputStream(temp.toFile())) {
            boolean endsWithNewline = true;
            if (Files.exists(target)) {
                try (InputStream in = Files.newInputStream(target)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        endsWithNewline = buf[n - 1] == '\n';
                    }
                }
            }
            if (!endsWithNewline) {
                out.write('\n');
            }
            for (byte[] l : lines) {
                out.write(l);
                out.write('\n');
            }
        }
        tx.moveOnto(temp, target);
    }
}
