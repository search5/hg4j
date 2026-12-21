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
import io.github.search5.hg4j.internal.common.RepoPathRules;
import io.github.search5.hg4j.internal.merge.MergeModel.Conflict;
import io.github.search5.hg4j.internal.merge.MergeModel.Content;
import io.github.search5.hg4j.internal.merge.MergeModel.Dec;
import io.github.search5.hg4j.internal.merge.MergeModel.Ent;
import io.github.search5.hg4j.internal.merge.MergeModel.Kind;
import io.github.search5.hg4j.internal.merge.MergeModel.Plan;
import io.github.search5.hg4j.internal.merge.MergeModel.Refused;
import io.github.search5.hg4j.internal.merge.MergeModel.Res;
import io.github.search5.hg4j.internal.merge.MergeModel.Shape;
import io.github.search5.hg4j.internal.revlog.Filelog;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;

/**
 * Computes a tree-level three-way merge of two manifests.
 *
 * <p>The merge decides one path at a time. With several merge bases, each base produces its own decision per path and the
 * decisions are combined by a fixed precedence (see {@code combine}). Renames and copies are followed through copy
 * records, including whole-directory moves, before the per-path decisions are made. File contents are read only when a
 * decision needs them, and the content of one file is dropped once its result is known.
 *
 * <p>The result is a {@link Plan}: the paths whose result differs from the local side, the conflicts and the warnings.
 * Nothing is written to the repository here.
 *
 * @apiNote Not thread safe; use one instance per merge request. Reading may poll {@link Options#cancelled}; when it
 *     reports true the merge stops with a {@link Refused} of kind {@code CANCELLED}. Needed LFS objects that are missing are
 *     collected over the whole computation and reported together as one {@code LFS_MISSING} refusal. A file text above
 *     {@link Options#mergeFileMaxBytes} or with more than {@link Options#mergeFileMaxLines} lines is refused as
 *     {@code TOO_LARGE} only when its contents have to be compared or merged.
 * @implNote The local side is called {@code a} or "ours", the other side {@code c} or "theirs", the base {@code b}. A
 *     decision is a {@link Shape} (its outcome class against one base) plus a {@link Res}.
 */
public final class TreeMerge {
    /** Mutable options of a merge; the defaults follow the guaranteed limits. */
    public static final class Options {
        /** Whether copies and renames are traced (default true). */
        public boolean followCopies = true;
        /** Whether {@code .hgsigs} is merged as the union of both sides instead of conflicting. */
        public boolean unionHgsigs;
        /** Limit on one input text of a line merge in bytes; the default is the guaranteed size ({@code HgLimits.mergeFileMaxBytes} is applied by the caller). */
        public long mergeFileMaxBytes = Files.MAX_TEXT;
        /** Limit on the number of lines of one input text of a line merge ({@code HgLimits.mergeFileMaxLines} is applied by the caller). */
        public long mergeFileMaxLines = Files.MAX_LINES;
        /** Label of the local side in conflict markers (default {@code working copy}). */
        public byte[] labelOurs = "working copy".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        /** Label of the other side in conflict markers (default {@code merge rev}). */
        public byte[] labelTheirs = "merge rev".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        /** Polled while merging; when it returns true the merge is cancelled. May be {@code null}. */
        public @Nullable BooleanSupplier cancelled;
    }

    /** Path prefix of largefiles standins. */
    static final String LARGE_PREFIX = ".hglf/";

    private final Files files;
    private final Options opt;
    private final java.util.Set<MergeModel.Warning> warnings = new java.util.LinkedHashSet<>();
    /** LFS objects needed by this computation but missing, de-duplicated by path and oid. */
    private final java.util.Map<String, Refused.Missing> lfsMissing = new java.util.TreeMap<>();

    /**
     * Creates a merge calculator.
     *
     * @param files reader for the repository data of this request
     * @param opt merge options
     */
    public TreeMerge(Files files, Options opt) {
        this.files = files;
        this.opt = opt;
    }

    // ------------------------------------------------------------------ choosing bases

    /**
     * Finds the lowest common ancestors of two revisions.
     *
     * @param cl the changelog
     * @param a first revision
     * @param b second revision
     * @return the common ancestors that are not ancestors of another common ancestor, in ascending revision order
     * @implNote Walks the common ancestor set from the highest revision down, propagating "covered" marks to parents, so a
     *     common ancestor that is reachable from another one is skipped.
     */
    public static List<Integer> lowestCommonAncestors(io.github.search5.hg4j.internal.revlog.Revlog cl, int a, int b) {
        BitSet aa = io.github.search5.hg4j.internal.query.Query.ancestors(cl, a);
        BitSet bb = io.github.search5.hg4j.internal.query.Query.ancestors(cl, b);
        BitSet common = (BitSet) aa.clone();
        common.and(bb);
        BitSet reach = new BitSet();
        List<Integer> out = new ArrayList<>();
        for (int r = common.length() - 1; r >= 0; r--) {
            boolean in = common.get(r);
            boolean covered = reach.get(r);
            if (in && !covered) {
                out.add(r);
            }
            if (in || covered) {
                int p1 = cl.p1(r);
                int p2 = cl.p2(r);
                if (p1 >= 0) {
                    reach.set(p1);
                }
                if (p2 >= 0) {
                    reach.set(p2);
                }
            }
        }
        java.util.Collections.reverse(out);
        return out;
    }

    // ------------------------------------------------------------------ computation

    /**
     * Merges the manifests of two changesets.
     *
     * @param aRev local changeset revision
     * @param cRev other changeset revision
     * @param baseRevs merge base revisions; when empty, an empty tree is the base
     * @return the merge plan
     * @throws IOException on read failure
     * @throws Refused for cancellation, size limits, missing LFS objects, or repository corruption
     */
    public Plan merge(int aRev, int cRev, List<Integer> baseRevs) throws IOException {
        return merge(files.manifest(aRev), files.manifest(cRev), baseRevs);
    }

    /**
     * Merges two manifests that are already read (or are intermediate results not yet in the repository).
     *
     * @param a local manifest
     * @param c other manifest
     * @param baseRevs merge base revisions; when empty, an empty tree is the base
     * @return the merge plan
     * @throws IOException on read failure
     * @throws Refused for cancellation, size limits, missing LFS objects, or repository corruption
     */
    public Plan merge(TreeMap<String, Ent> a, TreeMap<String, Ent> c, List<Integer> baseRevs) throws IOException {
        return merge(a, c, baseRevs, -1, -1);
    }

