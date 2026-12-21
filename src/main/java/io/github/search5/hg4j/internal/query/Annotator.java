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
import io.github.search5.hg4j.internal.diff.Bdiff;
import io.github.search5.hg4j.internal.diff.UnifiedDiff;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.format.ChangesetData;
import io.github.search5.hg4j.internal.revlog.Filelog;
import io.github.search5.hg4j.internal.revlog.Revlog;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;

/**
 * Computes the origin of every line of one file (annotate / blame).
 *
 * <p>Starting from the file revision at the revision being viewed, it finds all ancestors in the file history (filelog parents
 * and recorded copy information), puts them in an order where parents come first, and then determines the origin of every line
 * (the changeset that created it and its line number in that file) one revision at a time in that order. For revision V, the
 * text is aligned with its parents' texts: a line that matches the second parent takes the second parent's origin, another
 * line that matches the first parent takes the first parent's origin, and a line in neither parent belongs to the changeset
 * that created V. If the same line is in both parents, the second parent wins. If there is no first parent and the revision
 * records a copy, the copy source is the first parent (unless following copies is turned off).
 *
 * @implNote Within one filelog, revisions are read in revision order so a text can be rebuilt by applying one delta at a time.
 *     Heap grows with a few integers per file revision (one slot each) plus the text and origin arrays of revisions whose
 *     children have not read them yet; the order is chosen so that of two parents the deeper history is finished first, which
 *     keeps shallow side branches from piling up along the trunk. The link revision of a file revision is corrected to an
 *     ancestor of the viewed revision, because when several changesets create the same file revision the filelog records only
 *     the first one; a changeset that only changed the executable flag is not an origin. Text caches are limited
 *     ({@code CACHE_FILES} = 8 filelogs, {@code CACHE_BYTES} = 24 MiB each). A file larger than {@code maxBytes} or with more
 *     than {@code maxLines} lines ends with {@code RESOURCE}; this is checked for every revision that is read, not only the
 *     viewed one. Cancellation is polled between revisions and during line alignment.
 */
public final class Annotator {
    private Annotator() {}

    /**
     * Request options.
     *
     * @param follow follow recorded copies and renames into the source file's history
     * @param treatAsText annotate even if the file contains a NUL byte; otherwise such a file gives a binary result
     * @param cmp whitespace options of the line alignment
     * @param maxBytes largest text size of any revision that is read
     * @param maxLines largest line count of any revision that is read
     */
    public record Options(boolean follow, boolean treatAsText, UnifiedDiff.Options cmp, long maxBytes, long maxLines) {}

    /**
     * The changeset that is the origin of lines, and the file path there.
     *
     * @param rev revision number of the changeset
     * @param node its node
     * @param path path of the file in that changeset
     * @param user author bytes
     * @param time commit time in seconds since the epoch
     * @param tz time zone offset in seconds, as stored in the changeset
     */
    public record Origin(int rev, byte[] node, byte[] path, byte[] user, long time, int tz) {}

    /**
     * Annotation result.
     *
     * @param binary {@code true} if the file is binary and was not annotated; the other components are then empty
     * @param contents the text of all lines as one block
     * @param lineStart start offset of every line in {@code contents}, plus the total length as a last element
     * @param origins the distinct origins
     * @param originOf per line, the index into {@code origins}
     * @param originLine per line, its line number (from 1) in the origin's file
     */
    public record Result(boolean binary, byte[] contents, int[] lineStart, List<Origin> origins, int[] originOf, int[] originLine) {
        /** Returns the number of lines. */
        public int lineCount() {
            return lineStart.length - 1;
        }
    }

    private static final int CACHE_FILES = 8;
    private static final long CACHE_BYTES = 24L << 20;

    /**
     * Annotates a file at a revision.
     *
     * @param q query context
     * @param rev revision number
     * @param path repository path bytes
     * @param o options
     * @param cancelled polled during the work; when true the call ends with {@link CancellationException}; may be {@code null}
     * @return the result
     * @throws IOException on read failure
     * @throws QueryException {@code NOT_A_FILE} for a folder, {@code RESOURCE} if a revision exceeds the size or line limit
     * @throws CancellationException if {@code cancelled} became true
     */
    public static Result annotate(Query q, int rev, byte[] path, Options o, @Nullable BooleanSupplier cancelled) throws IOException {
        return new Run(q, rev, path, o, cancelled).run();
    }

