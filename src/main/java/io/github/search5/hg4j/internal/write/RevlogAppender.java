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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.common.Chunks;
import io.github.search5.hg4j.internal.common.DeltaCodec;
import io.github.search5.hg4j.internal.common.FileLinks;
import io.github.search5.hg4j.internal.compress.ZstdCodec;
import io.github.search5.hg4j.internal.revlog.NodeHash;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.txn.Transaction;
import io.github.search5.hg4j.internal.txn.TxnException;
import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Appends revisions to one revlog inside a transaction.
 *
 * <p>For a split revlog, the chunk is written to {@code .d} first and the index entry to {@code .i} afterwards, so a crash never
 * leaves an index entry that points at missing data. For an inline revlog, entry and chunk are written together. An inline revlog
 * is split into {@code .i} and {@code .d} once the sum of the chunk lengths reaches 131072 bytes. The changelog index is not
 * written entry by entry: it is published in one step when the transaction closes.
 *
 * @apiNote Not thread safe by itself: callers hold {@link #gate} while using it, which also keeps {@link StoreWriter} from
 *     retiring it meanwhile. Failures use {@link TxnException} with {@link HgErrorKind#CORRUPT} (parent not in the revlog, unreadable
 *     revision just written), {@link HgErrorKind#TOO_BIG} (revision too large for the format),
 *     {@link HgErrorKind#UNSUPPORTED_REQUIREMENT} (flags or external revisions in a version 0 revlog). A node that already exists is
 *     never written twice.
 * @implNote Storage choice for a new revision: candidate delta bases are the parents and the previous revision with general delta,
 *     otherwise only the previous revision. A delta is used only if it is smaller than the full text, the delta chain stays within
 *     {@value #MAX_CHAIN_DELTAS} deltas and twice the text length in stored bytes. Changelog revisions, empty texts, the first
 *     revision, and revisions with external or censored flags are always stored as full texts. Texts above
 *     {@value #IN_MEMORY_LIMIT} bytes are never held on the heap whole: their deltas are built from streams and full texts are
 *     compressed while streaming. Revisions added in this transaction are remembered (at most 128 revisions and 16 MiB per
 *     revlog) so that the next revision can be delta-compressed against them without rereading.
 */
final class RevlogAppender {
    static final long INLINE_LIMIT = 131072;
    static final int MAX_CHAIN_DELTAS = 1000;
    /** Texts larger than this use the streaming delta path instead of the in-memory one. */
    static final long IN_MEMORY_LIMIT = 32L << 20;

    /** Number of just-added revisions whose text is remembered (a delta base candidate must be among them or be re-read; the byte limit is separate). */
    private static final int RECENT_MAX_REVS = 128;
    private static final int ENTRY_V1 = 64;
    private static final int FLAGS_SPECIAL = 0x2000 | 0x8000;

    enum Kind { CHANGELOG, MANIFEST, FILELOG }

    private final StoreWriter sw;
    private final Transaction tx;
    final String logical;
    private final String dataLogical;
    private final Kind kind;
    private final Path indexPath;
    private final Path dataPath;
    private final Revlog base;
    private final int baseCount;
    private final boolean existed;
    private final int version;
    private boolean inline;
    private final boolean generalDelta;
    private long dataEnd;

    // revisions added by this transaction
    private final NewRevs newRevs = new NewRevs();
    private final Map<Integer, byte[]> recent = new HashMap<>();
    /** Revisions added by this transaction that carry flags (external storage); they are never used as a delta base. */
    private final Map<Integer, Integer> newFlags = new HashMap<>();
    private long recentBytes;

    /** Info bits {@code 0x0004} and {@code 0x0008} of the revlog header (delta-info-revlog); kept when an inline revlog is split. */
    private final int infoBits;
    private final EntryBuffer pendingEntries = new EntryBuffer();
    private int pendingCount;
    private @Nullable FileOutputStream indexOut;
    private @Nullable FileOutputStream dataOut;
    private boolean indexTracked;
    private boolean dataTracked;
    private @Nullable Path splitTemp;
    private boolean indexPrepared;
    private boolean fncacheNoted;
    private boolean registered;

    /**
     * Lock that keeps another thread's {@link StoreWriter} from retiring this writer while it is in use. The user checks
     * {@link #retired} after taking the lock.
     */
    final java.util.concurrent.locks.ReentrantLock gate = new java.util.concurrent.locks.ReentrantLock();
    /** Retired (open files closed and removed from the table): this object is no longer written to and a new one is obtained from the table. */
    volatile boolean retired;
    /** Number of the first revision this transaction added (smaller than {@link #baseCount} for a writer recreated after retirement, because the file written so far is its {@link #base}). */
    private final int firstNew;

    RevlogAppender(StoreWriter sw, String logical) throws IOException {
        this(sw, logical, -1);
    }

    /**
     * Opens the revlog for writing.
     *
     * @param sw owning store writer
     * @param logical logical index name
     * @param firstNew number of the first revision this transaction added to the revlog, or -1 when this writer is created for the
     *     first time (the revision count at open time is used)
     * @throws IOException if the revlog cannot be opened or its file name is refused by the name guard
     * @implNote Version, inline mode and general delta are taken from an existing revlog's header; a new revlog's version comes
     *     from the requirements (version 0 has neither inline nor general delta). Header info bits of an existing revlog are
     *     kept; a new one gets them from the {@code delta-info-revlog} requirement ({@code 0x000c} for a filelog, {@code 0x0008}
     *     for a manifest). With strict nodemap mode on, the changelog and root manifest also verify node lookups against the trie.
     */
    RevlogAppender(StoreWriter sw, String logical, int firstNew) throws IOException {
        this.sw = sw;
        this.tx = sw.transaction();
        this.logical = logical;
        this.kind = logical.equals("00changelog.i") ? Kind.CHANGELOG
                : logical.endsWith("00manifest.i") && (logical.equals("00manifest.i") || logical.startsWith("meta/"))
                        ? Kind.MANIFEST : Kind.FILELOG;
        this.dataLogical = logical.substring(0, logical.length() - 1) + "d";
        this.indexPath = tx.storeFile(logical);
        this.dataPath = tx.storeFile(dataLogical);
        sw.checkName(indexPath);
        sw.checkName(dataPath);
        this.base = Revlog.open(indexPath, dataPath);
        if (sw.strictNodemap() && (logical.equals("00changelog.i") || logical.equals("00manifest.i"))) {
            // strict mode: node lookups of the revlog opened by a write transaction are also checked against the trie
            Revlog.NodeCheck check = io.github.search5.hg4j.internal.nodemap.PersistentNodemap.strictCheck(sw.layout(),
                    logical.substring(0, logical.length() - 2), base);
            if (check != null) {
                base.setNodeCheck(check);
            }
        }
        this.baseCount = base.count();
        this.firstNew = firstNew < 0 ? baseCount : firstNew;
        this.existed = baseCount > 0;
        // info bits: an existing revlog keeps its own header; a new one gets 0x0004|0x0008 on a filelog and 0x0008 on a manifest when required
        this.infoBits = baseCount > 0 ? base.infoBits()
                : !sw.deltaInfo() || !sw.layout().has("revlogv1") ? 0 : kind == Kind.FILELOG ? 0x000c : kind == Kind.MANIFEST ? 0x0008 : 0;
        if (baseCount > 0) {
            version = base.version();
            inline = base.inline();
            generalDelta = base.generalDelta();
            long end = 0;
            for (int i = 0; i < baseCount; i++) {
                end += base.storedLength(i);
            }
            dataEnd = end;
        } else {
            // the version of a new revlog follows the requirements; version 0 has no inline and no general delta
            version = sw.layout().has("revlogv1") ? 1 : 0;
            inline = version == 1 && kind != Kind.CHANGELOG;
            generalDelta = version == 1 && kind != Kind.CHANGELOG && sw.generalDelta();
        }
    }

    int count() {
        return baseCount + newRevs.size();
    }

    private static final byte[] NULL_NODE = new byte[20];

    byte[] nodeOf(int rev) {
        if (rev < 0) {
            return NULL_NODE;
        }
        return rev < baseCount ? base.node(rev) : newRevs.node(rev - baseCount);
    }

    int find(byte[] node) {
        int r = base.find(node);
        if (r >= 0) {
            return r;
        }
        int n = newRevs.find(node);
        return n < 0 ? -1 : n + baseCount;
    }

    private void register() {
        if (!registered) {
            registered = true;
            sw.registerCloseHooks();
        }
    }

    /** Tells whether this transaction added anything to the revlog (if not, retiring leaves no record). */
    boolean wrote() {
        return firstNew < baseCount || newRevs.size() > 0;
    }

    boolean isFilelog() {
        return kind == Kind.FILELOG;
    }

    /** Tells whether the writer may be retired: it is a filelog and holds no publication state from a split. */
    boolean evictable() {
        return kind == Kind.FILELOG && splitTemp == null;
    }

    /** Returns the number of the first revision this transaction added, which is also the revision count before the first addition (kept across retirement). */
    int firstNewRev() {
        return firstNew;
    }

    /** Tells whether this is a filelog writer that switched to split storage (it cannot be retired, only its files closed). */
    boolean isPinned() {
        return kind == Kind.FILELOG && splitTemp != null;
    }

    /** Closes open files and drops what can be rebuilt from the files (the object stays usable). The caller must hold {@link #gate}. */
    void releaseStreams() throws IOException {
        view = null;
        rebuilt = null;
        rebuiltRev = -1;
        closeStreams();
    }

    /** Closes open files and drops remembered texts; this object is not used for writing afterwards. The caller must hold {@link #gate}. */
    void retire() throws IOException {
        try {
            closeStreams();
        } finally {
            retired = true;
            dropRecent();
            view = null;
            rebuilt = null;
        }
    }

    /** This writer switched to split storage and holds publication state: tells the store writer not to retire it. */
    private void pinned() {
        sw.pin(this);
    }

    void closeStreams() throws IOException {
        IOException first = null;
        for (FileOutputStream o : new FileOutputStream[] {dataOut, indexOut}) {
            if (o != null) {
                try {
                    o.close();
                } catch (IOException e) {
                    first = first == null ? e : first;
                }
            }
        }
        dataOut = null;
        indexOut = null;
        if (first != null) {
            throw first;
        }
    }

    private FileOutputStream dataOut() throws IOException {
        if (dataOut == null) {
            if (!dataTracked) {
                sw.checkName(dataPath);
            }
            Path f;
            synchronized (sw.lock()) {
                f = dataTracked ? dataPath : tx.trackAppend(dataLogical);
            }
            dataTracked = true;
            Files.createDirectories(f.getParent());
            dataOut = new FileOutputStream(f.toFile(), true);
        }
        return dataOut;
    }

    private FileOutputStream indexOut() throws IOException {
        if (indexOut == null) {
            Path f;
            if (splitTemp != null) {
                f = splitTemp;
            } else {
                if (!indexTracked) {
                    sw.checkName(indexPath);
                }
                synchronized (sw.lock()) {
                    f = indexTracked ? indexPath : tx.trackAppend(logical);
                }
                indexTracked = true;
            }
            Files.createDirectories(f.getParent());
            indexOut = new FileOutputStream(f.toFile(), true);
        }
        return indexOut;
    }

    // ---- adding revisions ----

    /** Adds a revision from its text; node, storage choice and entry are computed here. If the node already exists nothing is written and the node is returned. */
    byte[] add(byte[] text, int p1, int p2, int linkrev) throws IOException {
        checkParents(p1, p2);
        return addNode(NodeHash.of(nodeOf(p1), nodeOf(p2), text), text, p1, p2, linkrev, 0);
    }

    /**
     * Adds a revision whose node is already decided (a received one). When {@code flags} is not 0 (LFS pointer, censored and so
     * on), the hash of the stored text cannot be checked against the node, so the caller's value is trusted; only revisions
     * with flags 0 are recomputed by the caller.
     */
    byte[] addNode(byte[] node, byte[] text, int p1, int p2, int linkrev, int flags) throws IOException {
        return addNode(node, text, p1, p2, linkrev, flags, null, null);
    }

    /** Base and delta of a received delta (null when none): {@link #choose} uses it instead of computing a candidate delta against the same base. */
    private byte @Nullable [] hintBase;
    private byte @Nullable [] hintDelta;

    byte[] addNode(byte[] node, byte[] text, int p1, int p2, int linkrev, int flags, byte @Nullable [] deltaBase,
            byte @Nullable [] delta) throws IOException {
        checkParents(p1, p2);
        if (find(node) >= 0) {
            return node;
        }
        if (version == 0 && flags != 0) {
            // a version 0 index has no place for entry flags: writing an LFS (0x2000) or censored (0x8000) flag is an error and nothing is written
            throw new TxnException(HgErrorKind.UNSUPPORTED_REQUIREMENT,
                    "a version 0 revlog cannot hold revision flags (external or censored revisions)");
        }
        pendingFlags = flags | infoFlags(text, text.length);
        register();
        if (version == 0 && (text.length > Integer.MAX_VALUE)) {
            throw new TxnException(HgErrorKind.TOO_BIG, "revision is too large for a version 0 revlog");
        }
        if (kind == Kind.CHANGELOG && inline && splitTemp == null && existed) {
            splitInline(); // an old inline changelog is split first, whatever its size
        }
        int rev = count();
        hintBase = flags == 0 ? deltaBase : null; // info bits do not affect the delta choice
        hintDelta = flags == 0 ? delta : null;
        Choice c;
        try {
            c = choose(text, rev, p1, p2);
        } finally {
            hintBase = null;
            hintDelta = null;
        }
        write(rev, node, p1, p2, linkrev, c, text.length);
        remember(rev, text);
        if (kind != Kind.CHANGELOG && inline && dataEnd >= INLINE_LIMIT) {
            splitInline();
        }
        return node;
    }

    /**
     * Adds an externally stored (LFS) revision: the stored text {@code raw} (the pointer) is written as a full text and the entry
     * gets the {@code 0x2000} flag. The caller computes {@code node} from the real content (with its header). If the node already
     * exists nothing is written. A version 0 revlog and the changelog cannot hold such revisions.
     */
    byte[] addExternal(byte[] node, byte[] raw, int flags, int p1, int p2, int linkrev) throws IOException {
        checkParents(p1, p2);
        if (find(node) >= 0) {
            return node;
        }
        if (version == 0 || kind == Kind.CHANGELOG) {
            throw new TxnException(HgErrorKind.UNSUPPORTED_REQUIREMENT, "this revlog cannot hold external revisions");
        }
        register();
        int rev = count();
        Choice c = new Choice(ChunkMaker.make(sw.method(), sw.levels(), raw), rev, 0, 0);
        c = new Choice(c.chunk(), rev, c.chunk().length, 0);
        pendingFlags = flags | infoFlags(raw, raw.length);
        write(rev, node, p1, p2, linkrev, c, raw.length);
        if (inline && dataEnd >= INLINE_LIMIT) {
            splitInline();
        }
        return node;
    }

    /**
     * Adds a large text from a file without holding the whole text on the heap. The node is found by one read, the delta is built
     * by comparing equal positions with the base ({@link StreamDelta}), and a full text is compressed while being written straight
     * to {@code .d}. A small text takes the in-memory path.
     */
    byte[] addFile(Path file, long length, int p1, int p2, int linkrev, byte @Nullable [] deltaBase,
            byte @Nullable [] delta) throws IOException {
        return addFile(file, length, p1, p2, linkrev, deltaBase, delta, null);
    }

    /** Same, reading the text from a file (opened from the start each time). */
    byte[] addFile(Path file, long length, int p1, int p2, int linkrev, byte @Nullable [] deltaBase,
            byte @Nullable [] delta, byte @Nullable [] knownNode) throws IOException {
        return addStream(() -> Files.newInputStream(file), length, p1, p2, linkrev, deltaBase, delta, knownNode);
    }

    /**
     * Adds a large text read from a {@link TextSource}.
     *
     * @param knownNode node the caller already computed from this text and the two parents (the large text is then not hashed again),
     *     or {@code null}
     * @param source the stored text including its header; it must be reopenable from the start because it is read several times,
     *     and it may be produced elsewhere without a temporary file
     */
    byte[] addStream(TextSource source, long length, int p1, int p2, int linkrev, byte @Nullable [] deltaBase,
            byte @Nullable [] delta, byte @Nullable [] knownNode) throws IOException {
        if (length <= IN_MEMORY_LIMIT) {
            byte[] text;
            try (InputStream rin = source.open()) {
                text = rin.readAllBytes();
            }
            checkParents(p1, p2);
            return addNode(knownNode != null ? knownNode.clone() : NodeHash.of(nodeOf(p1), nodeOf(p2), text), text, p1, p2, linkrev, 0,
                    deltaBase, delta);
        }
        if (length + 1 > Integer.MAX_VALUE || kind == Kind.CHANGELOG) {
            throw new TxnException(HgErrorKind.TOO_BIG, "revision is too large for this revlog");
        }
        checkParents(p1, p2);
        byte[] head = new byte[2];
        int headLen;
        try (InputStream hin = source.open()) {
            headLen = hin.readNBytes(head, 0, 2);
        }
        pendingFlags = infoFlags(head, headLen);
        byte[] node;
        if (knownNode != null) {
            node = knownNode.clone();
        } else {
            java.security.MessageDigest md = NodeHash.start(nodeOf(p1), nodeOf(p2));
            try (InputStream in = sw.cancellable(source.open())) {
                byte[] buf = new byte[1 << 16];
                long left = length;
                while (left > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n < 0) {
                        throw new IOException("input is shorter than its declared length");
                    }
                    md.update(buf, 0, n);
                    left -= n;
                }
            }
            node = md.digest();
        }
        if (find(node) >= 0) {
            return node;
        }
        register();
        if (inline) {
            // revisions already written inline, even by this transaction, must be moved out first
            if (count() > 0) {
                splitInline();
            } else {
                inline = false; // a new revlog that starts with a large text is split from the start
            }
        }
        int rev = count();
        if (version == 0) {
            checkV0End(length + 1);
        }
        Choice c = null;
        int cand = generalDelta ? (p1 >= 0 ? p1 : rev - 1) : rev - 1;
        if (rev > 0 && cand >= 0 && (flagsOf(cand) & FLAGS_SPECIAL) == 0) {
            boolean received = delta != null && deltaBase != null && delta.length <= length / 4 + 64
                    && Arrays.equals(nodeOf(cand), deltaBase) && !hasEmptyFragment(delta);
            c = received ? deltaChoice(delta, length, cand) : streamDelta(source, length, cand, rev);
        }
        if (c != null) {
            write(rev, node, p1, p2, linkrev, c, (int) length);
        } else {
            writeFullStreaming(source, length, rev, node, p1, p2, linkrev);
        }
        return node;
    }

    /** A same-position delta at most this large is accepted without trying content-defined chunk matching. */
    private static final int SAME_POSITION_ENOUGH = 64 << 10;

    /**
     * Builds the delta of a new text against the base {@code cand}, without holding the texts on the heap. It first compares equal
     * positions (one read); if that delta is large or cannot be built, it matches content-defined chunks ({@link ChunkDelta}) so
     * that a text with shifted positions still becomes a delta. Returns {@code null} when neither works.
     */
    private byte @Nullable [] streamDeltaBytes(ChunkDelta.Fresh fresh, int cand) throws IOException {
        Revlog src = sourceOf(cand);
        ChunkDelta.Basis basis = sink -> src.rawText(cand, sw.cancellable(sink));
        long baseLen = fullLengthOf(cand);
        byte[] best = null;
        try (InputStream in = new java.io.BufferedInputStream(fresh.open(), 1 << 16)) {
            StreamDelta sd = new StreamDelta(in);
            basis.stream(sd);
            best = sd.finish();
        } catch (StreamDelta.TooLarge e) {
            best = null;
        }
        if (best == null || best.length > SAME_POSITION_ENOUGH) {
            try {
                byte[] chunked = ChunkDelta.make(basis, baseLen, fresh);
                if (best == null || chunked.length < best.length) {
                    best = chunked;
                }
            } catch (StreamDelta.TooLarge e) {
                // even chunk matching exceeds the delta limit
            }
        }
        if (best != null && kind == Kind.MANIFEST) {
            // a manifest delta fragment must start and end on a line boundary
            best = LineAlign.align(basis, baseLen, best);
        }
        return best;
    }

    /** Returns a revlog from which revision {@code rev} can be read: the one opened first for existing revisions, or a reopened view of the files written so far for revisions this transaction added. */
    private Revlog sourceOf(int rev) throws IOException {
        if (rev < baseCount) {
            return base;
        }
        if (view == null || rev >= viewCount) {
            Path index = splitTemp != null ? splitTemp : indexPath;
            view = Revlog.open(index, dataPath);
            viewCount = view.count();
            if (rev >= viewCount) {
                throw new TxnException(HgErrorKind.CORRUPT, "revision just written is not readable");
            }
        }
        return view;
    }

    /** Streams the stored text of a revision, including those added by this transaction (during a split the unpublished index is read). Returns {@code false} if there is none. */
    boolean copyText(byte[] node, OutputStream out) throws IOException {
        int r = find(node);
        if (r < 0) {
            return false;
        }
        sourceOf(r).rawText(r, out);
        return true;
    }

    /** Returns the full text length recorded in the index for a node, or -1 if there is none. */
    long fullLengthOfNode(byte[] node) {
        int r = find(node);
        return r < 0 ? -1 : fullLengthOf(r);
    }

    private long fullLengthOf(int rev) {
        return rev < baseCount ? base.fullLength(rev) : newRevs.full(rev - baseCount);
    }

    /** The files written by this transaction, reopened (used to rebuild the text of a revision that was dropped from memory); reopened when a split or new revisions make it stale. */
    private @Nullable Revlog view;
    private int viewCount;

    private @Nullable Choice streamDelta(TextSource source, long length, int cand, int rev) throws IOException {
        byte[] delta = streamDeltaBytes(() -> sw.cancellable(source.open()), cand);
        return delta == null ? null : deltaChoice(delta, length, cand);
    }

    /** Delta storage for a large text; {@code null} when the chain limit is exceeded or the delta is not clearly smaller than the full text (under half). */
    private @Nullable Choice deltaChoice(byte[] delta, long length, int cand) throws IOException {
        byte[] chunk = ChunkMaker.make(sw.method(), sw.levels(), delta);
        long chain = chainSum(cand) + chunk.length;
        int count = chainCount(cand) + 1;
        if (chain > 2L * length || count > MAX_CHAIN_DELTAS || chunk.length * 2L >= length) {
            return null;
        }
        return new Choice(chunk, generalDelta ? cand : rootOf(cand), chain, count);
    }

    /**
     * Writes a large text as a full text straight to {@code .d} while compressing it. If compression does not shrink it, the data
     * written is truncated away and the text is stored literally (with a {@code u} prefix unless it starts with NUL).
     */
    private void writeFullStreaming(TextSource source, long length, int rev, byte[] node, int p1, int p2, int link)
            throws IOException {
        FileOutputStream d = dataOut();
        long start = dataEnd;
        long stored;
        CountingOut cnt = new CountingOut(d);
        java.util.zip.Deflater def = new java.util.zip.Deflater(sw.levels().zlib());
        try (InputStream in = sw.cancellable(source.open());
                OutputStream comp = sw.method() == Chunks.Method.ZLIB
                        ? new java.util.zip.DeflaterOutputStream(cnt, def, 1 << 16)
                        : ZstdCodec.DEFAULT.compressStream(cnt, sw.levels().zstd())) {
            in.transferTo(comp);
        } finally {
            def.end();
        }
        stored = cnt.count;
        d.flush();
        if (stored >= length) {
            // not smaller: store literally
            try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(dataPath.toFile(), "rw")) {
                f.setLength(start);
            }
            try (InputStream in = source.open()) {
                int first = in.read();
                if (first != 0) {
                    d.write('u');
                }
                d.write(first);
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) {
                    d.write(buf, 0, n);
                }
                stored = length + (first != 0 ? 1 : 0);
            }
            d.flush();
        }
        finishEntry(rev, node, p1, p2, link, (int) stored, (int) length, rev, stored, 0);
    }

    /** Output that counts the bytes written; closing it flushes but does not close the underlying output. */
    private static final class CountingOut extends OutputStream {
        private final OutputStream out;
        long count;

        CountingOut(OutputStream out) {
            this.out = out;
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            count += len;
        }

        @Override
        public void close() throws IOException {
            out.flush();
        }
    }

    /** Writes the index entry and updates the ledger after the chunk is already in {@code .d}. */
    private void finishEntry(int rev, byte[] node, int p1, int p2, int link, int stored, int fullLen, int baseCol,
            long chainSum, int chainCount) throws IOException {
        if (version == 0) {
            indexOut().write(entryV0(node, p1, p2, link, stored, baseCol));
            indexOut().flush();
        } else {
            byte[] entry = entryV1(dataEnd, pendingFlags, stored, fullLen, baseCol, link, p1, p2, node);
            if (rev == 0) {
                ByteBuffer.wrap(entry).putInt(0, header(false));
            }
            putEntry(entry);
        }
        if (pendingFlags != 0) {
            newFlags.put(rev, pendingFlags);
        }
        dataEnd += stored;
        newRevs.add(node, stored, fullLen, baseCol, chainCount, chainSum);
        noteAdded(node);
        noteNewFile();
    }

    private void checkParents(int p1, int p2) throws IOException {
        int n = count();
        if (p1 >= n || p2 >= n || p1 < -1 || p2 < -1) {
            throw new TxnException(HgErrorKind.CORRUPT, "parent revision is not in the revlog");
        }
    }

    private void remember(int rev, byte[] text) {
        if (text.length > (4 << 20)) {
            return;
        }
        long now;
        synchronized (recent) {
            byte[] old = recent.put(rev, text);
            recentBytes += text.length - (old == null ? 0 : old.length);
            if (recent.size() > RECENT_MAX_REVS || recentBytes > (16 << 20)) {
                int oldest = Integer.MAX_VALUE;
                for (int k : recent.keySet()) {
                    oldest = Math.min(oldest, k);
                }
                byte[] gone = recent.remove(oldest);
                recentBytes -= gone == null ? 0 : gone.length;
            }
            now = recentBytes;
        }
        sw.recentChanged(this, now);
    }

    /** Amount of remembered text that the {@link StoreWriter} has counted for this writer (read and written only under the store writer's lock). */
    long recentAccounted;

    /** Drops all remembered texts (rebuilt from the written files when needed); the store writer's total limit also calls it from other threads. */
    void dropRecent() {
        synchronized (recent) {
            recent.clear();
            recentBytes = 0;
        }
    }

    /**
     * Collects the 64-byte changelog index entries that are published in one step at close. To avoid piling up hundreds of
     * thousands of entries on the heap, anything beyond 1 MiB is appended to a temporary file under {@code .hg}; the file is
     * removed on abort and after close.
     */
    private final class EntryBuffer {
        private static final int MEMORY_LIMIT = 1 << 20;
        private java.io.ByteArrayOutputStream mem = new java.io.ByteArrayOutputStream();
        private @Nullable Path file;
        private java.io.@Nullable BufferedOutputStream out;

        void write(byte[] entry) throws IOException {
            if (out == null) {
                mem.writeBytes(entry);
                if (mem.size() >= MEMORY_LIMIT) {
                    Path f = Files.createTempFile(sw.layout().hgDir(), "recv-clentries-", ".tmp");
                    file = f;
                    synchronized (sw.lock()) {
                        tx.onAbort(t -> discard());
                        tx.onPostClose(t -> discard());
                    }
                    out = new java.io.BufferedOutputStream(new FileOutputStream(f.toFile()), 1 << 16);
                    mem.writeTo(out);
                    mem = new java.io.ByteArrayOutputStream(0);
                }
            } else {
                out.write(entry);
            }
        }

        void writeTo(OutputStream dst) throws IOException {
            if (out != null) {
                out.flush();
                try (InputStream in = Files.newInputStream(file)) {
                    in.transferTo(dst);
                }
            }
            mem.writeTo(dst);
        }

        byte[] toByteArray() throws IOException {
            if (out != null) {
                throw new IllegalStateException("pending changelog entries were moved to a file");
            }
            return mem.toByteArray();
        }

        void discard() throws IOException {
            java.io.BufferedOutputStream o = out;
            out = null;
            Path f = file;
            file = null;
            try {
                if (o != null) {
                    o.close();
                }
            } finally {
                if (f != null) {
                    Files.deleteIfExists(f);
                }
            }
        }
    }

    /** Result of the storage choice: the chunk to write, its base column, and the delta chain size sum and length. */
    private record Choice(byte[] chunk, int baseCol, long chainSum, int chainCount) {}

    private Choice choose(byte[] text, int rev, int p1, int p2) throws IOException {
        if (text.length == 0 || rev == 0 || (pendingFlags & FLAGS_SPECIAL) != 0) {
            return fullChoice(text, rev); // censored and externally stored revisions are stored as full texts
        }
        if (kind == Kind.CHANGELOG) {
            return fullChoice(text, rev); // every changelog revision is a full text; a received delta is expanded and written as a full text
        }
        List<Integer> cands = new ArrayList<>();
        if (generalDelta) {
            for (int c : new int[] {p1, p2, rev - 1}) {
                if (c >= 0 && !cands.contains(c)) {
                    cands.add(c);
                }
            }
        } else {
            cands.add(rev - 1);
        }
        // Use a delta only when the smallest candidate (the first seen on a tie) is smaller than the full text. The compressed full
        // text is built only when it could be smaller than that delta (compressing every full text would dominate the time of a
        // large receive; the result is the same).
        Choice best = null;
        for (int c : cands) {
            if (flagsOf(c) != 0 && (flagsOf(c) & FLAGS_SPECIAL) != 0) {
                continue;
            }
            byte[] delta;
            byte[] baseText = null;
            if (receivedDeltaFits(c, text)) {
                delta = hintDelta;
            } else if ((baseText = textOf(c)) == null || text.length > IN_MEMORY_LIMIT) {
                // the base or the new text exceeds the in-memory limit: build the delta from streams without loading the texts whole
                delta = streamDeltaBytes(() -> new java.io.ByteArrayInputStream(text), c);
                if (delta == null) {
                    continue;
                }
            } else {
                delta = DeltaCodec.make(baseText, text, kind == Kind.MANIFEST);
            }
            byte[] chunk = ChunkMaker.make(sw.method(), sw.levels(), delta);
            long chain = chainSum(c) + chunk.length;
            int count = chainCount(c) + 1;
            if (chain > 2L * text.length || count > MAX_CHAIN_DELTAS) {
                continue;
            }
            if (best == null || chunk.length < best.chunk.length) {
                best = new Choice(chunk, generalDelta ? c : rootOf(c), chain, count);
            }
        }
        if (best == null) {
            return fullChoice(text, rev);
        }
        if (Chunks.surelyLarger(sw.method(), text, best.chunk.length, prefixMemo, sw.levels().zlib(), sw.levels().zstd())) {
            return best;
        }
        Choice full = fullChoice(text, rev);
        return best.chunk.length < full.chunk.length ? best : full;
    }

    private Choice fullChoice(byte[] text, int rev) {
        byte[] full = ChunkMaker.make(sw.method(), sw.levels(), text);
        return new Choice(full, rev, full.length, 0);
    }

    /**
     * Tells whether the received delta can be used as is for candidate {@code c}: its base must be {@code c}, it must be short (at
     * most a quarter of the text plus 64 bytes), it must have no empty fragment, and for a manifest its fragments must fall on
     * line boundaries. Otherwise the delta is computed.
     */
    private boolean receivedDeltaFits(int c, byte[] text) throws IOException {
        byte[] d = hintDelta;
        if (d == null || hintBase == null || d.length > text.length / 4 + 64 || text.length > IN_MEMORY_LIMIT
                || !Arrays.equals(nodeOf(c), hintBase) || hasEmptyFragment(d)) {
            return false;
        }
        if (kind != Kind.MANIFEST) {
            return true;
        }
        byte[] baseText = textOf(c);
        if (baseText == null) {
            return false;
        }
        ByteBuffer b = ByteBuffer.wrap(d);
        while (b.remaining() >= 12) {
            long start = b.getInt() & 0xffffffffL;
            long end = b.getInt() & 0xffffffffL;
            long len = b.getInt() & 0xffffffffL;
            if (start > end || end > baseText.length || len > b.remaining()) {
                return false;
            }
            if (start > 0 && baseText[(int) start - 1] != '\n' || end > 0 && end < baseText.length && baseText[(int) end - 1] != '\n') {
                return false;
            }
            if (len > 0 && d[b.position() + (int) len - 1] != '\n') {
                return false;
            }
            b.position(b.position() + (int) len);
        }
        return !b.hasRemaining();
    }

    /** Tells whether a fragment has neither a range nor new bytes; such a delta is not stored as received, because the reader limits the number of fragments of a stored delta. */
    private static boolean hasEmptyFragment(byte[] d) {
        ByteBuffer b = ByteBuffer.wrap(d);
        while (b.remaining() >= 12) {
            int start = b.getInt();
            int end = b.getInt();
            int len = b.getInt();
            if (len == 0 && start == end) {
                return true;
            }
            if (len < 0 || len > b.remaining()) {
                return false;
            }
            b.position(b.position() + len);
        }
        return false;
    }

    private int flagsOf(int rev) {
        return rev < baseCount ? base.flags(rev) : newFlags.getOrDefault(rev, 0);
    }

    private int pendingFlags;
    private final Chunks.PrefixMemo prefixMemo = new Chunks.PrefixMemo();

    /** Returns the text of the revision {@code node} added by this transaction, or {@code null} for the changelog, an unknown node, or a text that is too large. */
    byte @Nullable [] addedText(byte[] node) throws IOException {
        if (kind == Kind.CHANGELOG) {
            return null;
        }
        int i = newRevs.find(node);
        if (i >= 0) {
            return textOf(baseCount + i);
        }
        int r = firstNew < baseCount ? base.find(node) : -1; // writer recreated after retirement: revisions already written are in the file
        return r >= firstNew ? textOf(r) : null;
    }

    private byte @Nullable [] textOf(int rev) throws IOException {
        if (rev >= baseCount) {
            byte[] r;
            synchronized (recent) {
                r = recent.get(rev);
            }
            if (r != null || kind == Kind.CHANGELOG) {
                return r;
            }
            if (fullLengthOf(rev) > IN_MEMORY_LIMIT) {
                return null;
            }
            // dropped from memory: rebuild from the files written so far
            if (rebuiltRev == rev) {
                return rebuilt;
            }
            rebuilt = sourceOf(rev).rawText(rev);
            rebuiltRev = rev;
            return rebuilt;
        }
        if (base.fullLength(rev) > IN_MEMORY_LIMIT) {
            return null;
        }
        return base.rawText(rev);
    }

    private int rebuiltRev = -1;
    private byte @Nullable [] rebuilt;

    private long chainSum(int rev) {
        if (rev >= baseCount) {
            return newRevs.chainSum(rev - baseCount);
        }
        long sum = 0;
        int r = rev;
        while (r >= 0) {
            sum += base.storedLength(r);
            r = base.deltaParent(r);
        }
        return sum;
    }

    private int chainCount(int rev) {
        if (rev >= baseCount) {
            return newRevs.chainCount(rev - baseCount);
        }
        int n = 0;
        int r = rev;
        while (true) {
            r = base.deltaParent(r);
            if (r < 0) {
                return n;
            }
            n++;
        }
    }

    /** First revision of the delta chain, for a revlog without general delta. */
    private int rootOf(int rev) {
        if (rev >= baseCount) {
            int bc = newRevs.baseCol(rev - baseCount);
            return bc == rev ? rev : bc;
        }
        return base.base(rev);
    }

    // ---- writing ----

    private void write(int rev, byte[] node, int p1, int p2, int link, Choice c, int fullLen) throws IOException {
        byte[] chunk = c.chunk;
        long offset = dataEnd;
        if (version == 0) {
            writeV0(rev, node, p1, p2, link, c);
        } else {
            byte[] entry = entryV1(offset, pendingFlags, c.chunk.length, fullLen, c.baseCol, link, p1, p2, node);
            if (rev == 0) {
                ByteBuffer.wrap(entry).putInt(0, header(inline));
            }
            if (inline) {
                byte[] both = Arrays.copyOf(entry, entry.length + chunk.length);
                System.arraycopy(chunk, 0, both, entry.length, chunk.length);
                indexOut().write(both);
                indexOut().flush();
            } else {
                dataOut().write(chunk);
                dataOut().flush();
                putEntry(entry);
            }
        }
        dataEnd += chunk.length;
        if (pendingFlags != 0) {
            newFlags.put(rev, pendingFlags);
        }
        newRevs.add(node, chunk.length, fullLen, c.baseCol, c.chainCount, c.chainSum);
        noteAdded(node);
        noteNewFile();
    }

    private void putEntry(byte[] entry) throws IOException {
        if (kind == Kind.CHANGELOG && splitTemp == null) {
            pendingEntries.write(entry);
            pendingCount++;
        } else {
            if (kind == Kind.CHANGELOG) {
                pendingCount++;
            }
            indexOut().write(entry);
            indexOut().flush();
        }
    }

    private int header(boolean inl) {
        return ((inl ? 1 : 0) | (generalDelta ? 2 : 0) | infoBits) << 16 | 1;
    }

    /**
     * Returns the info flag {@code 0x0800}. In a filelog whose header has {@code 0x0004}, a revision whose stored text starts with the
     * {@code \1\n} metadata header must have it set (if it is off, Mercurial assumes there is no copy information and copy tracking
     * is lost). Everything else gets 0.
     */
    private int infoFlags(byte[] text, int len) {
        return kind == Kind.FILELOG && (infoBits & 0x0004) != 0 && len >= 2 && text[0] == 1 && text[1] == '\n' ? 0x0800 : 0;
    }

    private static byte[] entryV1(long offset, int flags, int stored, int full, int base, int link, int p1, int p2,
            byte[] node) {
        ByteBuffer b = ByteBuffer.allocate(ENTRY_V1);
        b.putLong(offset << 16 | (flags & 0xffff));
        b.putInt(stored).putInt(full).putInt(base).putInt(link).putInt(p1).putInt(p2);
        b.put(node);
        return b.array();
    }

    private void writeV0(int rev, byte[] node, int p1, int p2, int link, Choice c) throws IOException {
        checkV0End(c.chunk.length);
        byte[] entry = entryV0(node, p1, p2, link, c.chunk.length, c.baseCol);
        dataOut().write(c.chunk);
        dataOut().flush();
        indexOut().write(entry);
        indexOut().flush();
    }

    private void checkV0End(long length) throws IOException {
        if (dataEnd + length > 0xffffffffL) {
            throw new TxnException(HgErrorKind.TOO_BIG, "version 0 revlog cannot address data beyond 4 GiB");
        }
    }

    private byte[] entryV0(byte[] node, int p1, int p2, int link, int stored, int baseCol) {
        ByteBuffer b = ByteBuffer.allocate(76);
        b.putInt((int) dataEnd).putInt(stored).putInt(baseCol).putInt(link);
        b.put(nodeOf(p1)).put(nodeOf(p2)).put(node);
        return b.array();
    }

    private void noteAdded(byte[] node) {
        if (kind == Kind.FILELOG) {
            sw.noteAdded(logical, node);
        }
    }

    /** Tells the fncache about a new filelog index and a new {@code .d}. */
    private void noteNewFile() {
        if (kind == Kind.FILELOG && !existed && !fncacheNoted) {
            fncacheNoted = true;
            sw.noteNewIndex(logical);
            if (!inline) {
                sw.noteNewData(logical);
            }
        }
    }

    // ---- splitting an inline revlog ----

    private void splitInline() throws IOException {
        synchronized (sw.lock()) {
            splitInlineLocked();
        }
    }

    private void splitInlineLocked() throws IOException {
        closeStreams();
        // record the previous length of .d (0) in the journal and a copy of .i in backupfiles
        sw.checkName(dataPath);
        tx.trackAppend(dataLogical);
        dataTracked = true;
        if (!tx.journaledEmpty(logical)) {
            // a revlog created by this transaction is truncated to length 0 on rollback, so no copy is needed (Mercurial keeps no copy
            // of a new file either, and such copies would only add to the stored size)
            tx.backup("", logical);
        }
        Path temp = tx.newTemp("", tempLogical(logical));
        try (InputStream in = Files.newInputStream(indexPath);
                OutputStream idx = new FileOutputStream(temp.toFile());
                OutputStream dat = new FileOutputStream(tx.storeFile(dataLogical).toFile(), true)) {
            Files.createDirectories(tx.storeFile(dataLogical).getParent());
            byte[] e = new byte[ENTRY_V1];
            byte[] buf = new byte[64 * 1024];
            long total = Files.size(indexPath);
            long pos = 0;
            boolean first = true;
            while (pos < total) {
                in.readNBytes(e, 0, ENTRY_V1);
                int stored = ByteBuffer.wrap(e).getInt(8);
                if (first) {
                    ByteBuffer.wrap(e).putInt(0, header(false));
                    first = false;
                }
                idx.write(e);
                long left = stored;
                while (left > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n < 0) {
                        throw new TxnException(HgErrorKind.CORRUPT, "inline revlog is truncated");
                    }
                    dat.write(buf, 0, n);
                    left -= n;
                }
                pos += ENTRY_V1 + stored;
            }
        }
        splitTemp = temp;
        view = null;
        inline = false;
        pinned();
        if (kind == Kind.FILELOG) {
            sw.noteNewData(logical);
        }
        tx.addPublication(kind == Kind.CHANGELOG ? Transaction.ORDER_CHANGELOG : Transaction.ORDER_SPLIT, () -> {
            closeStreams();
            tx.moveOnto(temp, indexPath);
        }, kind == Kind.CHANGELOG ? this::prepareChangelogIndex : null);
    }

    /** Temporary logical name for the split index: {@code data/...} becomes {@code data-s/...}, {@code meta/...} becomes {@code meta-s/...}, anything else gets {@code .s} appended. */
    static String tempLogical(String logical) {
        if (logical.startsWith("data/")) {
            return "data-s/" + logical.substring(5);
        }
        if (logical.startsWith("meta/")) {
            return "meta-s/" + logical.substring(5);
        }
        return logical + ".s";
    }

    // ---- changelog index publication ----

    /** Returns the nodes of the revisions this transaction added, in revision order (including those written before a retirement). */
    List<byte[]> newNodes() {
        if (firstNew >= baseCount) {
            return newRevs.nodeList();
        }
        List<byte[]> all = new ArrayList<>(baseCount - firstNew + newRevs.size());
        for (int r = firstNew; r < baseCount; r++) {
            all.add(base.node(r));
        }
        all.addAll(newRevs.nodeList());
        return java.util.Collections.unmodifiableList(all);
    }

    Revlog snapshot() {
        return base;
    }

    boolean isChangelog() {
        return kind == Kind.CHANGELOG;
    }

    /** Tells whether this is the root manifest in split storage (possibly split by this transaction); a nodemap is kept only then, as observed in Mercurial. */
    boolean isSplitRootManifest() {
        return logical.equals("00manifest.i") && !inline;
    }

    /** Registers the one-step publication of the changelog index when this is the changelog with pending entries and it was not split. */
    void registerPublication() {
        if (kind != Kind.CHANGELOG || pendingCount == 0 || splitTemp != null || publishedRegistered) {
            return;
        }
        publishedRegistered = true;
        tx.addPublication(Transaction.ORDER_CHANGELOG, this::publishChangelogIndex, this::prepareChangelogIndex);
    }

    private boolean publishedRegistered;

    /** Called after hooks saw the pending state once and more revisions are coming (more than one changegroup part): the pending index file is rebuilt before the next hook. */
    void resetPending() {
        indexPrepared = false;
    }

    /** Builds {@code 00changelog.i.a} for pre-close hooks: the whole index including the new entries. */
    private void prepareChangelogIndex() throws IOException {
        if (indexPrepared) {
            return;
        }
        Path a = tx.newTemp("", "00changelog.i.a");
        if (splitTemp != null) {
            closeStreams();
            Files.copy(splitTemp, a, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } else {
            try (OutputStream out = new FileOutputStream(a.toFile())) {
                if (Files.exists(indexPath)) {
                    try (InputStream in = Files.newInputStream(indexPath)) {
                        in.transferTo(out);
                    }
                }
                pendingEntries.writeTo(out);
            }
        }
        indexPrepared = true;
    }

    private void publishChangelogIndex() throws IOException {
        closeStreams();
        Path a = tx.storeFile("00changelog.i.a");
        if (indexPrepared) {
            tx.track(logical);
            tx.moveOnto(a, indexPath);
        } else if (pendingCount == 1 && existed && !FileLinks.isShared(indexPath)) {
            // a single entry may simply be appended in one write
            Path f = tx.trackAppend(logical);
            try (FileOutputStream o = new FileOutputStream(f.toFile(), true)) {
                o.write(pendingEntries.toByteArray());
            }
        } else {
            prepareChangelogIndex();
            tx.track(logical);
            tx.moveOnto(a, indexPath);
        }
    }
}