    /**
     * Merges two manifests, optionally as a graft.
     *
     * <p>For a graft the base is the parent of the source, and the point where the destination and the source diverged is
     * separate; copy records are followed relative to that divergence point (the common ancestors of destination and source).
     *
     * @param a local manifest
     * @param c other manifest
     * @param baseRevs merge base revisions; when empty, an empty tree is the base
     * @param destRev repository revision that the destination sits on (the intermediate result stacked on it is {@code a}),
     *     or {@code -1} for a plain merge
     * @param srcRev source revision, or {@code -1} for a plain merge
     * @return the merge plan
     * @throws IOException on read failure
     * @throws Refused for cancellation, size limits, missing LFS objects, or repository corruption
     * @implNote Bases are processed in ascending changeset node order, which fixes the order of the combination. A name that
     *     exists in any divergence point counts as "a name that existed there", independent of revision numbers, nodes and the
     *     parent order of the merge (observed in Mercurial 7.2 and its Rust extension).
     */
    public Plan merge(TreeMap<String, Ent> a, TreeMap<String, Ent> c, List<Integer> baseRevs, int destRev, int srcRev) throws IOException {
        warnings.clear();
        lfsMissing.clear();
        Trace trace = null;
        if (destRev >= 0 && srcRev >= 0) {
            io.github.search5.hg4j.internal.revlog.Revlog rl = files.state().revlog();
            List<Integer> lcas = lowestCommonAncestors(rl, destRev, srcRev);
            if (!lcas.isEmpty()) {
                BitSet common = io.github.search5.hg4j.internal.query.Query.ancestors(rl, destRev);
                common.and(io.github.search5.hg4j.internal.query.Query.ancestors(rl, srcRev));
                // With several divergence points, a name present in any of them counts as an old name.
                Map<String, Ent> union = new TreeMap<>();
                for (int lca : lcas) {
                    for (Map.Entry<String, Ent> e : files.manifest(lca).entrySet()) {
                        union.putIfAbsent(e.getKey(), e.getValue());
                    }
                }
                trace = new Trace(union, common);
            }
        }
        List<Integer> bases = new ArrayList<>(baseRevs);
        io.github.search5.hg4j.internal.revlog.Revlog cl = files.state().revlog();
        bases.sort((x, y) -> Arrays.compareUnsigned(cl.node(x), cl.node(y)));
        List<Map<String, Dec>> per = new ArrayList<>();
        // per base: local files carried along with the other side's directory move (old path -> new path)
        List<Map<String, String>> carried = new ArrayList<>();
        // per base: rename observations used by crossedMoves
        List<Renames> renames = new ArrayList<>();
        if (bases.isEmpty()) {
            carried.add(new HashMap<>());
            renames.add(new Renames());
            per.add(mergeBase(new TreeMap<>(), a, c, -1, null, true, carried.get(0), renames.get(0)));
        } else {
            for (int b : bases) {
                carried.add(new HashMap<>());
                renames.add(new Renames());
                per.add(mergeBase(files.manifest(b), a, c, b, trace, bases.size() == 1, carried.get(carried.size() - 1),
                        renames.get(renames.size() - 1)));
            }
        }
        voidOvertakenMoves(per, carried);
        Set<String> paths = new TreeSet<>();
        for (Map<String, Dec> m : per) {
            paths.addAll(m.keySet());
        }
        TreeMap<String, Res> changes = new TreeMap<>();
        Plan plan = new Plan(a, changes);
        for (String p : paths) {
            check();
            Dec d = combined(per, p);
            if (d == null) {
                continue;
            }
            Res r = d.res();
            if (!isNoChange(r, a.get(p))) {
                changes.put(p, r);
            }
        }
        crossedMoves(renames, changes);
        if (!lfsMissing.isEmpty()) {
            Refused all = Refused.lfsMissing(lfsMissing.values());
            throw all;
        }
        collisions(plan, a, c);
        plan.warnings.addAll(warnings);
        for (Map.Entry<String, Res> e : changes.entrySet()) {
            if (e.getValue().type == Res.Type.CONFLICT) {
                plan.conflicts.add(new Conflict(e.getKey(), e.getValue().kind));
            }
        }
        return plan;
    }

    private static @Nullable Dec combined(List<Map<String, Dec>> per, String path) {
        Dec d = null;
        for (Map<String, Dec> m : per) {
            Dec x = m.get(path);
            if (x != null) {
                d = d == null ? x : combine(d, x);
            }
        }
        return d;
    }

    /**
     * Voids a base's decision that carried a local file to a new path through the other side's directory move when another
     * base decides the new path as "adopt theirs". That base then counts as not having decided the old path, which is left
     * to the remaining bases (or stays as the local file).
     */
    private static void voidOvertakenMoves(List<Map<String, Dec>> per, List<Map<String, String>> carried) {
        for (int i = 0; i < per.size(); i++) {
            for (Map.Entry<String, String> move : carried.get(i).entrySet()) {
                Dec result = combined(per, move.getValue());
                Dec here = per.get(i).get(move.getValue());
                if (result != null && result.shape() == Shape.ADOPT_THEIRS && (here == null || here.shape() != Shape.ADOPT_THEIRS)) {
                    per.get(i).remove(move.getKey());
                }
            }
        }
    }

    private void noteMissing(Refused thrown, @Nullable Ent... ents) throws IOException {
        for (Refused.Missing m : thrown.missing()) {
            lfsMissing.put(m.path() + "\0" + m.oid(), m);
        }
        for (Ent e : ents) {
            Refused.Missing m = files.missingOf(e);
            if (m != null) {
                lfsMissing.put(m.path() + "\0" + m.oid(), m);
            }
        }
    }

    private void check() {
        if (opt.cancelled != null && opt.cancelled.getAsBoolean()) {
            throw new Refused(HgErrorKind.CANCELLED, "cancelled");
        }
    }

    private static boolean isNoChange(Res r, @Nullable Ent ours) {
        if (r.type == Res.Type.ABSENT) {
            return ours == null;
        }
        if (r.type == Res.Type.ENTRY && ours != null) {
            return r.entry.path().equals(ours.path()) && r.entry.node().equals(ours.node()) && r.flag.equals(ours.flag());
        }
        return false;
    }

    // ------------------------------------------------------------------ combining several bases

    /** Observations from one base: new files moved along with a directory move, and renames that received the other side's edit. */
    private static final class Renames {
        /** Old path of a new file that followed a directory move; the first character of the key names the owning side ({@code a} local, {@code c} other). */
        final Set<String> moved = new HashSet<>();
        /** Same key shape -> the other side's edited source that went into the merge of that file. */
        final Map<String, Followed> followed = new HashMap<>();
    }

    private record Followed(String source, Ent base, @Nullable Ent ours, @Nullable Ent theirs) {}

    /**
     * Resolves contradictory decisions of two bases: one base moves file {@code d} along with a directory move, another puts
     * the other side's edited source {@code o} into the merge of {@code d}. The two cannot stand together (Mercurial aborts
     * here); this library turns {@code o} into a delete-versus-edit conflict so the edit is not silently left only at the
     * old name.
     */
    private static void crossedMoves(List<Renames> renames, TreeMap<String, Res> changes) {
        for (Renames movedIn : renames) {
            for (Renames followedIn : renames) {
                for (String key : movedIn.moved) {
                    Followed f = followedIn.followed.get(key);
                    if (f != null) {
                        Ent kept = Objects.requireNonNull(f.ours() != null ? f.ours() : f.theirs());
                        changes.put(f.source(), Res.conflict(Kind.DELETE, Res.entry(kept, kept.flag()), f.base(), f.ours(), f.theirs(), false,
                                kept.flag()));
                    }
                }
            }
        }
    }