    private static QueryException tooBig() {
        return new QueryException(HgErrorKind.RESOURCE, "the file is larger than the annotate limit");
    }

    /** The filelog of one file. */
    private record Fl(byte[] path, Filelog fl) {}

    /** One file revision that was read: text, line start table, and per line the origin index and origin line number. */
    private static final class Ver {
        byte[] text;
        int[] starts;
        int[] oid;
        int[] oline;
        int remaining;
    }

    private static final class Run {
        final Query q;
        final RepoState st;
        final int startRev;
        final byte[] startPath;
        final Options o;
        final @Nullable BooleanSupplier cancelled;
        final Map<Revlog, Revlog.TextCache> caches = new LinkedHashMap<>(16, 0.75f, true);
        final List<Fl> fls = new ArrayList<>();
        final Map<String, Integer> flIndex = new HashMap<>();
        final Map<String, Integer> originByPath = new HashMap<>();
        final List<Origin> origins = new ArrayList<>();
        @Nullable BitSet startAncestors;
        // File revision nodes as parallel int arrays (a few dozen bytes per revision even for long histories).
        int count;
        int[] nfl = new int[64];
        int[] nfrev = new int[64];
        int[] np1 = new int[64];
        int[] np2 = new int[64];
        int[] nadj = new int[64];
        int[] nchildren = new int[64];
        byte[] nstate = new byte[64];
        final Map<Long, Integer> nodeIndex = new HashMap<>();
        Ver[] vers = new Ver[64];

        Run(Query q, int rev, byte[] path, Options o, @Nullable BooleanSupplier cancelled) {
            this.q = q;
            this.st = q.state();
            this.startRev = rev;
            this.startPath = path;
            this.o = o;
            this.cancelled = cancelled;
        }

        void poll() {
            if (cancelled != null && cancelled.getAsBoolean()) {
                throw new CancellationException("cancelled");
            }
        }

        Result run() throws IOException {
            try {
                return doRun();
            } finally {
                for (Revlog.TextCache c : caches.values()) {
                    try {
                        c.close();
                    } catch (IOException ignored) {
                        // read-only resource: a failed close does not affect the result
                    }
                }
                caches.clear();
            }
        }

        int flOf(byte[] path, Filelog fl) {
            String k = new String(path, StandardCharsets.ISO_8859_1);
            Integer i = flIndex.get(k);
            if (i == null) {
                fls.add(new Fl(path, fl));
                i = fls.size() - 1;
                flIndex.put(k, i);
            }
            return i;
        }

        /** Finds or creates a node; {@code created[0]} is set to true if it was created. */
        int node(int fl, int frev, boolean[] created) throws IOException {
            long key = ((long) fl << 32) | (frev & 0xffffffffL);
            Integer i = nodeIndex.get(key);
            if (i != null) {
                created[0] = false;
                return i;
            }
            if (count == nfl.length) {
                int n = count * 2;
                nfl = Arrays.copyOf(nfl, n);
                nfrev = Arrays.copyOf(nfrev, n);
                np1 = Arrays.copyOf(np1, n);
                np2 = Arrays.copyOf(np2, n);
                nadj = Arrays.copyOf(nadj, n);
                nchildren = Arrays.copyOf(nchildren, n);
                nstate = Arrays.copyOf(nstate, n);
                vers = Arrays.copyOf(vers, n);
            }
            int idx = count++;
            nfl[idx] = fl;
            nfrev[idx] = frev;
            np1[idx] = -1;
            np2[idx] = -1;
            Fl f = fls.get(fl);
            nadj[idx] = adjusted(f.fl(), frev, f.path());
            nodeIndex.put(key, idx);
            created[0] = true;
            return idx;
        }

