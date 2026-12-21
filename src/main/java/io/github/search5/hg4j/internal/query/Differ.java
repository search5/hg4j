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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.diff.DiffDates;
import io.github.search5.hg4j.internal.diff.GitPatch;
import io.github.search5.hg4j.internal.diff.UnifiedDiff;
import io.github.search5.hg4j.internal.revlog.Filelog;
import io.github.search5.hg4j.query.DiffBody;
import io.github.search5.hg4j.query.DiffLimitKind;
import io.github.search5.hg4j.query.DiffSide;
import io.github.search5.hg4j.query.Hunk;
import io.github.search5.hg4j.model.LfsObjectRef;
import io.github.search5.hg4j.model.ObjectKind;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * Computes the diff between two revisions.
 *
 * <p>The list of files (path, status, kind, copy source) is built from the manifests and copy records without reading file
 * content. Each time an item is taken from {@link #items()}, the content of that file is read and compared. Content of earlier
 * files is not retained.
 *
 * @implNote Limits (side size, side lines, line length, result size and lines, request size and lines, file count) are
 *     configured in {@link Config}. A file that exceeds a limit becomes a {@code DiffBody.TooLarge} item with the matching
 *     {@code DiffLimitKind} instead of failing the call; once the request-wide result limits are exceeded, later files are
 *     {@code Skipped} without being read; exceeding the file count ends the listing and sets {@link #truncated()}. Large sides
 *     are measured by streaming so they are not put on the heap. A real {@code OutOfMemoryError} while comparing one file is
 *     answered as {@code TooLarge(HEAP)} for that file and the diff continues; no partial result or wrong hunk is produced.
 *     Deadline and cancellation are checked with {@link StopCheck#poll()} during listing and between files. The instance keeps
 *     running totals and is not thread-safe.
 */
public final class Differ {
    /**
     * Options and limits of one diff request. A limit of {@code null} means no limit.
     *
     * @param git use git-style output (renames, copies, mode lines, binary patches)
     * @param noDates omit dates in the {@code ---} and {@code +++} lines (non-git output)
     * @param allText treat every file as text, even if it contains NUL bytes
     * @param text options of the text diff (context, whitespace handling)
     * @param sideMaxBytes largest size of one side of one file
     * @param sideMaxLines largest line count of one side of one file
     * @param lineMaxBytes longest single line
     * @param resultMaxBytes largest diff text of one file
     * @param resultMaxLines largest line count of the diff of one file
     * @param requestMaxBytes largest total diff text of the request; later files are skipped
     * @param requestMaxLines largest total diff line count of the request; later files are skipped
     * @param fileCountMax largest number of files; the listing is truncated beyond it
     */
    public record Config(boolean git, boolean noDates, boolean allText, UnifiedDiff.Options text, @Nullable Long sideMaxBytes,
            @Nullable Long sideMaxLines, @Nullable Long lineMaxBytes, @Nullable Long resultMaxBytes,
            @Nullable Long resultMaxLines, @Nullable Long requestMaxBytes, @Nullable Long requestMaxLines,
            @Nullable Long fileCountMax) {
        /**
         * Creates a configuration with the default per-side limits: 32 MiB per side, 1,250,000 lines per side and 8 MiB per
         * line; the other limits are unset.
         */
        public static Config of(boolean git, boolean noDates, boolean allText, UnifiedDiff.Options text) {
            return new Config(git, noDates, allText, text, 32L << 20, 1_250_000L, 8L << 20, null, null, null, null, null);
        }
    }

    /** One file entry of the diff. */
    public static final class Item {
        /** Status: {@code A} added, {@code M} modified, {@code D} deleted, {@code C} copied, {@code R} renamed. */
        public final char kind;
        /** Repository path in the new revision (the old path for a deletion). */
        public final byte[] path;
        /** Source path for a copy or rename; {@code null} otherwise. */
        public final byte @Nullable [] oldPath;
        /** File kind before: {@code f} regular, {@code x} executable, {@code l} symlink; 0 if absent. */
        public final char oldKind;
        /** File kind after (same codes as {@link #oldKind}); 0 if absent. */
        public final char newKind;
        /** Structured result: text, binary, too large, skipped or object missing. */
        public final DiffBody body;
        /** Rendered diff text for this file; empty if the file was skipped or an object is missing. */
        public final byte[] text;
        /** {@code true} if the file was treated as binary. */
        public final boolean binary;
        /** Hunks of a text diff; empty otherwise. */
        public final List<Hunk> hunks;
        /** Number of added lines. */
        public final int added;
        /** Number of removed lines. */
        public final int removed;
        /** Both sides were read and are equal (only the name or the kind changed). */
        public final boolean sameContent;

        Item(char kind, byte[] path, byte @Nullable [] oldPath, char oldKind, char newKind, DiffBody body, byte[] text,
                boolean binary, List<Hunk> hunks, int added, int removed) {
            this(kind, path, oldPath, oldKind, newKind, body, text, binary, hunks, added, removed, false);
        }

        Item(char kind, byte[] path, byte @Nullable [] oldPath, char oldKind, char newKind, DiffBody body, byte[] text,
                boolean binary, List<Hunk> hunks, int added, int removed, boolean sameContent) {
            this.sameContent = sameContent;
            this.kind = kind;
            this.path = path;
            this.oldPath = oldPath;
            this.oldKind = oldKind;
            this.newKind = newKind;
            this.body = body;
            this.text = text;
            this.binary = binary;
            this.hunks = hunks;
            this.added = added;
            this.removed = removed;
        }
    }

    /** One entry of the file list, before its content is read. */
    private record Candidate(char kind, byte[] path, byte @Nullable [] oldPath, char oldKind, char newKind, String aNode,
            String bNode, byte[] aPath) {}

    private final Query qa;
    private final Query qb;
    private final int revA;
    private final int revB;
    private final Config cfg;
    private final List<byte[]> filters;
    private final String a12;
    private final String b12;
    private final String dateA;
    private final String dateB;
    private long totalBytes;
    private long totalLines;
    private int emitted;
    private boolean truncated;
    private int tooLarge;
    private int skipped;
    private long addedTotal;
    private long removedTotal;
    private final List<LfsObjectRef> missing = new ArrayList<>();

    /**
     * Creates a differ between two revisions, which may belong to different queries (scopes).
     *
     * @param qa query of the first side
     * @param revA first revision; negative for the empty tree
     * @param qb query of the second side
     * @param revB second revision; negative for the empty tree
     * @param cfg options and limits
     * @param filters path filters (files or directories); empty for no filtering. Empty, absolute, {@code .}, {@code ..} and
     *     NUL-containing filters never match
     * @throws IOException if a revision cannot be read
     */
    public Differ(Query qa, int revA, Query qb, int revB, Config cfg, List<byte[]> filters) throws IOException {
        this.qa = qa;
        this.qb = qb;
        this.revA = revA;
        this.revB = revB;
        this.cfg = cfg;
        this.filters = filters;
        this.a12 = revA < 0 ? "0".repeat(12) : HexFormat.of().formatHex(qa.state().revlog().node(revA)).substring(0, 12);
        this.b12 = revB < 0 ? "0".repeat(12) : HexFormat.of().formatHex(qb.state().revlog().node(revB)).substring(0, 12);
        this.dateA = revA < 0 ? DiffDates.EPOCH : date(qa, revA);
        this.dateB = revB < 0 ? DiffDates.EPOCH : date(qb, revB);
    }

    private static String date(Query q, int rev) throws IOException {
        Query.Info i = q.info(rev);
        return DiffDates.format(i.time(), i.tz());
    }

    /** Number of file items delivered so far. */
    public int files() {
        return emitted;
    }

    /** Total added lines of the delivered items. */
    public long added() {
        return addedTotal;
    }

    /** Total removed lines of the delivered items. */
    public long removed() {
        return removedTotal;
    }

    /** Number of files answered as too large. */
    public int tooLarge() {
        return tooLarge;
    }

    /** Number of files skipped because the request-wide limit was already exceeded. */
    public int skipped() {
        return skipped;
    }

    /** Tells whether the listing stopped early because of the file count limit. */
    public boolean truncated() {
        return truncated;
    }

    /** LFS objects and largefiles that were missing while reading content. */
    public List<LfsObjectRef> missingObjects() {
        return missing;
    }

    // ---- file list ----

    private List<Candidate> candidates() throws IOException {
        ManifestText ma = qa.mf(revA);
        ManifestText mb = qb.mf(revB);
        Map<byte[], byte[]> copyOf = new TreeMap<>(Arrays::compareUnsigned); // B path to A path
        if (cfg.git() && revB >= 0 && !(qa.state() == qb.state() && revA == revB)) {
            Map<GlobalTags.Key, byte[]> c = Query.copiesAcross(qa, revA, qb, revB);
            boolean largefiles = qb.state().repo().requirements().contains("largefiles");
            for (Map.Entry<GlobalTags.Key, byte[]> e : c.entrySet()) {
                byte[] target = e.getKey().bytes();
                if (largefiles && target.length > 6 && new String(target, 0, 6, StandardCharsets.ISO_8859_1).equals(".hglf/")) {
                    continue; // observed: copy records of largefiles standins do not show up as copies in the diff
                }
                if (ma.find(target) < 0 && ma.find(e.getValue()) >= 0) { // a copy target must be absent from A
                    copyOf.put(target, e.getValue());
                }
            }
        }
        // targets per source, in path order
        Map<byte[], List<byte[]>> targets = new TreeMap<>(Arrays::compareUnsigned);
        for (Map.Entry<byte[], byte[]> e : copyOf.entrySet()) {
            targets.computeIfAbsent(e.getValue(), k -> new ArrayList<>()).add(e.getKey());
        }
        Map<byte[], Boolean> isRename = new TreeMap<>(Arrays::compareUnsigned); // target to "is a rename" (first target of a vanished source)
        for (Map.Entry<byte[], List<byte[]>> e : targets.entrySet()) {
            boolean gone = mb.find(e.getKey()) < 0;
            for (int i = 0; i < e.getValue().size(); i++) {
                isRename.put(e.getValue().get(i), gone && i == 0);
            }
        }
        List<Candidate> out = new ArrayList<>();
        Map<byte[], byte[]> renamedFrom = new TreeMap<>(Arrays::compareUnsigned); // source to its rename target
        for (Map.Entry<byte[], Boolean> e : isRename.entrySet()) {
            if (e.getValue()) {
                renamedFrom.put(copyOf.get(e.getKey()), e.getKey());
            }
        }
        int la = 0;
        int lb = 0;
        List<Candidate> deletions = new ArrayList<>();
        long walked = 0;
        while (la < ma.length() || lb < mb.length()) {
            if ((++walked & 1023) == 0) {
                StopCheck.poll();
            }
            int cmp = la >= ma.length() ? 1 : lb >= mb.length() ? -1 : Arrays.compareUnsigned(ma.path(la), mb.path(lb));
            if (cmp < 0) {
                byte[] p = ma.path(la);
                Candidate d = new Candidate('D', p, null, kind(ma, la), (char) 0, ma.nodeHex(la), "", p);
                if (renamedFrom.containsKey(p)) {
                    deletions.add(d);
                } else {
                    out.add(d);
                }
                la = ma.next(la);
            } else if (cmp > 0) {
                byte[] p = mb.path(lb);
                byte[] src = copyOf.get(p);
                if (src != null) {
                    int sl = ma.find(src);
                    out.add(new Candidate(isRename.get(p) ? 'R' : 'C', p, src, kind(ma, sl), kind(mb, lb), ma.nodeHex(sl),
                            mb.nodeHex(lb), src));
                } else {
                    out.add(new Candidate('A', p, null, (char) 0, kind(mb, lb), "", mb.nodeHex(lb), p));
                }
                lb = mb.next(lb);
            } else {
                if (!ma.nodeHex(la).equals(mb.nodeHex(lb)) || ma.flag(la) != mb.flag(lb)) {
                    byte[] p = mb.path(lb);
                    out.add(new Candidate('M', p, null, kind(ma, la), kind(mb, lb), ma.nodeHex(la), mb.nodeHex(lb), p));
                }
                la = ma.next(la);
                lb = mb.next(lb);
            }
        }
        // Path filters apply to the paths of the result items; a rename whose source is filtered out becomes a copy.
        if (!filters.isEmpty()) {
            List<Candidate> kept = new ArrayList<>();
            Map<byte[], Boolean> keptTarget = new TreeMap<>(Arrays::compareUnsigned);
            for (Candidate c : out) {
                if (!matches(c.path())) {
                    continue;
                }
                if (c.kind() == 'R' && !matches(c.oldPath())) {
                    kept.add(new Candidate('C', c.path(), c.oldPath(), c.oldKind(), c.newKind(), c.aNode(), c.bNode(), c.aPath()));
                } else {
                    kept.add(c);
                }
                keptTarget.put(c.path(), true);
            }
            for (Candidate d : deletions) {
                byte[] target = renamedFrom.get(d.path());
                if (!keptTarget.containsKey(target) && matches(d.path())) {
                    kept.add(d);
                }
            }
            out = kept;
        } else {
            out.addAll(deletions.stream().filter(d -> !keptRename(renamedFrom, d)).toList());
        }
        out.sort((x, y) -> Arrays.compareUnsigned(x.path(), y.path()));
        return out;
    }

    private static boolean keptRename(Map<byte[], byte[]> renamedFrom, Candidate d) {
        return renamedFrom.containsKey(d.path());
    }

    private static char kind(ManifestText m, int line) {
        char f = m.flag(line);
        return f == 0 ? 'f' : f;
    }

    private boolean matches(byte[] path) {
        for (byte[] f0 : filters) {
            byte[] f = f0.length > 0 && f0[f0.length - 1] == '/' ? Arrays.copyOf(f0, f0.length - 1) : f0;
            if (f.length == 0 || f[0] == '/' || badComponent(f)) {
                continue;
            }
            if (Arrays.equals(f, path)) {
                return true;
            }
            if (path.length > f.length && path[f.length] == '/' && Arrays.equals(path, 0, f.length, f, 0, f.length)) {
                return true;
            }
        }
        return false;
    }

    private static boolean badComponent(byte[] f) {
        int start = 0;
        for (int i = 0; i <= f.length; i++) {
            if (i < f.length && f[i] == 0) {
                return true;
            }
            if (i == f.length || f[i] == '/') {
                int len = i - start;
                if (len == 0 || len == 1 && f[start] == '.' || len == 2 && f[start] == '.' && f[start + 1] == '.') {
                    return true;
                }
                start = i + 1;
            }
        }
        return false;
    }

    /**
     * Lists the candidate items (path, status, kind, copy source) without reading file content.
     *
     * @return items whose body is {@code Skipped} and whose text is empty
     * @throws IOException if the manifests cannot be read
     */
    public List<Item> candidateItems() throws IOException {
        List<Item> out = new ArrayList<>();
        for (Candidate c : candidates()) {
            out.add(new Item(c.kind(), c.path(), c.oldPath(), c.oldKind(), c.newKind(), new DiffBody.Skipped(), new byte[0], false,
                    List.of(), 0, 0));
        }
        return out;
    }

    // ---- item stream ----

    /**
     * Returns an iterator that builds the items one at a time; file content is not read before an item is requested.
     *
     * @return the iterator; reading failures surface as {@code UncheckedIOException}, deadline and cancellation as in
     *     {@link StopCheck#poll()}
     * @throws IOException if the file list cannot be built
     */
    public Iterator<Item> items() throws IOException {
        Iterator<Candidate> it = candidates().iterator();
        return new Iterator<>() {
            private Item next;

            private void fill() {
                while (next == null && it.hasNext()) {
                    StopCheck.poll();
                    if (cfg.fileCountMax() != null && emitted >= cfg.fileCountMax()) {
                        truncated = true;
                        return;
                    }
                    try {
                        next = build(it.next());
                        if (next == null) {
                            continue;
                        }
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }
            }

            @Override
            public boolean hasNext() {
                fill();
                return next != null;
            }

            @Override
            public Item next() {
                fill();
                if (next == null) {
                    throw new NoSuchElementException();
                }
                Item r = next;
                next = null;
                emitted++;
                addedTotal += r.added;
                removedTotal += r.removed;
                return r;
            }
        };
    }

    private static final class Content {
        byte @Nullable [] bytes;
        @Nullable QueryException missing;
        @Nullable String lfsOid;
        long size;
    }

    private Content read(Query q, int rev, byte[] storedPath, String nodeHex) throws IOException {
        Content c = new Content();
        try {
            c.bytes = FileContents.bytes(q.state(), storedPath, nodeHex);
            c.size = c.bytes.length;
        } catch (QueryException e) {
            if (e.kind() == HgErrorKind.LFS_MISSING) {
                c.missing = e;
            } else {
                throw e;
            }
        }
        return c;
    }

    private @Nullable String lfsOid(Query q, byte[] storedPath, String nodeHex) throws IOException {
        Filelog fl = q.state().filelog(storedPath);
        int fr = fl.revlog().find(HexFormat.of().parseHex(nodeHex));
        if (fr >= 0 && FileContents.isLfs(q.state(), fl.revlog(), fr)) {
            return FileContents.pointer(fl.revlog(), fr, storedPath).oid();
        }
        return null;
    }

    /** Tells whether the total result size or line count of the request exceeds its limit; files after that are not read. */
    private boolean requestExceeded() {
        return cfg.requestMaxBytes() != null && totalBytes > cfg.requestMaxBytes()
                || cfg.requestMaxLines() != null && totalLines > cfg.requestMaxLines();
    }

    /** Test hook: if it returns true for a path, comparing that file throws {@code OutOfMemoryError} as if the heap were exhausted. */
    public static volatile java.util.function.@Nullable Predicate<byte[]> testOutOfMemoryAt;

    /**
     * Builds one item. If the heap really runs out while comparing the file, the {@code OutOfMemoryError} is not propagated to
     * the application: the file is answered as too large ({@code HEAP}, kind {@code RESOURCE}) and the diff continues. No partial
     * result or wrong hunk is produced (all values that reference the file content are released when this method exits).
     */
    private @Nullable Item build(Candidate c) throws IOException {
        try {
            return buildChecked(c);
        } catch (OutOfMemoryError e) {
            tooLarge++;
            return finish(c, new DiffBody.TooLarge(DiffLimitKind.HEAP, 0, null), null, null, false, List.of(), 0, 0);
        }
    }

    private @Nullable Item buildChecked(Candidate c) throws IOException {
        var inject = testOutOfMemoryAt;
        if (inject != null && inject.test(c.path())) {
            throw new OutOfMemoryError("injected");
        }
        if (requestExceeded()) {
            skipped++;
            return finish(c, new DiffBody.Skipped(), null, null, false, List.of(), 0, 0);
        }
        boolean hasA = c.kind() != 'A';
        boolean hasB = c.kind() != 'D';
        byte[] aPath = c.aPath();
        // Side size limit: known without reading the content.
        if (cfg.sideMaxBytes() != null) {
            long below = cfg.sideMaxBytes() + 1;
            long sa = hasA ? sizeOf(qa, revA, aPath, below) : 0;
            long sb = hasB ? sizeOf(qb, revB, c.path(), below) : 0;
            if (sa > cfg.sideMaxBytes() || sb > cfg.sideMaxBytes()) {
                tooLarge++;
                return finish(c, new DiffBody.TooLarge(DiffLimitKind.SIDE_BYTES, cfg.sideMaxBytes(), null), null, null, false,
                        List.of(), 0, 0);
            }
        }
        // Side line and line length limits: a large side is counted by streaming before its content is collected; exceeding a
        // limit gives "too large" without putting the content on the heap, and reading stops at once.
        DiffBody.TooLarge early = streamingLineLimit(c, hasA, hasB, aPath);
        if (early != null) {
            tooLarge++;
            return finish(c, early, null, null, false, List.of(), 0, 0);
        }
        // If both pointers have the same oid, treat the content as equal without reading the object.
        if (hasA && hasB && !c.aNode().isEmpty() && !c.bNode().isEmpty()) {
            String oa = lfsOid(qa, aPath, c.aNode());
            String ob = lfsOid(qb, c.path(), c.bNode());
            if (oa != null && oa.equals(ob)) {
                if (c.kind() == 'M' && (!cfg.git() || c.oldKind() == c.newKind())) {
                    return null; // same content and same kind (or git output off): no item
                }
                return finish(c, new DiffBody.Text(List.of(), 0, 0), null, null, false, List.of(), 0, 0);
            }
        }
        Content ca = hasA ? read(qa, revA, aPath, c.aNode()) : null;
        Content cb = hasB ? read(qb, revB, c.path(), c.bNode()) : null;
        List<DiffBody.MissingObject> miss = new ArrayList<>();
        if (ca != null && ca.missing != null) {
            miss.addAll(missingOf(DiffSide.FROM, ca.missing, qa, revA));
        }
        if (cb != null && cb.missing != null) {
            miss.addAll(missingOf(DiffSide.TO, cb.missing, qb, revB));
        }
        if (!miss.isEmpty()) {
            for (DiffBody.MissingObject m : miss) {
                missing.add(m.object());
            }
            return finish(c, new DiffBody.ObjectMissing(miss), null, null, false, List.of(), 0, 0);
        }
        byte[] a = ca == null ? new byte[0] : ca.bytes;
        byte[] b = cb == null ? new byte[0] : cb.bytes;
        boolean binary = !cfg.allText() && (hasNul(a) || hasNul(b));
        boolean sameContent = hasA && hasB && Arrays.equals(a, b);
        if (c.kind() == 'M' && sameContent) {
            // Equal content means only the kind changed, which is an item only with git output.
            if (!cfg.git() || c.oldKind() == c.newKind()) {
                return null;
            }
            return finish(c, new DiffBody.Text(List.of(), 0, 0), a, b, false, List.of(), 0, 0);
        }
        if (!binary) {
            String why = lineLimit(a, b);
            if (why != null) {
                tooLarge++;
                return finish(c, new DiffBody.TooLarge(why.equals("lines") ? DiffLimitKind.SIDE_LINES : DiffLimitKind.LINE_BYTES,
                        why.equals("lines") ? cfg.sideMaxLines() : cfg.lineMaxBytes(), null), ca == null ? null : a,
                        cb == null ? null : b, false, List.of(), 0, 0);
            }
        }
        if (binary) {
            return finish(c, new DiffBody.Binary(), ca == null ? null : a, cb == null ? null : b, true, List.of(), 0, 0);
        }
        UnifiedDiff.Result r;
        try {
            r = UnifiedDiff.diff(a, b, cfg.text(), cfg.resultMaxBytes() == null ? Long.MAX_VALUE : cfg.resultMaxBytes(),
                    cfg.resultMaxLines() == null ? Long.MAX_VALUE : cfg.resultMaxLines());
        } catch (UnifiedDiff.ResultCapExceeded over) {
            // A result over a limit is not collected on the heap. If the line limit was hit first but the result also exceeds the byte
            // limit, the answer is the byte limit (the same as if the whole result had been built).
            boolean bytes = over.bytes();
            if (!bytes && cfg.resultMaxBytes() != null) {
                try {
                    UnifiedDiff.diff(a, b, cfg.text(), cfg.resultMaxBytes(), Long.MAX_VALUE);
                } catch (UnifiedDiff.ResultCapExceeded again) {
                    bytes = true;
                }
            }
            tooLarge++;
            return finish(c, bytes ? new DiffBody.TooLarge(DiffLimitKind.RESULT_BYTES, cfg.resultMaxBytes(), false)
                    : new DiffBody.TooLarge(DiffLimitKind.RESULT_LINES, cfg.resultMaxLines(), false), ca == null ? null : a,
                    cb == null ? null : b, false, List.of(), 0, 0);
        }
        if (!cfg.git()) {
            // git output off: adding or deleting an empty file, or a file left without hunks by whitespace options, is no item
            if ((c.kind() == 'A' || c.kind() == 'D') && a.length + b.length == 0 || r.hunks().isEmpty()) {
                return null;
            }
        } else if (c.kind() == 'M' && r.hunks().isEmpty() && c.oldKind() == c.newKind()) {
            return null;
        }
        long resultBytes = 0;
        long resultLines = 0;
        for (Hunk h : r.hunks()) {
            resultLines += h.lines().size();
            for (var line : h.lines()) {
                resultBytes += line.content().length;
            }
        }
        totalBytes += resultBytes;
        totalLines += resultLines;
        return finish(c, new DiffBody.Text(r.hunks(), r.added(), r.removed()), ca == null ? null : a, cb == null ? null : b,
                false, r.hunks(), r.added(), r.removed());
    }

    /**
     * Size of one side. If the caller only needs to know whether the size is below {@code below}, an upper bound under that
     * value may be returned instead of the exact size, which avoids following the delta chain. A missing LFS object has size 0.
     */
    private long sizeOf(Query q, int rev, byte[] path, long below) throws IOException {
        try {
            long bound = q.sizeBound(rev, path);
            if (bound < below) {
                return bound;
            }
            return q.size(rev, path);
        } catch (QueryException e) {
            if (e.kind() == HgErrorKind.LFS_MISSING) {
                return 0;
            }
            throw e;
        }
    }

    /** Only sides of at least this size are counted by streaming first; smaller sides are collected anyway and counted by {@link #lineLimit}. */
    private static final long STREAM_SCAN_FROM = 4L << 20;

    private record Scan(long lines, boolean lineTooLong, boolean hasNul) {}

    /** Streams one side and counts its lines, whether a line exceeds the limit and whether it has a NUL (only a fixed buffer is on the heap); {@code null} if the object is missing. */
    private @Nullable Scan scan(Query q, byte[] storedPath, String nodeHex) throws IOException {
        long[] lines = {0};
        long[] cur = {0};
        boolean[] flags = new boolean[2]; // 0: line too long, 1: NUL found
        Long lineMax = cfg.lineMaxBytes();
        java.io.OutputStream sink = new java.io.OutputStream() {
            @Override
            public void write(int b) {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] buf, int off, int len) {
                for (int i = off; i < off + len; i++) {
                    byte x = buf[i];
                    if (x == 0) {
                        flags[1] = true;
                    }
                    cur[0]++;
                    if (x == '\n') {
                        lines[0]++;
                        if (lineMax != null && cur[0] > lineMax) {
                            flags[0] = true;
                        }
                        cur[0] = 0;
                    }
                }
            }
        };
        try {
            FileContents.copy(q.state(), storedPath, nodeHex, storedPath, sink);
        } catch (QueryException e) {
            if (e.kind() == HgErrorKind.LFS_MISSING) {
                return null;
            }
            throw e;
        }
        if (cur[0] > 0) {
            lines[0]++;
            if (lineMax != null && cur[0] > lineMax) {
                flags[0] = true;
            }
        }
        return new Scan(lines[0], flags[0], flags[1]);
    }

    private DiffBody.@Nullable TooLarge streamingLineLimit(Candidate c, boolean hasA, boolean hasB, byte[] aPath) throws IOException {
        if (cfg.sideMaxLines() == null && cfg.lineMaxBytes() == null) {
            return null;
        }
        long sa = hasA ? sizeOf(qa, revA, aPath, STREAM_SCAN_FROM) : 0;
        long sb = hasB ? sizeOf(qb, revB, c.path(), STREAM_SCAN_FROM) : 0;
        if (sa < STREAM_SCAN_FROM && sb < STREAM_SCAN_FROM) {
            return null;
        }
        Scan a = hasA && sa >= STREAM_SCAN_FROM ? scan(qa, aPath, c.aNode()) : null;
        Scan b = hasB && sb >= STREAM_SCAN_FROM ? scan(qb, c.path(), c.bNode()) : null;
        if (!cfg.allText() && (a != null && a.hasNul() || b != null && b.hasNul())) {
            return null; // binary content is exempt from the line limits; continue with the normal path
        }
        for (Scan s : new Scan[] {a, b}) {
            if (s == null) {
                continue;
            }
            if (s.lineTooLong()) {
                return new DiffBody.TooLarge(DiffLimitKind.LINE_BYTES, cfg.lineMaxBytes(), null);
            }
            if (cfg.sideMaxLines() != null && s.lines() > cfg.sideMaxLines()) {
                return new DiffBody.TooLarge(DiffLimitKind.SIDE_LINES, cfg.sideMaxLines(), null);
            }
        }
        return null;
    }

    private @Nullable String lineLimit(byte[] a, byte[] b) {
        for (byte[] t : new byte[][] {a, b}) {
            int lines = 0;
            int cur = 0;
            for (byte x : t) {
                cur++;
                if (x == '\n') {
                    lines++;
                    if (cfg.lineMaxBytes() != null && cur > cfg.lineMaxBytes()) {
                        return "line";
                    }
                    cur = 0;
                }
            }
            if (cur > 0) {
                lines++;
                if (cfg.lineMaxBytes() != null && cur > cfg.lineMaxBytes()) {
                    return "line";
                }
            }
            if (cfg.sideMaxLines() != null && lines > cfg.sideMaxLines()) {
                return "lines";
            }
        }
        return null;
    }

    private static List<DiffBody.MissingObject> missingOf(DiffSide side, QueryException e, Query q, int rev) throws IOException {
        // the changeset that tried to read the object on that side
        io.github.search5.hg4j.NodeId at = rev < 0 ? null : io.github.search5.hg4j.NodeId.fromBytes(q.state().revlog().node(rev));
        List<DiffBody.MissingObject> out = new ArrayList<>();
        for (QueryException.MissingObject m : e.missing()) {
            out.add(new DiffBody.MissingObject(side, new LfsObjectRef(m.path(), m.oid(), m.size(),
                    m.largefile() ? ObjectKind.LARGEFILE : ObjectKind.LFS, at)));
        }
        return out;
    }

    private static boolean hasNul(byte[] t) {
        for (byte x : t) {
            if (x == 0) {
                return true;
            }
        }
        return false;
    }

    private Item finish(Candidate c, DiffBody body, byte @Nullable [] a, byte @Nullable [] b, boolean binary, List<Hunk> hunks,
            int added, int removed) throws IOException {
        byte[] text = render(c, body, a, b, binary, hunks);
        boolean same = a != null && b != null && Arrays.equals(a, b);
        return new Item(c.kind(), c.path(), c.oldPath(), c.oldKind(), c.newKind(), body, text, binary, hunks, added, removed, same);
    }

    // ---- text rendering ----

    static String mode(char kind) {
        return kind == 'x' ? "100755" : kind == 'l' ? "120000" : "100644";
    }

    private byte[] render(Candidate c, DiffBody body, byte @Nullable [] a, byte @Nullable [] b, boolean binary, List<Hunk> hunks)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (body instanceof DiffBody.ObjectMissing || body instanceof DiffBody.Skipped) {
            return new byte[0];
        }
        byte[] path = c.path();
        byte[] old = c.oldPath() != null ? c.oldPath() : path;
        boolean space = contains(path, (byte) ' ');
        boolean oldSpace = contains(old, (byte) ' ');
        if (!cfg.git()) {
            out.write(("diff -r " + a12 + " -r " + b12 + " ").getBytes(StandardCharsets.US_ASCII));
            out.write(path);
            out.write('\n');
            if (binary) {
                out.write("Binary file ".getBytes(StandardCharsets.US_ASCII));
                out.write(path);
                out.write(" has changed\n".getBytes(StandardCharsets.US_ASCII));
                return out.toByteArray();
            }
            if (!hunks.isEmpty()) {
                String da = cfg.noDates() ? (oldSpace && c.kind() != 'A' ? "\t" : "")
                        : "\t" + (c.kind() == 'A' ? DiffDates.EPOCH : dateA);
                String db = cfg.noDates() ? (space && c.kind() != 'D' ? "\t" : "")
                        : "\t" + (c.kind() == 'D' ? DiffDates.EPOCH : dateB);
                out.write("--- ".getBytes(StandardCharsets.US_ASCII));
                out.write(c.kind() == 'A' ? "/dev/null".getBytes(StandardCharsets.US_ASCII) : concat("a/", old));
                out.write((da + "\n").getBytes(StandardCharsets.US_ASCII));
                out.write("+++ ".getBytes(StandardCharsets.US_ASCII));
                out.write(c.kind() == 'D' ? "/dev/null".getBytes(StandardCharsets.US_ASCII) : concat("b/", path));
                out.write((db + "\n").getBytes(StandardCharsets.US_ASCII));
                UnifiedDiff.write(out, hunks);
            }
            return out.toByteArray();
        }
        out.write("diff --git ".getBytes(StandardCharsets.US_ASCII));
        out.write(concat("a/", old));
        out.write(' ');
        out.write(concat("b/", path));
        out.write('\n');
        if (c.kind() == 'A') {
            out.write(("new file mode " + mode(c.newKind()) + "\n").getBytes(StandardCharsets.US_ASCII));
        } else if (c.kind() == 'D') {
            out.write(("deleted file mode " + mode(c.oldKind()) + "\n").getBytes(StandardCharsets.US_ASCII));
        } else if (c.oldKind() != c.newKind()) {
            out.write(("old mode " + mode(c.oldKind()) + "\nnew mode " + mode(c.newKind()) + "\n").getBytes(StandardCharsets.US_ASCII));
        }
        if (c.kind() == 'C' || c.kind() == 'R') {
            String verb = c.kind() == 'C' ? "copy" : "rename";
            out.write((verb + " from ").getBytes(StandardCharsets.US_ASCII));
            out.write(old);
            out.write(('\n' + verb + " to ").getBytes(StandardCharsets.US_ASCII));
            out.write(path);
            out.write('\n');
        }
        if (binary && (c.kind() == 'C' || c.kind() == 'R') && a != null && b != null && Arrays.equals(a, b)) {
            return out.toByteArray(); // a binary copy or rename with equal content is the header only (observed Mercurial 7.2)
        }
        if (binary) {
            out.write(("index " + GitPatch.blobHash(c.kind() == 'A' ? null : a) + ".." + GitPatch.blobHash(c.kind() == 'D' ? null : b)
                    + "\n").getBytes(StandardCharsets.US_ASCII));
            out.write(GitPatch.patch(c.kind() == 'D' ? null : b));
            return out.toByteArray();
        }
        if (!hunks.isEmpty()) {
            out.write("--- ".getBytes(StandardCharsets.US_ASCII));
            out.write(c.kind() == 'A' ? "/dev/null".getBytes(StandardCharsets.US_ASCII) : concat("a/", old));
            out.write((c.kind() != 'A' && oldSpace ? "\t" : "").getBytes(StandardCharsets.US_ASCII));
            out.write('\n');
            out.write("+++ ".getBytes(StandardCharsets.US_ASCII));
            out.write(c.kind() == 'D' ? "/dev/null".getBytes(StandardCharsets.US_ASCII) : concat("b/", path));
            out.write((c.kind() != 'D' && space ? "\t" : "").getBytes(StandardCharsets.US_ASCII));
            out.write('\n');
            UnifiedDiff.write(out, hunks);
        }
        return out.toByteArray();
    }

    private static boolean contains(byte[] b, byte x) {
        for (byte y : b) {
            if (y == x) {
                return true;
            }
        }
        return false;
    }

    private static byte[] concat(String prefix, byte[] path) {
        byte[] p = prefix.getBytes(StandardCharsets.US_ASCII);
        byte[] out = Arrays.copyOf(p, p.length + path.length);
        System.arraycopy(path, 0, out, p.length, path.length);
        return out;
    }
}