    private static Dec combine(Dec x, Dec y) {
        Shape s = x.shape();
        Shape t = y.shape();
        if (followed(s) != followed(t)) {
            Dec follow = followed(s) ? x : y;
            Dec other = followed(s) ? y : x;
            // Another base's delete-versus-edit wins as a conflict; "adopt theirs" keeps the file under the followed name too (when it was edited or new).
            if (other.shape() == Shape.DELETE_AGAINST_EDIT) {
                // local moved the file and the other side kept it as in the base: the new name already has the text, so it stays deleted
                return follow.shape() == Shape.MOVED_AWAY_THEIRS_UNCHANGED ? new Dec(Shape.STAYS_DELETED, Res.ABSENT) : other;
            }
            if (other.shape() == Shape.ADOPT_THEIRS) {
                return follow.shape() == Shape.FOLLOWED_UNCHANGED || follow.shape() == Shape.MOVED_AWAY_THEIRS_UNCHANGED
                        ? new Dec(Shape.STAYS_DELETED, Res.ABSENT) : other;
            }
            // criss-cross with opposite moves: one base left this name and another merged two texts into it, so the file stays (independent of node order)
            if (other.shape() == Shape.CONTENTS_MERGED) {
                return other;
            }
            if (other.shape() == Shape.OURS_STANDS && follow.shape() == Shape.FOLLOWED_NEW) {
                return follow;
            }
        }
        if (followed(s)) {
            s = Shape.FILE_REMOVED;
        }
        if (followed(t)) {
            t = Shape.FILE_REMOVED;
        }
        if (s == Shape.SAME) {
            return y;
        }
        if (t == Shape.SAME) {
            return x;
        }
        if (s == t) {
            // same shape: equal results are that result; differing ones (both CONTENTS_MERGED) take the result of the base with the smallest changeset node (the first in call order)
            return x;
        }
        if (pair(s, t, Shape.STAYS_DELETED, Shape.ADOPT_THEIRS) || pair(s, t, Shape.STAYS_DELETED, Shape.DELETE_AGAINST_EDIT)) {
            return new Dec(Shape.STAYS_DELETED, Res.ABSENT);
        }
        if (pair(s, t, Shape.DELETE_AGAINST_EDIT, Shape.OURS_STANDS) || pair(s, t, Shape.DELETE_AGAINST_EDIT, Shape.ADOPT_THEIRS)) {
            return s == Shape.DELETE_AGAINST_EDIT ? x : y;
        }
        if (pair(s, t, Shape.OURS_STANDS, Shape.ADOPT_THEIRS) || pair(s, t, Shape.OURS_STANDS, Shape.CONTENTS_MERGED) || pair(s, t, Shape.OURS_STANDS, Shape.FILE_REMOVED)) {
            return s == Shape.OURS_STANDS ? x : y;
        }
        if (pair(s, t, Shape.ADOPT_THEIRS, Shape.CONTENTS_MERGED)) {
            return s == Shape.ADOPT_THEIRS ? x : y;
        }
        return x;
    }

    private static boolean followed(Shape s) {
        return s == Shape.FOLLOWED || s == Shape.FOLLOWED_UNCHANGED || s == Shape.FOLLOWED_NEW || s == Shape.MOVED_AWAY_THEIRS_UNCHANGED;
    }

    private static boolean pair(Shape s, Shape t, Shape p, Shape q) {
        return s == p && t == q || s == q && t == p;
    }

    // ------------------------------------------------------------------ merging against one base

    private static String parent(String p) {
        int i = p.lastIndexOf('/');
        return i < 0 ? "" : p.substring(0, i);
    }

    /** Tree of the divergence point and the common ancestors of both sides; the reference for copy tracing in a graft. */
    private record Trace(Map<String, Ent> manifest, BitSet anc) {}

    /**
     * Follows the copy records of one side's files to find new names that reach an accepted source.
     *
     * @param exclude names that already existed (a name in here is not a new name)
     * @param accept names accepted as a source
     * @param side the manifest of the side being traced
     * @param anc revisions in this set end the walk
     * @param deep when true, a source created outside {@code anc} is followed further through its own copy record (graft)
     * @param holder the other side's tree: the walk stops when it holds the same file under the accepted source name
     * @return new name to source path
     * @implNote The chain length is unbounded; only cycles in a damaged history are stopped. A source that is not in
     *     {@code accept} is an intermediate name and the walk continues from that file revision.
     */
    private Map<String, String> traceCopies(Map<String, Ent> exclude, Map<String, Ent> accept, Map<String, Ent> side, BitSet anc, boolean deep,
            Map<String, Ent> holder) throws IOException {
        Map<String, String> out = new HashMap<>();
        for (Map.Entry<String, Ent> e : side.entrySet()) {
            String b = e.getKey();
            if (exclude.containsKey(b)) {
                continue;
            }
            Ent cur = e.getValue();
            String best = null;
            // no limit on chain length; only a cycle in a damaged history is stopped
            Set<String> seen = new HashSet<>();
            while (seen.add(cur.path() + "\0" + cur.node())) {
                String[] cp = files.introCopy(cur, anc);
                if (cp == null) {
                    break;
                }
                if (accept.containsKey(cp[0])) {
                    best = cp[0];
                    Ent held = holder.get(cp[0]);
                    if (!deep || files.createdWithin(cp[0], cp[1], anc)
                            || held != null && descends(accept.get(cp[0]), held)) {
                        break;
                    }
                }
                // a source not in the base is an intermediate name: continue from that file revision
                cur = new Ent(cp[0], cp[1], "");
            }
            if (best != null) {
                out.put(b, best);
            }
        }
        return out;
    }

    /**
     * Whether {@code ya} is a modification of the same file as {@code ba}: a descendant in the filelog history, a revert to an
     * older revision, or a file that came back through another name.
     *
     * @implNote Returns {@code true} when {@code ba} is {@code null} or when reading fails with an {@link IOException}.
     */
    private boolean descends(@Nullable Ent ba, Ent ya) {
        if (ba == null) {
            return true;
        }
        try {
            return ba.node().equals(ya.node()) || files.filelogAncestor(ya.path(), ba.node(), ya.node()) || sameCopyOrigin(ba, ya)
                    || cameBack(ba, ya) || files.filelogAncestor(ya.path(), ya.node(), ba.node());
        } catch (IOException e) {
            return true;
        }
    }

    /** Whether the copy chain of {@code ya} leads back to {@code ba} (or a descendant of it) at the same path, i.e. a file that returned through another name. */
    private boolean cameBack(Ent ba, Ent ya) throws IOException {
        Ent cur = ya;
        Set<String> seen = new HashSet<>();
        while (seen.add(cur.path() + "\0" + cur.node())) {
            String[] cp = files.introCopy(cur, new BitSet());
            if (cp == null) {
                return false;
            }
            if (cp[0].equals(ba.path()) && (cp[1].equals(ba.node()) || files.filelogAncestor(ba.path(), ba.node(), cp[1]))) {
                return true;
            }
            cur = new Ent(cp[0], cp[1], "");
        }
        return false;
    }

    /**
     * Whether two revisions started from the same copy source path. The source revision is not compared because it may differ
     * between destination and source side; a file newly created by a graft carries the same copy record as the source side's
     * file even when the filelog histories are not connected.
     */
    private boolean sameCopyOrigin(Ent x, Ent y) throws IOException {
        String[] cx = files.introCopy(x, new BitSet());
        if (cx == null) {
            return false;
        }
        String[] cy = files.introCopy(y, new BitSet());
        return cy != null && cx[0].equals(cy[0]);
    }

    private record Triple(@Nullable Ent b, @Nullable Ent a, @Nullable Ent c, @Nullable String copyPath, @Nullable String copyNode,
            boolean forced) {}