        Result doRun() throws IOException {
            Query.PathEntryInfo e = q.entry(startRev, startPath);
            if (e.folder()) {
                throw new QueryException(HgErrorKind.NOT_A_FILE, "not a file: a folder cannot be annotated");
            }
            Filelog fl = st.filelog(startPath);
            int frev = fl.revlog().find(HexFormat.of().parseHex(e.nodeHex()));
            if (frev < 0) {
                throw new RepoFormatException(HgErrorKind.CORRUPT, "a file revision named by a manifest is missing");
            }
            int f0 = flOf(startPath, fl);
            boolean[] created = new boolean[1];
            int start = node(f0, frev, created);
            if (!o.treatAsText()) {
                Ver probe = new Ver();
                readText(start, probe);
                if (hasNul(probe.text)) {
                    return new Result(true, new byte[0], new int[] {0}, List.of(), new int[0], new int[0]);
                }
            }
            // Step 1: find all ancestors and order them parents first (iterative depth-first, post-order).
            int[] order = new int[64];
            int norder = 0;
            int[] stack = new int[64];
            int sp = 0;
            stack[sp++] = start;
            while (sp > 0) {
                int v = stack[sp - 1];
                if (nstate[v] == 0) {
                    nstate[v] = 1;
                    poll();
                    int[] ps = parentsOf(v);
                    for (int k = 1; k >= 0; k--) {
                        if (ps[k] >= 0) {
                            if (k == 0) {
                                np1[v] = ps[0];
                            } else {
                                np2[v] = ps[1];
                            }
                            nchildren[ps[k]]++;
                            if (nstate[ps[k]] == 0) {
                                if (sp == stack.length) {
                                    stack = Arrays.copyOf(stack, sp * 2);
                                }
                                stack[sp++] = ps[k];
                            }
                        }
                    }
                } else {
                    sp--;
                    if (nstate[v] == 1) {
                        nstate[v] = 2;
                        if (norder == order.length) {
                            order = Arrays.copyOf(order, norder * 2);
                        }
                        order[norder++] = v;
                    }
                }
            }
            order = deeperParentFirst(order, norder, start);
            // Step 2: determine the origins one revision at a time, parents first.
            Ver last = null;
            for (int oi = 0; oi < norder; oi++) {
                poll();
                int v = order[oi];
                Ver ver = vers[v] != null ? vers[v] : new Ver();
                readText(v, ver);
                ver.remaining = nchildren[v];
                fill(v, ver);
                vers[v] = ver;
                for (int p : new int[] {np1[v], np2[v]}) {
                    if (p >= 0 && --vers[p].remaining == 0) {
                        vers[p] = null;
                    }
                }
                if (v == start) {
                    last = ver;
                }
            }
            Ver r = last;
            return new Result(false, r.text, r.starts, origins, r.oid, r.oline);
        }

        /**
         * Reorders the nodes so parents still come first and, for two parents, the one with the deeper history is finished first.
         * Finishing the deep side leaves only one text at its end, so the texts of shallow side branches do not pile up (one per
         * merge) while walking down the trunk; heap does not grow with the history length.
         */
        int[] deeperParentFirst(int[] parentsFirst, int n, int start) {
            int[] depth = new int[count];
            for (int i = 0; i < n; i++) {
                int v = parentsFirst[i];
                int a = np1[v] < 0 ? 0 : depth[np1[v]];
                int b = np2[v] < 0 ? 0 : depth[np2[v]];
                depth[v] = 1 + Math.max(a, b);
            }
            int[] out = new int[n];
            int done = 0;
            // A node can be pushed twice (two children), so the stack needs room for as many entries as edges.
            int[] stack = new int[2 * n + 1];
            byte[] state = new byte[count];
            int sp = 0;
            stack[sp++] = start;
            while (sp > 0) {
                int v = stack[sp - 1];
                if (state[v] == 0) {
                    state[v] = 1;
                    int a = np1[v];
                    int b = np2[v];
                    if (a >= 0 && b >= 0 && depth[a] < depth[b]) {
                        int t = a;
                        a = b;
                        b = t;
                    }
                    // what is pushed last is visited first
                    if (b >= 0 && state[b] == 0) {
                        stack[sp++] = b;
                    }
                    if (a >= 0 && state[a] == 0) {
                        stack[sp++] = a;
                    }
                } else {
                    sp--;
                    if (state[v] == 1) {
                        state[v] = 2;
                        out[done++] = v;
                    }
                }
            }
            return out;
        }

