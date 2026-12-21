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
package io.github.search5.hg4j.internal.merge;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.format.ManifestCodec;
import io.github.search5.hg4j.internal.merge.MergeModel.Ent;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.revlog.Filelog;
import io.github.search5.hg4j.internal.revlog.Revlog;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * Per-request read access to repository data for a merge: manifests, file revisions, sizes and contents.
 *
 * <p>Instances hold {@link Filelog} handles, fingerprints and a small cache of recently read manifests, all scoped to one
 * request. It also tracks file revisions that a multi-step operation has computed but not yet written ("pending"
 * revisions), so later steps can read them as if they were stored. Paths are byte strings carried as ISO-8859-1 text, so
 * string order equals byte order.
 *
 * @apiNote Not thread safe; use one instance per request and discard it afterwards.
 * @implNote Large contents are never held as arrays when avoidable: equality, NUL detection and line counting use a
 *     streamed {@link Fingerprint} above {@link #streamMin}, and pending contents are kept only within a byte budget
 *     ({@link #cacheBudget}) and otherwise recomputed.
 */
public final class Files {
    /**
     * Guaranteed size of one input text of one file: 128 MiB. This is the basis of the default of
     * {@code HgLimits.mergeFileMaxBytes}; a merge follows the configured limit.
     */
    static final long MAX_TEXT = 128L << 20;

    /** Guaranteed number of lines of one input text: 8 Mi lines (16-byte lines in 128 MiB); basis of the default of {@code HgLimits.mergeFileMaxLines}. */
    static final long MAX_LINES = 8L << 20;

    /** Recomputes the content (without the copy-metadata header) of a pending file revision. */
    @FunctionalInterface
    interface Recipe {
        byte[] get() throws IOException;
    }

    /**
     * Returns the content (without the copy-metadata header) of a new file revision that the current transaction already
     * wrote, or {@code null}. A graft in progress reads earlier results back instead of recomputing them.
     */
    @FunctionalInterface
    interface Written {
        byte @Nullable [] get(String path, String node) throws IOException;
    }

    /**
     * A file revision that is not in the repository yet.
     *
     * <p>The record deliberately does not hold the content (holding every earlier result would cost sources x file size
     * of heap). Only recent contents are kept by {@link #remember}; otherwise the content is read back from the writer or
     * recomputed through {@code recipe}. When {@code external} is true (stored through LFS) the written text is a pointer,
     * so it is never read back from the writer.
     *
     * @param path file path
     * @param node 40-digit hex file node
     * @param p1 first parent node (hex) or {@code null}
     * @param p2 second parent node (hex) or {@code null}
     * @param length content length without the metadata header
     * @param copy copy source path and node, or {@code null}
     * @param recipe recomputes the content
     * @param external whether the revision is stored as an LFS pointer
     * @param streamer streams the content without building an array, or {@code null}
     */
    record Pending(String path, String node, @Nullable String p1, @Nullable String p2, long length, String @Nullable [] copy,
            Recipe recipe, boolean external, @Nullable Streamer streamer) {
        Pending(String path, String node, @Nullable String p1, @Nullable String p2, long length, String @Nullable [] copy,
                Recipe recipe, boolean external) {
            this(path, node, p1, p2, length, copy, recipe, external, null);
        }
    }

    /** Streams the content of a pending revision to a sink without building it as an array. */
    @FunctionalInterface
    interface Streamer {
        void copyTo(java.io.OutputStream out) throws IOException;
    }

    /**
     * Size above which a new file revision (from squash, graft, or text taken by a merge) is hashed and written as a stream
     * instead of an array. Lowered by tests to exercise the streaming path.
     */
    static volatile long streamNewMin = 8L << 20;

    /** Byte budget for remembered contents of pending revisions, so heap does not grow with the number of sources. Tests may lower it. */
    static volatile long cacheBudget = 48L << 20;

    private final LinkedHashMap<String, byte[]> recent = new LinkedHashMap<>(16, 0.75f, true);
    private long recentBytes;
    private @Nullable Written written;

    private final RepoState st;
    private final Map<String, Filelog> logs = new HashMap<>();
    private final Map<String, Pending> pending = new HashMap<>();
    private final LfsObjectAccess lfs;

    /**
     * Creates a reader for one request.
     *
     * @param st repository state to read from
     * @param lfs access to LFS objects of this repository
     */
    public Files(RepoState st, LfsObjectAccess lfs) {
        this.st = st;
        this.lfs = lfs;
    }

    RepoState state() {
        return st;
    }

    void addPending(Pending p) {
        pending.put(p.path() + "\0" + p.node(), p);
    }

    /** Remembers a pending revision's content as recent; contents above half of the budget are not kept, and the least recently used are dropped when the budget is exceeded. */
    void remember(String path, String node, byte[] content) {
        if (content.length > cacheBudget / 2) {
            return;
        }
        byte[] old = recent.put(path + "\0" + node, content);
        recentBytes += content.length - (old == null ? 0 : old.length);
        var it = recent.entrySet().iterator();
        while (recentBytes > cacheBudget && it.hasNext()) {
            Map.Entry<String, byte[]> e = it.next();
            recentBytes -= e.getValue().length;
            it.remove();
        }
    }

    /**
     * Size above which a file revision is judged (same content, contains NUL) by streaming instead of by array; the result
     * is the same either way. Tests lower it to compare both paths.
     */
    static volatile long streamMin = 1L << 20;

    /**
     * Fingerprint of a file revision's content, computed in one streamed pass without holding the content.
     *
     * @param length content length in bytes
     * @param sha256 SHA-256 of the content
     * @param nul whether the content contains a NUL byte
     * @param lines number of lines (a final unterminated piece counts as a line)
     */
    record Fingerprint(long length, byte[] sha256, boolean nul, long lines) {
        boolean same(Fingerprint o) {
            return length == o.length && java.util.Arrays.equals(sha256, o.sha256);
        }
    }

    private final Map<String, Fingerprint> prints = new HashMap<>();

    private boolean streams(Ent e) throws IOException {
        return size(e) > streamMin;
    }

    /** Whether both revisions are LFS and their pointers name the same oid, which proves equal content without reading the object. */
    boolean sameLfsObject(Ent x, Ent y) throws IOException {
        String oid = lfsOid(x);
        return oid != null && oid.equals(lfsOid(y));
    }

    private @Nullable String lfsOid(Ent e) throws IOException {
        if (pendingOf(e.path(), e.node()) != null) {
            return null;
        }
        int r = rev(e);
        Filelog fl = log(e.path());
        if ((fl.revlog().flags(r) & Revlog.FLAG_EXTSTORED) == 0) {
            return null;
        }
        try {
            return io.github.search5.hg4j.internal.lfs.LfsPointer.parse(fl.content(r)).oid();
        } catch (io.github.search5.hg4j.internal.lfs.PointerFormatException x) {
            return null;
        }
    }

    /** Whether two file revisions have the same content; large ones are compared by streamed fingerprint. */
    boolean sameContent(Ent x, Ent y) throws IOException {
        if (sameLfsObject(x, y)) {
            return true;
        }
        if (!streams(x) && !streams(y)) {
            return java.util.Arrays.equals(read(x), read(y));
        }
        return fingerprint(x).same(fingerprint(y));
    }

    /** Whether a file revision's content equals the given bytes. */
    boolean sameContent(Ent x, byte[] content) throws IOException {
        if (!streams(x)) {
            return java.util.Arrays.equals(read(x), content);
        }
        Fingerprint f = fingerprint(x);
        return f.length() == content.length && java.util.Arrays.equals(f.sha256(), sha256(content));
    }

    /** Whether the content contains a NUL byte; large contents are streamed. */
    boolean hasNul(Ent e) throws IOException {
        if (!streams(e)) {
            for (byte b : read(e)) {
                if (b == 0) {
                    return true;
                }
            }
            return false;
        }
        return fingerprint(e).nul();
    }

    /** Number of lines in the content; an unterminated final piece counts as one line. Large contents are streamed. */
    long lineCount(Ent e) throws IOException {
        if (streams(e)) {
            return fingerprint(e).lines();
        }
        byte[] c = read(e);
        long n = 0;
        for (byte b : c) {
            if (b == '\n') {
                n++;
            }
        }
        return n + (c.length > 0 && c[c.length - 1] != '\n' ? 1 : 0);
    }

    private static byte[] sha256(byte[] c) {
        return digest().digest(c);
    }

    private static java.security.MessageDigest digest() {
        try {
            return java.security.MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Returns the (cached) fingerprint of a revision, computed by streaming its content once. */
    Fingerprint fingerprint(Ent e) throws IOException {
        String key = e.path() + "\0" + e.node();
        Fingerprint f = prints.get(key);
        if (f == null) {
            java.security.MessageDigest md = digest();
            boolean[] nul = new boolean[1];
            long[] n = new long[1];
            long[] lf = new long[1];
            byte[] last = new byte[1];
            java.io.OutputStream sink = new java.io.OutputStream() {
                @Override
                public void write(int b) {
                    write(new byte[] {(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] buf, int off, int len) {
                    md.update(buf, off, len);
                    n[0] += len;
                    for (int i = off; i < off + len; i++) {
                        if (buf[i] == '\n') {
                            lf[0]++;
                        }
                    }
                    if (len > 0) {
                        last[0] = buf[off + len - 1];
                    }
                    if (!nul[0]) {
                        for (int i = off; i < off + len; i++) {
                            if (buf[i] == 0) {
                                nul[0] = true;
                                break;
                            }
                        }
                    }
                }
            };
            copyTo(e, sink);
            f = new Fingerprint(n[0], md.digest(), nul[0], lf[0] + (n[0] > 0 && last[0] != '\n' ? 1 : 0));
            prints.put(key, f);
        }
        return f;
    }

    /** Streams a revision's content (the object's content for LFS) to {@code out}; a pending revision uses the remembered or recomputed content. */
    void copyTo(Ent e, java.io.OutputStream out) throws IOException {
        Pending pd = pendingOf(e.path(), e.node());
        if (pd != null) {
            if (pd.streamer() != null) {
                pd.streamer().copyTo(out);
                return;
            }
            out.write(pendingContent(pd));
            return;
        }
        int r = rev(e);
        Filelog fl = log(e.path());
        if ((fl.revlog().flags(r) & Revlog.FLAG_EXTSTORED) != 0) {
            try (java.io.InputStream in = lfs.open(e.path(), fl.content(r))) {
                in.transferTo(out);
            }
            return;
        }
        fl.content(r, out);
    }

    /** Sets the reader of already written pending revisions (only while writing); {@code null} clears it. */
    void setWritten(@Nullable Written w) {
        this.written = w;
    }

    private byte[] pendingContent(Pending pd) throws IOException {
        String key = pd.path() + "\0" + pd.node();
        byte[] c = recent.get(key);
        if (c == null && written != null && !pd.external()) {
            c = written.get(pd.path(), pd.node());
        }
        if (c == null) {
            c = pd.recipe().get();
        }
        remember(pd.path(), pd.node(), c);
        return c;
    }

    @Nullable Pending pendingOf(String path, String node) {
        return pending.get(path + "\0" + node);
    }

    static String str(byte[] b) {
        return new String(b, StandardCharsets.ISO_8859_1);
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    /**
     * Reads the full manifest of a changeset in path order; revision {@code -1} (or the null manifest) gives an empty tree.
     *
     * @throws IOException on read failure
     * @throws RepoFormatException ({@code CORRUPT}) when the changeset's manifest revision is missing
     * @implNote Entries that equal one in a recently read manifest are shared, so memory grows with changed entries,
     *     not with the number of manifests (base, ours and theirs are mostly identical).
     */
    TreeMap<String, Ent> manifest(int rev) throws IOException {
        TreeMap<String, Ent> m = new TreeMap<>();
        if (rev < 0) {
            return m;
        }
        String mhex = st.changelog().read(rev).manifest();
        byte[] node = HexFormat.of().parseHex(mhex);
        boolean zero = true;
        for (byte b : node) {
            zero &= b == 0;
        }
        if (zero) {
            return m;
        }
        Revlog mr = st.manifestRevlog();
        int mrev = mr.find(node);
        if (mrev < 0) {
            throw new RepoFormatException(HgErrorKind.CORRUPT, "manifest of a changeset is missing");
        }
        ManifestCodec.forEachLine(mr.rawText(mrev), (t, ps, pe, ns, fe) -> {
            String p = new String(t, ps, pe - ps, StandardCharsets.ISO_8859_1);
            Ent shared = null;
            for (TreeMap<String, Ent> prev : recentManifests) {
                Ent o = prev.get(p);
                if (o != null && sameText(o.node(), t, ns, ns + 40) && sameText(o.flag(), t, ns + 40, fe)) {
                    shared = o;
                    break;
                }
            }
            if (shared != null) {
                m.put(shared.path(), shared);
            } else {
                m.put(p, new Ent(p, new String(t, ns, 40, StandardCharsets.ISO_8859_1),
                        new String(t, ns + 40, fe - ns - 40, StandardCharsets.ISO_8859_1)));
            }
        });
        if (recentManifests.size() == RECENT_MANIFESTS) {
            recentManifests.removeFirst();
        }
        recentManifests.addLast(m);
        return m;
    }

    /** Number of earlier manifests of the same request that are kept for entry sharing. */
    private static final int RECENT_MANIFESTS = 3;

    private static boolean sameText(String s, byte[] t, int from, int to) {
        if (s.length() != to - from) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) != (t[from + i] & 0xff)) {
                return false;
            }
        }
        return true;
    }
    private final java.util.ArrayDeque<TreeMap<String, Ent>> recentManifests = new java.util.ArrayDeque<>();

    /** Returns the filelog of a path, cached for the request. */
    Filelog log(String path) throws IOException {
        Filelog f = logs.get(path);
        if (f == null) {
            f = st.filelog(bytes(path));
            logs.put(path, f);
        }
        return f;
    }

    private int rev(Ent e) throws IOException {
        Filelog fl = log(e.path());
        int r = fl.revlog().find(HexFormat.of().parseHex(e.node()));
        if (r < 0) {
            throw new RepoFormatException(HgErrorKind.CORRUPT, "a file revision named by a manifest is missing");
        }
        return r;
    }

    /** Size recorded in the filelog without decoding the content; for LFS, the object size named by the pointer. */
    long size(Ent e) throws IOException {
        Pending pd = pendingOf(e.path(), e.node());
        if (pd != null) {
            return pd.length();
        }
        int r = rev(e);
        Filelog fl = log(e.path());
        if ((fl.revlog().flags(r) & Revlog.FLAG_EXTSTORED) != 0) {
            return lfs.size(fl.content(r));
        }
        return Math.max(0, fl.revlog().fullLength(r));
    }

    /** Content as an array (the object's content for LFS); a pending revision uses the remembered or recomputed content. */
    byte[] read(Ent e) throws IOException {
        Pending pd = pendingOf(e.path(), e.node());
        if (pd != null) {
            return pendingContent(pd);
        }
        int r = rev(e);
        Filelog fl = log(e.path());
        byte[] c = fl.content(r);
        if ((fl.revlog().flags(r) & Revlog.FLAG_EXTSTORED) != 0) {
            return lfs.read(e.path(), c);
        }
        return c;
    }

    /** Returns what is missing when the entry is an LFS revision whose object is absent; {@code null} for a pending revision, a plain file, or a present object. */
    MergeModel.Refused.@Nullable Missing missingOf(@Nullable Ent e) throws IOException {
        if (e == null || pendingOf(e.path(), e.node()) != null) {
            return null;
        }
        int r = rev(e);
        Filelog fl = log(e.path());
        if ((fl.revlog().flags(r) & Revlog.FLAG_EXTSTORED) == 0) {
            return null;
        }
        return lfs.probe(e.path(), fl.content(r));
    }

    private static final class Done extends IOException {
        private static final long serialVersionUID = 1L;

        Done() {
            super("header read");
        }
    }

    /**
     * Reads the start of a revision's stored text: the whole copy-metadata header when there is one, else a few bytes.
     *
     * @implNote Reading stops (through an internal {@code Done} exception) as soon as the header's closing marker is seen,
     *     so the full text is never built; it also stops after 64 KiB.
     */
    private static byte[] headOf(Filelog fl, int r) throws IOException {
        java.io.ByteArrayOutputStream head = new java.io.ByteArrayOutputStream();
        try {
            fl.revlog().rawText(r, new java.io.OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    write(new byte[] {(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] buf, int off, int len) throws IOException {
                    head.write(buf, off, len);
                    byte[] h = head.toByteArray();
                    if (h.length >= 2 && !(h[0] == 1 && h[1] == '\n') || h.length > (1 << 16)) {
                        throw new Done();
                    }
                    for (int i = 2; i + 1 < h.length; i++) {
                        if (h[i] == 1 && h[i + 1] == '\n') {
                            throw new Done();
                        }
                    }
                }
            });
        } catch (Done d) {
            // the header has been read completely
        }
        return head.toByteArray();
    }

    /**
     * Content length: the size recorded in the filelog minus the copy-metadata header.
     *
     * <p>The recorded size includes the header, so the header length matters exactly at a size limit (content of exactly
     * the limit). Without a header, or for LFS and pending revisions, this equals {@link #size}.
     */
    long contentSize(Ent e) throws IOException {
        long raw = size(e);
        if (pendingOf(e.path(), e.node()) != null) {
            return raw;
        }
        int r = rev(e);
        Filelog fl = log(e.path());
        if ((fl.revlog().flags(r) & Revlog.FLAG_EXTSTORED) != 0) {
            return raw;
        }
        byte[] h = headOf(fl, r);
        if (h.length < 4 || h[0] != 1 || h[1] != '\n') {
            return raw;
        }
        for (int i = 2; i + 1 < h.length; i++) {
            if (h[i] == 1 && h[i + 1] == '\n') {
                return Math.max(0, raw - (i + 2));
            }
        }
        return raw;
    }

    /** Returns the copy record as {@code {sourcePath, sourceNode}} (path as ISO-8859-1 bytes), or {@code null}. For LFS the record comes from the pointer metadata. */
    String @Nullable [] copy(Ent e) throws IOException {
        Pending pd = pendingOf(e.path(), e.node());
        if (pd != null) {
            return pd.copy();
        }
        int r = rev(e);
        Filelog fl = log(e.path());
        if ((fl.revlog().flags(r) & Revlog.FLAG_EXTSTORED) != 0) {
            Map<String, String> md = fl.metadata(r);
            String c = md.get("copy");
            String cr = md.get("copyrev");
            return c == null || cr == null ? null : new String[] {str(c.getBytes(StandardCharsets.UTF_8)), cr};
        }
        byte[] h = headOf(fl, r);
        if (h.length < 4 || h[0] != 1 || h[1] != '\n') {
            return null;
        }
        int end = -1;
        for (int i = 2; i + 1 < h.length; i++) {
            if (h[i] == 1 && h[i + 1] == '\n') {
                end = i;
                break;
            }
        }
        if (end < 0) {
            return null;
        }
        String c = null;
        String cr = null;
        int pos = 2;
        while (pos < end) {
            int nl = pos;
            while (nl < end && h[nl] != '\n') {
                nl++;
            }
            byte[] line = java.util.Arrays.copyOfRange(h, pos, nl);
            for (int i = 0; i + 1 < line.length; i++) {
                if (line[i] == ':' && line[i + 1] == ' ') {
                    String k = str(java.util.Arrays.copyOfRange(line, 0, i));
                    String v = str(java.util.Arrays.copyOfRange(line, i + 2, line.length));
                    if (k.equals("copy")) {
                        c = v;
                    } else if (k.equals("copyrev")) {
                        cr = v;
                    }
                    break;
                }
            }
            pos = nl + 1;
        }
        return c == null || cr == null ? null : new String[] {c, cr};
    }

    /** Returns the two parents of a file revision as hex nodes ({@code null} for absent); both {@code null} when the revision is unknown. */
    String[] parents(String path, String node) throws IOException {
        Pending p = pendingOf(path, node);
        if (p != null) {
            return new String[] {p.p1(), p.p2()};
        }
        Filelog fl = log(path);
        int r = fl.revlog().find(HexFormat.of().parseHex(node));
        if (r < 0) {
            return new String[] {null, null};
        }
        HexFormat h = HexFormat.of();
        int p1 = fl.revlog().p1(r);
        int p2 = fl.revlog().p2(r);
        return new String[] {p1 < 0 ? null : h.formatHex(fl.revlog().node(p1)), p2 < 0 ? null : h.formatHex(fl.revlog().node(p2))};
    }

    /** Whether {@code ancNode} is a proper ancestor of {@code descNode} in the filelog history (breadth-first over both parents). */
    boolean filelogAncestor(String path, String ancNode, String descNode) throws IOException {
        if (ancNode.equals(descNode)) {
            return false;
        }
        Set<String> seen = new HashSet<>();
        ArrayDeque<String> q = new ArrayDeque<>();
        q.add(descNode);
        while (!q.isEmpty()) {
            String n = q.poll();
            for (String p : parents(path, n)) {
                if (p == null) {
                    continue;
                }
                if (p.equals(ancNode)) {
                    return true;
                }
                if (seen.add(p)) {
                    q.add(p);
                }
            }
        }
        return false;
    }

    /** Whether the changeset that introduced the file revision is in {@code anc}; a pending revision never is. */
    boolean createdWithin(String path, String node, BitSet anc) throws IOException {
        if (pendingOf(path, node) != null) {
            return false;
        }
        Filelog fl = log(path);
        int r = fl.revlog().find(HexFormat.of().parseHex(node));
        return r >= 0 && fl.revlog().linkRev(r) >= 0 && anc.get(fl.revlog().linkRev(r));
    }

    /**
     * Returns the copy record of the revision that first appeared on this side (not in the base history): the first record
     * found walking first parents. Returns {@code null} on reaching the base history, or after 1,000,000 hops.
     */
    String @Nullable [] introCopy(Ent e, BitSet baseAnc) throws IOException {
        String node = e.node();
        for (int hop = 0; hop < 1000000; hop++) {
            String[] c = copy(new Ent(e.path(), node, ""));
            if (c != null) {
                return c;
            }
            String p = parents(e.path(), node)[0];
            if (p == null) {
                return null;
            }
            if (pendingOf(e.path(), p) == null) {
                Filelog fl = log(e.path());
                int pr = fl.revlog().find(HexFormat.of().parseHex(p));
                if (pr >= 0 && fl.revlog().linkRev(pr) >= 0 && baseAnc.get(fl.revlog().linkRev(pr))) {
                    return null;
                }
            }
            node = p;
        }
        return null;
    }
}