    /**
     * Merges against one base and returns the decision for every path that needs one.
     *
     * @param onlyBase whether this is the only base; with several bases some directory-move rules do not apply
     * @param carried receives local files carried along with the other side's directory moves (old path to new path)
     * @param renames receives the rename observations of this base
     * @implNote Phases: (1) trace copies on both sides, (2) apply copy records, directory moves and back renames, which
     *     record special triples, dropped sources and local-state paths, (3) walk the sorted union of base, local, other and
     *     special paths and decide each path. Missing LFS objects are collected instead of stopping at the first one.
     */
    private Map<String, Dec> mergeBase(TreeMap<String, Ent> base, TreeMap<String, Ent> a, TreeMap<String, Ent> c, int baseRev,
            @Nullable Trace trace, boolean onlyBase, Map<String, String> carried, Renames renames) throws IOException {
        Map<String, Triple> special = new HashMap<>();
        Set<String> dropped = new HashSet<>();
        Set<String> oursState = new HashSet<>();
        // paths that stay deleted for this base
        Set<String> unchanged = new HashSet<>();
        Set<String> lostFlags = new HashSet<>();
        if (opt.followCopies && baseRev >= 0) {
            io.github.search5.hg4j.internal.revlog.Revlog cl = files.state().revlog();
            BitSet ba = io.github.search5.hg4j.internal.query.Query.ancestors(cl, baseRev);
            Map<String, String> cpA;
            Map<String, String> cpC;
            Map<String, String> cpADirs;
            if (trace == null) {
                cpA = traceCopies(base, base, a, ba, false, Map.of());
                cpC = traceCopies(base, base, c, ba, false, Map.of());
                cpADirs = cpA;
            } else {
                // graft: on the destination side names of the divergence point are the reference; on the source side new names
                // (absent from the source's parent) are traced back to the divergence point
                cpA = traceCopies(trace.manifest(), trace.manifest(), a, trace.anc(), true, base);
                cpC = traceCopies(base, base, c, trace.anc(), true, a);
                // a move that also exists in the source's history (already done by an earlier source commit) is not counted again as a directory move
                Map<String, String> cpCAll = traceCopies(trace.manifest(), trace.manifest(), c, trace.anc(), true, Map.of());
                cpADirs = new HashMap<>(cpA);
                cpADirs.entrySet().removeIf(en -> en.getValue().equals(cpCAll.get(en.getKey())));
            }
            // sources that local moved away and whose edit on the other side has no destination yet
            Set<String> pending = new HashSet<>();
            // among them, sources where the other side changed only the flag and kept the text
            Set<String> reflagged = new HashSet<>();
            applyCopies(base, a, c, cpA, cpC, true, special, dropped, oursState, pending, reflagged);
            applyCopies(base, c, a, cpC, cpA, false, special, dropped, oursState, pending, reflagged);
            applyDirMoves(base, a, c, cpADirs, true, onlyBase, special, dropped, unchanged, carried, renames);
            applyDirMoves(base, c, a, cpC, false, onlyBase, special, dropped, unchanged, carried, renames);
            applyBackRenames(base, a, c, onlyBase, special, dropped);
            keepUncarried(pending, special, dropped, oursState);
            reflagged.removeIf(source -> !pending.contains(source) || oursState.contains(source) || special.containsKey(source));
            lostFlags.addAll(reflagged);
            noteFollowed(special, a, c, renames);
        }
        // Walk the four sorted path sets in merged order instead of building their union, to avoid extra objects per path in manifests of 100,000+ files.
        Map<String, Dec> out = new HashMap<>();
        for (String p : sortedUnion(base.keySet(), a.keySet(), c.keySet(), new TreeSet<>(special.keySet()))) {
            check();
            if (unchanged.contains(p)) {
                out.put(p, new Dec(Shape.STAYS_DELETED, Res.ABSENT));
                continue;
            }
            Triple t = special.get(p);
            Ent b = t != null ? t.b() : base.get(p);
            Ent ea = t != null ? t.a() : a.get(p);
            Ent ec = t != null ? t.c() : c.get(p);
            if (t == null && oursState.contains(p) && !dropped.contains(p)) {
                Ent o = a.get(p);
                out.put(p, new Dec(Shape.OURS_STANDS, o == null ? Res.ABSENT : Res.entry(o, o.flag())));
                continue;
            }
            if (t == null && dropped.contains(p)) {
                // the edit went to the new name, so the source is gone
                Ent held = ea != null ? ea : ec;
                Shape how = held == null ? Shape.FOLLOWED : b == null ? Shape.FOLLOWED_NEW : !held.same(b) ? Shape.FOLLOWED
                        : ea == null ? Shape.MOVED_AWAY_THEIRS_UNCHANGED : Shape.FOLLOWED_UNCHANGED;
                out.put(p, new Dec(how, Res.ABSENT));
                continue;
            }
            if (t == null && sameEnt(ea, ec)) {
                continue;
            }
            if (lostFlags.contains(p) && b != null && ec != null) {
                // The text is unchanged, so the ordinary decision would be a deletion and the other side's flag change would vanish silently; report it as delete-versus-edit.
                out.put(p, new Dec(Shape.DELETE_AGAINST_EDIT,
                        Res.conflict(Kind.DELETE, Res.entry(ec, ec.flag()), b, null, ec, false, ec.flag())));
                continue;
            }
            Dec d;
            try {
                d = decide(b, ea, ec, p, t == null ? null : t.copyPath(), t == null ? null : t.copyNode());
            } catch (Refused ex) {
                if (ex.kind() != HgErrorKind.LFS_MISSING) {
                    throw ex;
                }
                // do not stop at the first missing object; collect all needed ones
                noteMissing(ex, b, ea, ec);
                d = new Dec(Shape.CONTENTS_MERGED, Res.ABSENT);
            }
            out.put(p, d);
        }
        return out;
    }

    /** Iterates the union of four sorted sets in sorted order, emitting each path once, without building the union. */
    private static Iterable<String> sortedUnion(Set<String> s0, Set<String> s1, Set<String> s2, Set<String> s3) {
        List<Set<String>> sorted = List.of(s0, s1, s2, s3);
        return () -> new java.util.Iterator<>() {
            private final List<java.util.Iterator<String>> its = sorted.stream().map(Set::iterator).toList();
            private final @Nullable String[] heads = advanceAll();

            private @Nullable String[] advanceAll() {
                @Nullable String[] h = new String[its.size()];
                for (int i = 0; i < h.length; i++) {
                    h[i] = its.get(i).hasNext() ? its.get(i).next() : null;
                }
                return h;
            }

            @Override
            public boolean hasNext() {
                for (String h : heads) {
                    if (h != null) {
                        return true;
                    }
                }
                return false;
            }

            @Override
            public String next() {
                String min = null;
                for (String h : heads) {
                    if (h != null && (min == null || h.compareTo(min) < 0)) {
                        min = h;
                    }
                }
                if (min == null) {
                    throw new java.util.NoSuchElementException();
                }
                for (int i = 0; i < heads.length; i++) {
                    if (heads[i] != null && heads[i].equals(min)) {
                        heads[i] = its.get(i).hasNext() ? its.get(i).next() : null;
                    }
                }
                return min;
            }
        };
    }

    private static boolean sameEnt(@Nullable Ent x, @Nullable Ent y) {
        return x == null ? y == null : x.same(y);
    }

    private static Ent orient(boolean xIsOurs, boolean wantOurs, Ent x, Ent y) {
        return xIsOurs == wantOurs ? x : y;
    }