        static boolean hasNul(byte[] t) {
            for (byte b : t) {
                if (b == 0) {
                    return true;
                }
            }
            return false;
        }

        /** Determines the origin of each line of revision {@code v}: inherited from a parent or its own. */
        void fill(int v, Ver ver) throws IOException {
            int n = ver.starts.length - 1;
            int[] oid = new int[n];
            int[] oline = new int[n];
            Arrays.fill(oid, -1);
            int left = n;
            for (int k = 1; k >= 0 && left > 0; k--) { // second parent first
                int p = k == 1 ? np2[v] : np1[v];
                if (p < 0) {
                    continue;
                }
                Ver pv = vers[p];
                if (Arrays.equals(pv.text, ver.text) && (k == 1 || np2[v] < 0)) {
                    // Equal text is inherited without line alignment (the second parent goes first, so the first parent only
                    // when there is no second parent).
                    for (int i = 0; i < n; i++) {
                        if (oid[i] < 0) {
                            oid[i] = pv.oid[i];
                            oline[i] = pv.oline[i];
                            left--;
                        }
                    }
                    continue;
                }
                List<int[]> blocks = UnifiedDiff.matchedBlocks(pv.text, pv.starts, ver.text, ver.starts, o.cmp(), cancelled);
                for (int[] bl : blocks) {
                    int len = bl[1] - bl[0];
                    for (int i = 0; i < len; i++) {
                        int b = bl[2] + i;
                        if (oid[b] < 0) {
                            oid[b] = pv.oid[bl[0] + i];
                            oline[b] = pv.oline[bl[0] + i];
                            left--;
                        }
                    }
                }
            }
            if (left > 0) {
                int own = originOf(v);
                for (int i = 0; i < n; i++) {
                    if (oid[i] < 0) {
                        oid[i] = own;
                        oline[i] = i + 1;
                    }
                }
            }
            ver.oid = oid;
            ver.oline = oline;
        }

        Revlog.TextCache cacheFor(Revlog rl) {
            Revlog.TextCache c = caches.get(rl);
            if (c == null) {
                if (caches.size() >= CACHE_FILES) {
                    var it = caches.entrySet().iterator();
                    var eldest = it.next();
                    try {
                        eldest.getValue().close();
                    } catch (IOException ignored) {
                        // ignore close failures
                    }
                    it.remove();
                }
                c = new Revlog.TextCache(CACHE_BYTES, (int) Math.min(CACHE_BYTES, o.maxBytes() + 1));
                caches.put(rl, c);
            }
            return c;
        }

        /** Reads the text and line start table of a revision; exceeding the size or line limit raises {@code RESOURCE}. */
        void readText(int v, Ver ver) throws IOException {
            if (ver.text != null) {
                return;
            }
            HeapInjection.point("annotate.read");
            Fl f = fls.get(nfl[v]);
            int frev = nfrev[v];
            Revlog rl = f.fl().revlog();
            byte[] t;
            if (FilelogReads.isLfs(st, f.fl(), frev)) {
                LimitedOut out = new LimitedOut(o.maxBytes());
                FilelogReads.copy(st, f.fl(), frev, f.path(), out);
                t = out.toByteArray();
            } else {
                if (rl.fullLength(frev) > o.maxBytes() + (1 << 20)) {
                    throw tooBig();
                }
                t = f.fl().contentCached(frev, cacheFor(rl));
                if (t.length > o.maxBytes()) {
                    throw tooBig();
                }
            }
            int[] s = Bdiff.lineStarts(t);
            if (s.length - 1 > o.maxLines()) {
                throw tooBig();
            }
            ver.text = t;
            ver.starts = s;
        }