    /**
     * When the other side's edit of a moved-away source is carried by no new name (neither by rename following nor by a
     * directory move), the source is not left "absent" but sent to the ordinary delete-versus-edit decision.
     *
     * @apiNote Mercurial discards the edit without a conflict in this case; this library reports a conflict.
     */
    private static void keepUncarried(Set<String> pending, Map<String, Triple> special, Set<String> dropped, Set<String> oursState) {
        if (pending.isEmpty()) {
            return;
        }
        Set<String> carriedSources = new HashSet<>();
        for (Triple t : special.values()) {
            if (t.copyPath() != null) {
                carriedSources.add(t.copyPath());
            }
        }
        for (String source : pending) {
            if (carriedSources.contains(source)) {
                oursState.add(source);
            } else {
                dropped.remove(source);
                oursState.remove(source);
            }
        }
    }

    /**
     * Matches the copy records of side X (new name {@code b} from source {@code a}) with the other side Y.
     *
     * <p>Records warnings for sources deleted on one side and renamed or copied on the other, marks sources as dropped when
     * their edit moves to the new name, and registers a special base/ours/theirs triple for the new name.
     *
     * @implNote The base of the triple depends on how Y treats the same source: both moved or both copied uses the source
     *     as base, one moved and one copied uses an empty base, and a source that Y copied elsewhere with only a flag
     *     change does not tie the new name to the source (the two new texts merge without a base).
     */
    private void applyCopies(Map<String, Ent> base, Map<String, Ent> x, Map<String, Ent> y, Map<String, String> cpX,
            Map<String, String> cpY, boolean xIsOurs, Map<String, Triple> special, Set<String> dropped, Set<String> oursState,
            Set<String> pending, Set<String> reflagged) throws IOException {
        Set<String> ySources = new HashSet<>(cpY.values());
        for (Map.Entry<String, String> e : cpX.entrySet()) {
            String b = e.getKey();
            String a = e.getValue();
            Ent bEnt = base.get(a);
            if (!x.containsKey(a) && !y.containsKey(a)) {
                String other = null;
                for (Map.Entry<String, String> oe : cpY.entrySet()) {
                    if (oe.getValue().equals(a)) {
                        other = oe.getKey();
                    }
                }
                if (other != null && !other.equals(b)) {
                    warnings.add(new MergeModel.Warning(a, MergeModel.WarningKind.RENAMED_DIFFERENTLY));
                } else if (other == null) {
                    warnings.add(new MergeModel.Warning(a, MergeModel.WarningKind.DELETE_VS_RENAME));
                }
            }
            Ent xb = x.get(b);
            Ent yb = y.get(b);
            Ent ya = y.get(a);
            boolean counted = ya != null && !ya.same(bEnt) && descends(bEnt, ya);
            boolean yNew = ya != null && !ya.same(bEnt) && !counted;
            if (!x.containsKey(a) && !ySources.contains(a) && !yNew) {
                dropped.add(a);
            }
            if (yb == null) {
                // If the other side also moved or copied the same source to another name (the source name forks), the source's edit is not
                // passed on to the new name. Following a whole-directory move is decided separately by applyDirMoves.
                boolean forked = false;
                for (Map.Entry<String, String> oe : cpY.entrySet()) {
                    forked |= oe.getValue().equals(a) && !oe.getKey().equals(b);
                }
                if (counted && !forked) {
                    Ent ours = orient(xIsOurs, true, xb, ya);
                    Ent theirs = orient(xIsOurs, false, xb, ya);
                    special.put(b, new Triple(bEnt, ours, theirs, a, ya.node(), true));
                }
                continue;
            }
            if (base.containsKey(b) && !counted) {
                // graft: a name already in the base (the source's parent) that the other side did not edit is an ordinary three-way merge of the same name
                continue;
            }
            dropped.remove(a);
            String yRec = cpY.get(b);
            // If Y's b is also a copy of the same source a and Y still has a, this is not a rename that is followed: a stays as a
            // delete-versus-edit conflict (observed Mercurial: one side moves a to b, the other copies a to b and edits a).
            boolean yCopiedSame = yRec != null && yRec.equals(a) && ya != null;
            if (xIsOurs && !x.containsKey(a) && ya != null && bEnt != null && !ya.flag().equals(bEnt.flag()) && sameText(bEnt, ya)) {
                pending.add(a);
                reflagged.add(a);
            }
            if (!x.containsKey(a) && ya != null && !ya.same(bEnt) && !yCopiedSame) {
                // If the source text is unchanged nothing is lost; if it changed, it must not be dropped or kept silently.
                boolean textKept = bEnt == null || sameText(bEnt, ya);
                if (reflagged.contains(a)) {
                    // already handled above as a flag change
                } else if (textKept || (xIsOurs ? counted && sameText(yb, ya) : counted)) {
                    oursState.add(a);
                } else if (xIsOurs && counted) {
                    pending.add(a);
                }
                // otherwise (the other side recreated a as an unrelated new file) it becomes an ordinary delete-versus-edit
            }
            Ent baseFor;
            if (yRec != null && yRec.equals(a)) {
                // both moved or both copied from the same source: the source is the base; one moved and one copied: empty base
                baseFor = x.containsKey(a) == y.containsKey(a) ? bEnt : null;
            } else {
                boolean yCounted = yRec != null && x.get(yRec) != null && !x.get(yRec).same(base.get(yRec));
                // The other side also copied the source elsewhere (the name forks) and changed only the flag on the source (file revision
                // as in the base): the new name is not tied to the source, and the two new texts merge without a base.
                boolean edited = counted && (bEnt == null || !ya.node().equals(bEnt.node())
                        || cpY.entrySet().stream().noneMatch(oe -> oe.getValue().equals(a) && !oe.getKey().equals(b)));
                if (edited && yCounted) {
                    baseFor = xIsOurs ? bEnt : base.get(yRec);
                } else if (edited) {
                    baseFor = bEnt;
                } else if (yCounted) {
                    baseFor = base.get(yRec);
                } else {
                    baseFor = null;
                }
            }
            if (!special.containsKey(b)) {
                special.put(b, new Triple(baseFor, orient(xIsOurs, true, xb, yb), orient(xIsOurs, false, xb, yb), null, null, true));
            }
        }
    }

    /**
     * Handles a rename that happened after the base: when the history of a name {@code p} in the base came from an old name
     * {@code s} that local still has, local has no {@code p}, and the other side edited {@code p}, the edit is merged into
     * local's old name (no new name appears).
     */
    private void applyBackRenames(Map<String, Ent> base, Map<String, Ent> a, Map<String, Ent> c, boolean onlyBase,
            Map<String, Triple> special, Set<String> dropped) throws IOException {
        for (Map.Entry<String, Ent> e : c.entrySet()) {
            String p = e.getKey();
            Ent bp = base.get(p);
            if (bp == null || a.containsKey(p) || bp.same(e.getValue()) || special.containsKey(p)) {
                continue;
            }
            String[] cp = files.introCopy(bp, new BitSet());
            if (cp == null) {
                continue;
            }
            String s = cp[0];
            if (!a.containsKey(s) || base.containsKey(s) || c.containsKey(s) || special.containsKey(s)) {
                // If local also moved the same old name s to another name (a name t not in the base whose copy record comes from s),
                // merge into that name. Not done with several bases: it is another base's name and stays delete-versus-edit.
                s = onlyBase ? sameOriginName(base, a, c, special, s) : null;
                if (s == null) {
                    continue;
                }
            }
            special.put(s, new Triple(bp, a.get(s), e.getValue(), null, null, true));
            dropped.add(p);
        }
    }

    /**
     * Extension of {@link #applyBackRenames}: when the history of a name in the base came from an old name {@code origin}
     * that local no longer has, but another new name of local (in neither base nor other side) was copied from the same
     * {@code origin}, returns that name (the first in path order), otherwise {@code null}.
     */
    private @Nullable String sameOriginName(Map<String, Ent> base, Map<String, Ent> a, Map<String, Ent> c, Map<String, Triple> special,
            String origin) throws IOException {
        if (a.containsKey(origin)) {
            return null;
        }
        for (Map.Entry<String, Ent> e : a.entrySet()) {
            String t = e.getKey();
            if (base.containsKey(t) || c.containsKey(t) || special.containsKey(t)) {
                continue;
            }
            String[] cp = files.introCopy(e.getValue(), new BitSet());
            if (cp != null && cp[0].equals(origin)) {
                return t;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ directory renames

    /**
     * Follows whole-directory renames: when the moving side X moved an original directory {@code d} entirely to a new
     * directory {@code e}, files that the other side Y has under {@code d/} are carried to {@code e/}.
     *
     * @implNote A file Y added under the old directory goes to the same place under the new directory with an empty base.
     *     When X is the local side, a file at the same place in the new directory receives Y's edit of the old file, unless
     *     Y has a different file there (then the two new files are merged and the old path's edit is reported as an ordinary
     *     delete-versus-edit). With several bases the edit is not passed on: if Y's text is unchanged against this base the
     *     old path stays deleted, otherwise it is a delete-versus-edit conflict.
     */
    private void applyDirMoves(Map<String, Ent> base, Map<String, Ent> x, Map<String, Ent> y, Map<String, String> cpX, boolean xIsOurs,
            boolean onlyBase, Map<String, Triple> special, Set<String> dropped, Set<String> unchanged, Map<String, String> carried,
            Renames renames) throws IOException {
        Map<String, String> newFolders = movedFolders(x, cpX);
        if (newFolders.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Ent> theirFile : y.entrySet()) {
            check();
            String oldPath = theirFile.getKey();
            String origin = innermostFolder(oldPath, newFolders.keySet());
            if (origin == null) {
                continue;
            }
            String newPath = movedPath(oldPath, origin, newFolders.get(origin));
            Ent inBase = base.get(oldPath);
            Ent atNewPath = x.get(newPath);
            Triple plan;
            if (inBase == null) {
                // a file the other side added to the original directory goes to the same place in the new directory with an empty base
                plan = new Triple(null, orient(xIsOurs, true, atNewPath, theirFile.getValue()),
                        orient(xIsOurs, false, atNewPath, theirFile.getValue()), oldPath, theirFile.getValue().node(), true);
            } else if (xIsOurs && !inBase.same(theirFile.getValue()) && atNewPath != null && !base.containsKey(newPath)
                    && !followsFrom(special.get(newPath), oldPath)) {
                // If local moved the directory, the file at the same place in the new directory receives the other side's edit of the
                // old file (the old file was deleted without a copy record, or the other side copied it elsewhere so rename following is blocked).
                Ent there = y.get(newPath);
                if (there != null && !there.same(atNewPath)) {
                    // the two new files differ: their merge remains and the old path's edit is seen as an ordinary delete-versus-edit
                    continue;
                }
                if (there == null && !onlyBase) {
                    // with several bases the edit is not passed on: unchanged text stays deleted, new text is a delete-versus-edit conflict
                    if (sameText(inBase, theirFile.getValue())) {
                        unchanged.add(oldPath);
                    }
                    continue;
                }
                plan = new Triple(inBase, atNewPath, theirFile.getValue(), oldPath, theirFile.getValue().node(), true);
                if (there != null) {
                    special.put(newPath, plan);
                    dropped.add(oldPath);
                    continue;
                }
            } else {
                continue;
            }
            if (inBase == null && atNewPath == null) {
                // a file moved in from outside the directory that is receiving its source's edit: that merge follows to the new directory
                Triple paired = special.get(oldPath);
                if (paired != null && paired.copyPath() != null) {
                    special.remove(oldPath);
                    plan = paired;
                }
            }
            if (special.putIfAbsent(newPath, plan) == null) {
                dropped.add(oldPath);
                if (inBase == null) {
                    renames.moved.add((xIsOurs ? "c" : "a") + oldPath);
                    if (!xIsOurs) {
                        carried.put(oldPath, newPath);
                    }
                }
            }
        }
    }

    /** Records renames where the other side's edited source is merged into a new-name file that only one side has. */
    private void noteFollowed(Map<String, Triple> special, Map<String, Ent> a, Map<String, Ent> c, Renames renames) throws IOException {
        for (Map.Entry<String, Triple> e : special.entrySet()) {
            Triple t = e.getValue();
            String source = t.copyPath();
            Ent base = t.b();
            if (source == null || base == null || t.a() == null || t.c() == null) {
                continue;
            }
            String path = e.getKey();
            boolean oursNamed = path.equals(t.a().path()) && !c.containsKey(path) && source.equals(t.c().path());
            boolean theirsNamed = path.equals(t.c().path()) && !a.containsKey(path) && source.equals(t.a().path());
            if (oursNamed && !sameText(base, t.c())) {
                renames.followed.put("a" + path, new Followed(source, base, null, t.c()));
            } else if (theirsNamed && !sameText(base, t.a())) {
                renames.followed.put("c" + path, new Followed(source, base, t.a(), null));
            }
        }
    }

    /** Whether rename following already put the edit of {@code oldPath} into this merge; then the directory-move edit passing does not apply. */
    private static boolean followsFrom(@Nullable Triple planned, String oldPath) {
        return planned != null && oldPath.equals(planned.copyPath());
    }

    /** Marker for a directory whose moved files went to more than one destination (a folder name never contains NUL). */
    private static final String SPLIT = "\0";

    /**
     * Returns the original directories that X moved as a whole and their new directories (original to new; the repository
     * root is the empty string).
     *
     * <p>A pair is derived only from the directory directly above a moved file: X has no file left under the original
     * directory (the repository root is never a candidate) and every file moved from directly under it went to the same
     * directory. Moves that also rename the file count.
     */
    private Map<String, String> movedFolders(Map<String, Ent> x, Map<String, String> cpX) {
        Set<String> occupied = foldersWithFiles(x);
        Map<String, String> targets = new HashMap<>();
        for (Map.Entry<String, String> move : cpX.entrySet()) {
            String movedTo = move.getKey();
            String movedFrom = move.getValue();
            String folder = parent(movedFrom);
            if (folder.isEmpty() || x.containsKey(movedFrom) || occupied.contains(folder)) {
                continue;
            }
            targets.merge(folder, parent(movedTo), (first, next) -> first.equals(next) ? first : SPLIT);
        }
        targets.values().removeIf(SPLIT::equals);
        return targets;
    }

    /** Returns every directory (including parent directories) that contains at least one file. */
    private static Set<String> foldersWithFiles(Map<String, Ent> tree) {
        Set<String> out = new HashSet<>();
        for (String path : tree.keySet()) {
            for (String folder = parent(path); !folder.isEmpty() && out.add(folder); folder = parent(folder)) {
                // an already counted directory means its parents were counted too
            }
        }
        return out;
    }

    /** Returns the innermost directory containing {@code path} that is in {@code folders}, or {@code null}. */
    private static @Nullable String innermostFolder(String path, Set<String> folders) {
        for (String folder = parent(path); !folder.isEmpty(); folder = parent(folder)) {
            if (folders.contains(folder)) {
                return folder;
            }
        }
        return null;
    }

    /** Returns the path that {@code oldPath} under the original directory has under the new directory. When the new directory is the root a leading {@code /} remains, which later becomes a path conflict. */
    private static String movedPath(String oldPath, String originFolder, String newFolder) {
        return newFolder + oldPath.substring(originFolder.length());
    }

    // ------------------------------------------------------------------ per-file decisions

    private static String f8(String b, String a, String c) {
        return a.equals(b) ? c : a;
    }

    /** Slightly above the header length that {@code Files.copy} reads (a longer header is not treated as a header). */
    private static final long HEADER_SLACK = (1 << 16) + 8;

    private void tooLarge(@Nullable Ent... es) throws IOException {
        for (Ent e : es) {
            if (e == null) {
                continue;
            }
            long raw = files.size(e);
            // The recorded size includes the copy-metadata header, so when the limit is exceeded only by up to the header length the
            // content length without the header decides: content of exactly the limit is within the guaranteed size.
            if (raw > opt.mergeFileMaxBytes && (raw - opt.mergeFileMaxBytes > HEADER_SLACK || files.contentSize(e) > opt.mergeFileMaxBytes)) {
                throw new Refused(HgErrorKind.TOO_LARGE, "a file text is larger than the merge file limit (" + opt.mergeFileMaxBytes + " bytes)");
            }
        }
    }

    /**
     * Whether two texts are equal: the same file revision or the same LFS object is equal without reading, different content
     * lengths are different without reading, equal lengths above the limit are refused as {@code TOO_LARGE}, otherwise the
     * contents are compared.
     */
    private boolean sameText(Ent x, Ent y) throws IOException {
        if (x.node().equals(y.node()) || files.sameLfsObject(x, y)) {
            return true;
        }
        if (files.contentSize(x) != files.contentSize(y)) {
            return false;
        }
        tooLarge(x);
        return files.sameContent(x, y);
    }

    /** Checks the line counts of the texts going into a line merge before they are loaded on the heap (large ones are streamed); exactly the limit is allowed. */
    private void tooManyLines(@Nullable Ent... es) throws IOException {
        for (Ent e : es) {
            if (e != null && files.lineCount(e) > opt.mergeFileMaxLines) {
                throw new Refused(HgErrorKind.TOO_LARGE, "a file text has more lines than the merge file line limit (" + opt.mergeFileMaxLines + " lines)");
            }
        }
    }

    private Res fixPath(Res r, String path, @Nullable Ent a, @Nullable Ent c) {
        if (r.type == Res.Type.ENTRY && r.entry != null && !r.entry.path().equals(path)) {
            boolean fromOurs = a != null && r.entry.same(a);
            return Res.newRev(Content.TAKE, null, fromOurs ? r.entry : null, fromOurs ? null : r.entry, r.flag, r.entry.path(), r.entry.node());
        }
        return r;
    }

    /**
     * Shape of a file present on both sides: "adopt theirs" when only the other side's file revision changed and local's
     * revision equals the base (not when local changed the flag and a symlink is involved), otherwise "merge contents".
     * "Ours stands" (the other side equals the base as an entry) is decided earlier.
     */
    private static Shape shapeOfBoth(@Nullable Ent b, Ent a, Ent c) {
        boolean take = b != null && a.node().equals(b.node()) && !c.node().equals(b.node())
                && (a.flag().equals(b.flag()) || !(a.symlink() || b.symlink() || c.symlink()));
        return take ? Shape.ADOPT_THEIRS : Shape.CONTENTS_MERGED;
    }

    /** Decides one path from its base, local and other entries; the result path is normalized by {@code fixPath}. */
    Dec decide(@Nullable Ent b, @Nullable Ent a, @Nullable Ent c, String path, @Nullable String cpPath, @Nullable String cpNode)
            throws IOException {
        Dec d = decide0(b, a, c, path, cpPath, cpNode);
        return new Dec(d.shape(), fixPath(d.res(), path, a, c));
    }

    /**
     * Core per-file decision.
     *
     * @implNote Order: both absent, equal entries, local deleted and other unchanged in revision (stays deleted), other equals
     *     base (ours stands), local equals base (take other), delete versus edit, same revision with a different flag only
     *     (no merge), symlinks (equal text is a new revision, otherwise conflict), largefile standins that differ (conflict),
     *     equal text, then size limits, NUL bytes (binary conflict), line limits, and finally the line merge that is run
     *     only in counting mode to detect a conflict. {@code .hgsigs} is merged as a union when enabled.
     */
    private Dec decide0(@Nullable Ent b, @Nullable Ent a, @Nullable Ent c, String path, @Nullable String cpPath, @Nullable String cpNode)
            throws IOException {
        if (a == null && c == null) {
            return new Dec(Shape.SAME, Res.ABSENT);
        }
        boolean follow = cpPath != null && a != null && c != null;
        if (a != null && a.same(c)) {
            return new Dec(Shape.SAME, Res.entry(a, a.flag()));
        }
        if (!follow && a == null && b != null && c != null && c.node().equals(b.node())) {
            // local deleted and the other side kept the file revision (possibly changing only the flag): stays deleted
            return new Dec(Shape.STAYS_DELETED, Res.ABSENT);
        }
        if (!follow && sameEnt(c, b)) {
            return a == null ? new Dec(Shape.STAYS_DELETED, Res.ABSENT) : new Dec(Shape.OURS_STANDS, Res.entry(a, a.flag()));
        }
        if (!follow && sameEnt(a, b)) {
            return c == null ? new Dec(Shape.FILE_REMOVED, Res.ABSENT) : new Dec(a == null ? Shape.ADOPT_THEIRS : shapeOfBoth(b, a, c), Res.entry(c, c.flag()));
        }
        if (b != null && (a == null || c == null)) {
            // decided by text, whether or not a symlink is involved
            Ent p = a != null ? a : c;
            if (sameText(b, p)) {
                return new Dec(Shape.FILE_REMOVED, Res.ABSENT);
            }
            String flag = a == null ? c.flag() : a.symlink() || !a.flag().equals(b.flag()) ? a.flag() : "";
            return new Dec(Shape.DELETE_AGAINST_EDIT, Res.conflict(Kind.DELETE, Res.entry(p, flag), b, a, c, false, flag));
        }
        // both sides have the file
        boolean sym = a.symlink() || c.symlink();
        if (!follow && b != null && !sym && (a.node().equals(b.node()) || c.node().equals(b.node()))) {
            // only one side changed the file revision; flags combine
            String flag = f8(b.flag(), a.flag(), c.flag());
            Res r = Res.entry(a.node().equals(b.node()) ? c : a, flag);
            return new Dec(shapeOfBoth(b, a, c), r);
        }
        if (sym) {
            // equal text keeps local's text and flag; different text is a symlink conflict
            Shape shape = follow ? Shape.CONTENTS_MERGED : shapeOfBoth(b, a, c);
            if (a.node().equals(c.node()) && !follow) {
                return new Dec(shape, Res.entry(a, a.flag()));
            }
            if (sameText(a, c)) {
                return new Dec(shape, Res.newRev(Content.SAME, b, a, c, a.flag(), cpPath, cpNode));
            }
            return new Dec(shape, Res.conflict(Kind.SYMLINK, Res.entry(a, a.flag()), b, a, c, false, a.flag()));
        }
        String flag = b != null ? f8(b.flag(), a.flag(), c.flag()) : a.flag();
        if (path.startsWith(LARGE_PREFIX) && !sameText(a, c)) {
            // both sides changed the same largefile differently, or added the same path with different content
            return new Dec(Shape.CONTENTS_MERGED, Res.conflict(Kind.LARGE, Res.entry(a, a.flag()), b, a, c, false, a.flag()));
        }
        if (b == null && !a.flag().equals(c.flag())) {
            warnings.add(new MergeModel.Warning(path, MergeModel.WarningKind.EXECUTABLE_BIT_DIFFERS));
        }
        if (a.node().equals(c.node()) && !follow) {
            // same file revision with a different flag only: decide the flag without a new revision
            return new Dec(Shape.CONTENTS_MERGED, Res.entry(a, flag));
        }
        // equal content and NUL detection of large files are judged by streaming, without loading the content on the heap
        if (sameText(a, c)) {
            return new Dec(Shape.CONTENTS_MERGED, Res.newRev(Content.SAME, b, a, c, flag, cpPath, cpNode));
        }
        tooLarge(b, a, c);
        if (files.hasNul(a) || files.hasNul(c) || b != null && files.hasNul(b)) {
            return new Dec(Shape.CONTENTS_MERGED, Res.conflict(Kind.BINARY, Res.entry(a, flag), b, a, c, false, flag));
        }
        tooManyLines(b, a, c);
        byte[] ca = files.read(a);
        byte[] cc = files.read(c);
        byte[] cb = b == null ? new byte[0] : files.read(b);
        boolean union = opt.unionHgsigs && path.equals(".hgsigs");
        if (LineMerge.conflicts(cb, ca, cc, opt.labelOurs, opt.labelTheirs, union, opt.cancelled)) {
            return new Dec(Shape.CONTENTS_MERGED, Res.conflict(Kind.CONTENT, null, b, a, c, true, flag));
        }
        return new Dec(Shape.CONTENTS_MERGED, Res.newRev(Content.LINES, b, a, c, flag, cpPath, cpNode));
    }

    /**
     * Whether the content of a non-conflict result equals local's entry, so the path need not be listed as a change.
     *
     * @param ours local entry
     * @param r result of the path
     * @return {@code true} when the content is equal; {@code false} when it differs or cannot be known (missing LFS object,
     *     censored revision, text above the limit), so the path stays in the list and the problem is reported where the
     *     content is handed out
     * @throws IOException on read failure
     * @throws Refused for errors other than {@code LFS_MISSING}
     */
    public boolean sameContentAsOurs(Ent ours, Res r) throws IOException {
        Ent source = r.type == Res.Type.ENTRY ? r.entry : r.content == Content.TAKE ? r.ours != null ? r.ours : r.theirs
                : r.content == Content.SAME ? r.ours : null;
        try {
            if (source == null) {
                return files.sameContent(ours, content(r, ours.path()));
            }
            if (source.path().equals(ours.path()) && source.node().equals(ours.node()) || files.sameLfsObject(ours, source)) {
                return true;
            }
            long size = files.contentSize(ours);
            return size == files.contentSize(source) && size <= opt.mergeFileMaxBytes && files.sameContent(ours, source);
        } catch (Refused e) {
            if (e.kind() != HgErrorKind.LFS_MISSING) {
                throw e;
            }
            return false;
        } catch (io.github.search5.hg4j.internal.error.RepoFormatException e) {
            if (e.kind() != HgErrorKind.CENSORED) {
                throw e;
            }
            return false;
        }
    }

    // ------------------------------------------------------------------ content

    /**
     * Returns the existing file revision whose content equals the result byte for byte, or {@code null} when the content is
     * newly produced (for example by a line merge). Lets a large new revision be streamed from that revision instead of
     * being held on the heap.
     */
    @Nullable Ent verbatim(Res r) {
        switch (r.type) {
            case ENTRY:
                return r.entry;
            case NEWREV:
                if (r.content == Content.TAKE) {
                    return r.ours != null ? r.ours : r.theirs;
                }
                return r.content == Content.SAME ? r.ours : null;
            default:
                return null;
        }
    }

    /**
     * Builds the content of a result file: for a content conflict the text with conflict markers, for another conflict the
     * content of the entry that stays, for an absent result an empty array.
     *
     * @param r result of the path
     * @param path path of the file, used to detect {@code .hgsigs}
     * @return the content
     * @throws IOException on read failure
     * @throws Refused for size limits, cancellation or missing LFS objects
     */
    public byte[] content(Res r, String path) throws IOException {
        switch (r.type) {
            case ENTRY:
                return files.read(r.entry);
            case NEWREV:
                if (r.content == Content.TAKE) {
                    return files.read(r.ours != null ? r.ours : r.theirs);
                }
                if (r.content == Content.SAME) {
                    return files.read(r.ours);
                }
                return lines(r, path).text();
            case CONFLICT:
                if (r.kind == Kind.CONTENT) {
                    return lines(r, path).text();
                }
                return r.kept == null ? new byte[0] : content(r.kept, path);
            default:
                return new byte[0];
        }
    }

    private LineMerge.Result lines(Res r, String path) throws IOException {
        byte[] cb = r.base == null ? new byte[0] : files.read(r.base);
        boolean union = opt.unionHgsigs && path.equals(".hgsigs");
        return LineMerge.merge(cb, files.read(r.ours), files.read(r.theirs), opt.labelOurs, opt.labelTheirs, union, opt.cancelled);
    }

    // ------------------------------------------------------------------ file/directory collisions and invalid paths

    /**
     * Turns results that would put a file where a directory is needed, a largefile and its standin together, or an invalid
     * path into {@code PATH} or {@code LARGE} conflicts.
     */
    private void collisions(Plan plan, TreeMap<String, Ent> a, TreeMap<String, Ent> c) {
        Set<String> present = new HashSet<>();
        for (String p : a.keySet()) {
            Res r = plan.changes.get(p);
            if (r == null || r.present()) {
                present.add(p);
            }
        }
        for (Map.Entry<String, Res> e : plan.changes.entrySet()) {
            if (e.getValue().present()) {
                present.add(e.getKey());
            }
        }
        for (Map.Entry<String, Res> e : plan.changes.entrySet()) {
            if (!e.getValue().present()) {
                present.remove(e.getKey());
            }
        }
        Set<String> bad = new TreeSet<>();
        Set<String> large = new TreeSet<>();
        for (String p : present) {
            if (p.startsWith(LARGE_PREFIX) && present.contains(p.substring(LARGE_PREFIX.length()))) {
                large.add(p.substring(LARGE_PREFIX.length()));
            }
        }
        for (String p : large) {
            Res cur = plan.changes.get(p);
            Ent ours = a.get(p);
            plan.changes.put(p, Res.conflict(Kind.LARGE, cur != null && cur.type == Res.Type.CONFLICT ? cur.kept : cur, null, ours, null, false,
                    ours == null ? "" : ours.flag()));
        }
        for (String p : present) {
            for (int i = p.indexOf('/'); i >= 0; i = p.indexOf('/', i + 1)) {
                String pre = p.substring(0, i);
                if (present.contains(pre)) {
                    bad.add(pre);
                }
            }
            if (!a.containsKey(p) && !c.containsKey(p) && !RepoPathRules.isValidPath(Files.bytes(p))) {
                bad.add(p);
            }
        }
        for (String p : bad) {
            Ent ours = a.get(p);
            plan.changes.put(p, Res.conflict(Kind.PATH, null, null, ours, null, false, ours == null ? "" : ours.flag()));
        }
    }
}