        /** Output that stops collecting and ends with {@code RESOURCE} when the limit is exceeded (used for reading LFS objects). */
        static final class LimitedOut extends OutputStream {
            private final long max;
            private final ByteArrayOutputStream buf = new ByteArrayOutputStream();

            LimitedOut(long max) {
                this.max = max;
            }

            @Override
            public void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                if (buf.size() + (long) len > max) {
                    throw tooBig();
                }
                buf.write(b, off, len);
            }

            byte[] toByteArray() {
                return buf.toByteArray();
            }
        }

        /** The changeset that created this file revision (the link revision, corrected to an ancestor of the viewed revision). */
        int adjusted(Filelog fl, int frev, byte[] path) throws IOException {
            int lr = fl.revlog().linkRev(frev);
            BitSet anc = startAncestors;
            if (anc == null) {
                anc = Query.ancestors(st.revlog(), startRev);
                startAncestors = anc;
            }
            if (lr >= 0 && anc.get(lr)) {
                return lr;
            }
            // When several changesets create the same file revision (same content and parents), the filelog records the first one.
            // Look among the ancestors of the viewed revision for the one that introduced that file revision (neither parent holds
            // that node). A changeset that only changed the executable flag is not an origin even if it lists the file.
            byte[] node = fl.revlog().node(frev);
            String want = HexFormat.of().formatHex(node);
            for (int a = anc.previousSetBit(startRev); a >= 0; a = anc.previousSetBit(a - 1)) {
                ChangesetData d = st.changelog().read(a);
                boolean listed = false;
                for (byte[] f : d.files()) {
                    if (Arrays.equals(f, path)) {
                        listed = true;
                        break;
                    }
                }
                if (!listed) {
                    continue;
                }
                Revlog cl = st.revlog();
                if (holds(a, path, want) && !holds(cl.p1(a), path, want) && !holds(cl.p2(a), path, want)) {
                    return a;
                }
            }
            return lr;
        }

        private boolean holds(int rev, byte[] path, String want) throws IOException {
            if (rev < 0) {
                return false;
            }
            ManifestText m = q.mf(rev);
            int line = m.find(path);
            return line >= 0 && m.nodeHex(line).equals(want);
        }

        /** Parent nodes as two slots (-1 if absent): the parents in the same filelog and, if the first is missing, the recorded copy source (when following is on). */
        int[] parentsOf(int v) throws IOException {
            Fl f = fls.get(nfl[v]);
            Revlog rl = f.fl().revlog();
            int frev = nfrev[v];
            int p1 = rl.p1(frev);
            int p2 = rl.p2(frev);
            int a = -1;
            int b = -1;
            boolean[] created = new boolean[1];
            if (p1 >= 0) {
                a = node(nfl[v], p1, created);
            } else if (o.follow()) {
                Map<String, String> md = f.fl().metadata(frev);
                String copy = md.get("copy");
                String copyrev = md.get("copyrev");
                if (copy != null && copyrev != null) {
                    byte[] cp = copy.getBytes(StandardCharsets.UTF_8);
                    Filelog cfl = st.filelog(cp);
                    int cr = cfl.revlog().find(HexFormat.of().parseHex(copyrev));
                    if (cr < 0) {
                        throw new RepoFormatException(HgErrorKind.CORRUPT, "a copy source named by a filelog is missing");
                    }
                    a = node(flOf(cp, cfl), cr, created);
                }
            }
            if (p2 >= 0) {
                b = node(nfl[v], p2, created);
            }
            return new int[] {a, b};
        }

        int originOf(int v) throws IOException {
            Fl f = fls.get(nfl[v]);
            String key = nadj[v] + ":" + new String(f.path(), StandardCharsets.ISO_8859_1);
            Integer id = originByPath.get(key);
            if (id != null) {
                return id;
            }
            ChangesetData d = st.changelog().read(nadj[v]);
            origins.add(new Origin(nadj[v], st.revlog().node(nadj[v]), f.path(), d.user(), d.time(), d.tz()));
            originByPath.put(key, origins.size() - 1);
            return origins.size() - 1;
        }
    }
}
