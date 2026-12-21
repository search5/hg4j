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
package io.github.search5.hg4j.internal.exchange.apply;

import io.github.search5.hg4j.internal.write.BookmarkWriter;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.hooks.HookContext;
import io.github.search5.hg4j.hooks.HookPoint;
import io.github.search5.hg4j.hooks.PushkeyContext;
import io.github.search5.hg4j.internal.changelog.Changelog;
import io.github.search5.hg4j.internal.common.TextDecoding;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.exchange.PartParam;
import io.github.search5.hg4j.internal.exchange.PartPayloads;
import io.github.search5.hg4j.internal.format.ChangesetData;
import io.github.search5.hg4j.internal.hooks.HookResult;
import io.github.search5.hg4j.internal.query.Bookmarks;
import io.github.search5.hg4j.internal.txn.TxnException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Per-part handling of push reception. When {@code job.push} is set, {@link ChangeApplier} offers each part to this class
 * first. All handling happens inside the applier's single transaction, in the order the parts arrived.
 *
 * @implNote State seen by checks is the stored state overlaid with this request's own changes (phase moves, bookmark
 *     changes), so a later part sees what an earlier part did. Secret changesets are invisible ("not present") unless the
 *     request proved their content by sending them, and hidden changesets are present but not "served"; error texts for both
 *     are the same as for an unknown node so that a push cannot probe them. {@code check:*} failures raise a push-raced
 *     rejection; unknown phases and revisions raise {@code FAIL} (Mercurial exits abnormally there). Pre-push-key hooks run
 *     before the transaction is closed, post hooks after it; on an aborted request only shell post hooks run.
 *
 * @implNote Memory: all per-request state is proportional to the number of new revisions (branch name and closing flag per new
 *     revision, bit sets over revision numbers) or to the number of parts; the phase array is cached and recomputed only when
 *     {@link #invalidatePhases} was called or the revision count changed. Not thread safe; it is used by the applying thread only.
 *     Parts are processed strictly in arrival order, and every state change (bookmark, phase) is only recorded here and written by
 *     {@link ChangeApplier} inside the same transaction, so a rejection at any point leaves the repository unchanged.
 */
final class PushLogic {
    private static final HexFormat HEX = HexFormat.of();
    private static final String RACED = "remote repository changed while pushing - please try again";

    private final ChangeApplier a;
    private final PushJob pj;
    private final ApplyJob job;

    /** Revisions contained in this request's changegroups (including ones that already existed). */
    final BitSet contained = new BitSet();
    /** Secret changesets whose content was proven by being sent in this request. */
    final BitSet proven = new BitSet();
    /** Branch name of new revisions, indexed by revision number minus the old count (the closing flag is in {@code closedNew}). */
    private final List<String> newBranch = new ArrayList<>();
    private final BitSet closedNew = new BitSet();
    /** Branch and topic bytes of new revisions (same indexing as {@code newBranch}). */
    private final List<byte[][]> newBranchTopic = new ArrayList<>();

    private final List<int[]> phaseHeadPhase = new ArrayList<>();
    private final List<byte[]> phaseHeadNode = new ArrayList<>();
    private final List<int[]> pushkeyPhase = new ArrayList<>();
    private final List<byte[]> pushkeyPhaseNode = new ArrayList<>();

    /** A bookmark change decided by a part (order kept; a null node means delete). */
    record BookmarkOp(String name, byte @Nullable [] node) {}

    final List<BookmarkOp> bookmarkOps = new ArrayList<>();
    /** Deletions of names that cannot be decoded: they touch no stored name, but as in Mercurial the close hooks and the file rewrite still happen. */
    final List<String> noopDeletes = new ArrayList<>();
    private final Map<String, byte[]> markOverlay = new LinkedHashMap<>();
    private final java.util.Set<String> deleted = new java.util.HashSet<>();
    private @Nullable List<Bookmarks.Entry> indexedFrom;
    private Map<String, byte[]> storedMarkIndex = Map.of();
    /** Bookmark targets that must exist in the repository when the request ends. */
    private final List<byte[]> pendingTargets = new ArrayList<>();
    /** Raw bytes of the first bookmarks-part entry that tried to set a non-UTF-8 name; the request aborts at its end. */
    private byte @Nullable [] undecodableName;
    private java.nio.charset.@Nullable Charset fallback;

    // changegroup counters
    int changesets;
    int fileChanges;
    int fileGroups;
    int headsAtStart = -1;
    int headsAtEnd = -1;
    private int partBefore;

    private byte @Nullable [] phaseCache;
    private int phaseVersion;
    private int cacheVersion = -1;

    PushLogic(ChangeApplier a, PushJob pj, ApplyJob job) {
        this.a = a;
        this.pj = pj;
        this.job = job;
        this.checks = new ReceivedChecks(a, job);
    }

    private int oldCount() {
        return a.ctx.dag.oldCount();
    }

    /** Drops the cached phase array so that the next read recomputes it. */
    void invalidatePhases() {
        phaseVersion++;
    }

    // ------------------------------------------------------------------ parts

    /**
     * Handles one request part.
     *
     * <p>A {@code pushvars} part is honoured only when the server enables it, and otherwise dropped silently. {@code output} text is
     * returned line by line with the prefix {@code remote: }; an empty line counts as a line and only the empty piece after the
     * final line end is dropped (matches Mercurial 7.2). {@code stream2}, {@code stream3-exp} and {@code remote-changegroup}
     * are refused with {@code ABORT}; a {@code reply:*} part is a protocol failure.
     *
     * @return false when the part is left to the applier (a changegroup or an unknown part), true when it was handled here
     * @throws PushRejection for stream, remote-changegroup and reply parts, and for part-specific failures
     */
    boolean handlePart(Part p) throws IOException {
        switch (p.kind()) {
            case "replycaps" -> {
                pj.sawReplycaps = true;
                String text = new String(p.payloadBytes(), StandardCharsets.ISO_8859_1);
                List<String> errs = io.github.search5.hg4j.internal.exchange.Bundle2Caps.decode(text).get("error");
                if (errs != null) {
                    pj.peerErrorKinds.addAll(errs);
                }
            }
            case "pushvars" -> {
                if (pj.pushvarsServer) { // otherwise the part is dropped silently
                    Map<String, String> vars = pushvarEnv(p);
                    a.pushvarEnv.putAll(vars);
                    if (a.th != null) {
                        vars.forEach(a.th::putCommon);
                    }
                }
            }
            case "check:heads" -> checkHeads(p, false);
            case "check:updated-heads" -> checkHeads(p, true);
            case "check:bookmarks" -> checkBookmarks(p);
            case "check:phases" -> checkPhases(p);
            case "changegroup" -> {
                return false; // the applier handles it (it calls the before and after bookkeeping)
            }
            case "phase-heads" -> phaseHeads(p);
            case "bookmarks" -> bookmarksPart(p);
            case "pushkey" -> pushkeyPart(p);
            case "output" -> {
                String text = new String(p.payloadBytes(), StandardCharsets.UTF_8);
                StringBuilder sb = new StringBuilder();
                // an empty line is a line too (Mercurial 7.2); only the empty piece after the final line end is dropped
                String[] lines = text.split("\r\n|\r|\n", -1);
                int count = lines[lines.length - 1].isEmpty() ? lines.length - 1 : lines.length;
                for (int i = 0; i < count; i++) {
                    sb.append("remote: ").append(lines[i]).append('\n');
                }
                pj.out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            }
            case "stream2", "stream3-exp" -> throw new PushRejection(PushRejection.Type.ABORT, "stream parts are not accepted in a push");
            case "remote-changegroup" ->
                throw new PushRejection(PushRejection.Type.ABORT, "remote-changegroup parts are not accepted in a push");
            default -> {
                if (p.kind().startsWith("reply:")) {
                    throw new PushRejection(PushRejection.Type.FAIL, "reply part in a request");
                }
                return false;
            }
        }
        return true;
    }

    /** Turns the parameters of a {@code pushvars} part into hook environment names; keys that are not valid user variable names are dropped. */
    private static Map<String, String> pushvarEnv(Part p) {
        Map<String, String> m = new LinkedHashMap<>();
        for (PartParam pp : p.params()) {
            String name = io.github.search5.hg4j.internal.hooks.HookValues.userVarName(new String(pp.key(), StandardCharsets.ISO_8859_1));
            if (name != null) {
                m.put(name, new String(pp.value(), StandardCharsets.UTF_8));
            }
        }
        return m;
    }

    // ------------------------------------------------------------------ reading state

    /**
     * Returns the phases as of now, including changes made inside this request.
     *
     * @implNote The result is cached and shared (callers must not modify it); it is recomputed when {@link #invalidatePhases} was
     *     called or the revision count differs from the cached length. The cost of a recompute is linear in the revision count
     *     plus the ancestors walked by {@link #lower}.
     */
    byte[] phases() {
        if (phaseCache == null || cacheVersion != phaseVersion || phaseCache.length != a.ctx.dag.count()) {
            phaseCache = computePhases();
            cacheVersion = phaseVersion;
        }
        return phaseCache;
    }

    /**
     * Computes phases by the push rules: new changesets get public (publishing server) or draft; contained existing changesets
     * and their ancestors are lowered to public on a publishing server (or when proven); then phase-heads and pushkey moves apply.
     *
     * @implNote Order matters. (1) New revisions get the base phase. (2) Contained existing revisions are lowered: a proven secret
     *     one to the base phase, a served one on a publishing server to public. A hidden existing draft is skipped here, so being
     *     sent again does not publish it; it can still become public as an ancestor of a new changeset in step (3), because lowering
     *     walks all ancestors (observed on Mercurial 7.2: such a hidden draft does become public as an ancestor of a new changeset
     *     pushed to a publishing server; but when the hidden draft itself is pushed again, Mercurial 7.2 publishes it, while this
     *     step leaves it draft; that difference is kept on purpose: resending the node of a hidden changeset must
     *     not make it public and visible again, which would let a client undo the hiding without any new changeset). (3) On a
     *     publishing server every contained new revision and its ancestors become public. (4) {@code phase-heads} entries with phase
     *     0, then phase moves from {@code pushkey} parts, are applied in order of arrival; phases are only ever lowered, never raised.
     */
    byte[] computePhases() {
        Dag dag = a.ctx.dag;
        int n = dag.count();
        int old = dag.oldCount();
        byte[] ph = Arrays.copyOf(a.ctx.phases, n);
        byte pub = (byte) (pj.publishing ? 0 : 1);
        for (int r = old; r < n; r++) {
            ph[r] = pub;
        }
        for (int r = contained.nextSetBit(0); r >= 0 && r < old; r = contained.nextSetBit(r + 1)) {
            if (proven.get(r)) {
                lower(dag, ph, r, pub);
            } else if (pj.publishing && served(r)) {
                // A hidden existing draft is not made public even if it was sent again (Mercurial makes it appear public).
                // Becoming public as an ancestor of a visible new changeset is handled below.
                lower(dag, ph, r, (byte) 0);
            }
        }
        if (pj.publishing) {
            for (int r = contained.nextSetBit(old); r >= 0 && r < n; r = contained.nextSetBit(r + 1)) {
                lower(dag, ph, r, (byte) 0);
            }
        }
        // a new revision keeps the phase decided above even if its parent has a lower phase; a more secret parent is followed (proven ones were already lowered)
        for (int i = 0; i < phaseHeadNode.size(); i++) {
            if (phaseHeadPhase.get(i)[0] == 0) {
                int r = dag.find(phaseHeadNode.get(i));
                if (r >= 0) {
                    lower(dag, ph, r, (byte) 0);
                }
            }
        }
        for (int i = 0; i < pushkeyPhaseNode.size(); i++) {
            int r = dag.find(pushkeyPhaseNode.get(i));
            if (r >= 0) {
                lower(dag, ph, r, (byte) pushkeyPhase.get(i)[0]);
            }
        }
        return ph;
    }

    /**
     * Lowers the phase of {@code rev} and of its ancestors to {@code target} where it is higher.
     *
     * @implNote Iterative breadth-first walk with an explicit queue, so deep histories cannot overflow the stack. An ancestor that
     *     is already at or below {@code target} is not walked further, so each revision is visited at most once per call.
     */
    private static void lower(Dag dag, byte[] ph, int rev, byte target) {
        java.util.ArrayDeque<Integer> work = new java.util.ArrayDeque<>();
        if (ph[rev] > target) {
            ph[rev] = target;
        }
        work.add(rev);
        while (!work.isEmpty()) {
            int r = work.poll();
            for (int p : new int[] {dag.p1(r), dag.p2(r)}) {
                if (p >= 0 && ph[p] > target) {
                    ph[p] = target;
                    work.add(p);
                }
            }
        }
    }

    /**
     * Returns whether the revision "exists" for request handling: a new revision, a non-secret existing one, or a proven secret one.
     * An unproven secret changeset counts as absent, so error texts cannot be used to probe for it.
     */
    boolean present(int rev) {
        return rev >= 0 && (rev >= oldCount() || a.ctx.phases[rev] < 2 || proven.get(rev));
    }

    /** Returns the branch name and topic bytes of a new revision. */
    byte[][] newBranchAndTopic(int rev) {
        return newBranchTopic.get(rev - oldCount());
    }

    /** Whether a {@code phase-heads} entry of this request makes a changeset public. */
    boolean publishesViaPhaseHeads() {
        for (int[] p : phaseHeadPhase) {
            if (p[0] == 0) {
                return true;
            }
        }
        return false;
    }

    /** Whether a {@code pushkey} of this request makes a changeset public. */
    boolean publishesViaPushkey() {
        for (int[] p : pushkeyPhase) {
            if (p[0] == 0) {
                return true;
            }
        }
        return false;
    }

    /** Returns whether the revision is served: it exists ({@link #present}) and is not hidden. New revisions are always served. */
    boolean served(int rev) {
        if (!present(rev)) {
            return false;
        }
        return rev >= oldCount() || !a.ctx.st.isHidden(rev);
    }

    /** Looks a node up in the changelog being applied (old and new revisions); -1 when unknown. Visibility is checked separately. */
    private int find(byte[] node) {
        int r = a.ctx.dag.find(node);
        return r;
    }

    /** Returns whether the node is all zero bytes (the null revision). */
    static boolean isZero(byte[] node) {
        for (byte b : node) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    /** Returns the branch name of a revision; for new revisions the name noted by {@link #noteNewChangeset} (the old changelog is not consulted). */
    String branchOf(int rev) throws IOException {
        int old = oldCount();
        if (rev >= old) {
            return newBranch.get(rev - old);
        }
        return Changelog.branchOf(a.ctx.st.changelog().read(rev));
    }

    /** Returns whether the revision closes its branch (the flag noted for new revisions, the stored changeset for old ones). */
    boolean closes(int rev) throws IOException {
        int old = oldCount();
        if (rev >= old) {
            return closedNew.get(rev - old);
        }
        return Changelog.closes(a.ctx.st.changelog().read(rev));
    }

    /**
     * Remembers the branch and closing flag of a newly received changeset.
     *
     * @implNote Slots are filled with {@code default} when revisions arrive out of the noted order, so the list always covers
     *     every new revision number.
     */
    void noteNewChangeset(int rev, ChangesetData d) {
        int i = rev - oldCount();
        while (newBranch.size() <= i) {
            newBranch.add("default");
        }
        newBranch.set(i, Changelog.branchOf(d));
        while (newBranchTopic.size() <= i) {
            newBranchTopic.add(new byte[][] {"default".getBytes(StandardCharsets.US_ASCII), null});
        }
        newBranchTopic.set(i, io.github.search5.hg4j.internal.query.TopicHeads.branchAndTopic(d.extra()));
        if (Changelog.closes(d)) {
            closedNew.set(i);
        }
    }

    // ------------------------------------------------------------------ head count

    /**
     * Counts the open heads: present revisions without a present child that do not close their branch. Unproven secret changesets
     * are ignored and obsolete heads are counted; an empty repository has one head (the null revision).
     *
     * @implNote Two linear passes over all revisions with one {@link BitSet}; called twice per changegroup part.
     */
    int countHeads() throws IOException {
        Dag dag = a.ctx.dag;
        int n = dag.count();
        boolean any = false;
        for (int r = 0; r < n && !any; r++) {
            any = present(r);
        }
        if (!any) {
            return 1; // an empty repository has one head, the null revision
        }
        BitSet hasChild = new BitSet(n);
        for (int r = 0; r < n; r++) {
            if (!present(r)) {
                continue;
            }
            int p1 = dag.p1(r);
            int p2 = dag.p2(r);
            if (p1 >= 0) {
                hasChild.set(p1);
            }
            if (p2 >= 0) {
                hasChild.set(p2);
            }
        }
        int heads = 0;
        for (int r = 0; r < n; r++) {
            if (present(r) && !hasChild.get(r) && !closes(r)) {
                heads++;
            }
        }
        return heads;
    }

    /** Records the head count before a changegroup part; the first call also fixes the count at the start of the request. */
    void beginChangegroup() throws IOException {
        partBefore = countHeads();
        if (headsAtStart < 0) {
            headsAtStart = partBefore;
        }
    }

    /** Ends a changegroup part and returns the bundle1-style result number (1 for no change in heads, 1 + n for n more heads, -1 - n for n fewer); the head count at the end of the request is updated. */
    int endChangegroup() throws IOException {
        int after = countHeads();
        headsAtEnd = after;
        int delta = after - partBefore;
        return delta == 0 ? 1 : delta > 0 ? 1 + delta : delta - 1;
    }

    // ------------------------------------------------------------------ check:*

    /** Builds the {@code PUSHRACED} rejection (mapped to {@code CONCURRENT}); the suffix adds detail that never reveals hidden or secret nodes. */
    private static PushRejection raced(String suffix) {
        return new PushRejection(PushRejection.Type.PUSHRACED, RACED + suffix);
    }

    /**
     * Handles {@code check:heads} and {@code check:updated-heads}. Plain {@code check:heads} requires the set of served heads to
     * equal the announced set exactly (the null node stands for an empty repository); {@code updated} only requires each announced
     * node to be served and to have no served descendant on its branch. Any difference raises a push-raced rejection with the
     * same text, so a hidden or secret head cannot be told from an unknown one.
     */
    private void checkHeads(Part p, boolean updated) throws IOException {
        List<byte[]> nodes = PartPayloads.decodeNodes(p.payloadBytes());
        a.ensureTx();
        if (!updated) {
            BitSet servedSet = new BitSet();
            Dag dag = a.ctx.dag;
            int n = dag.count();
            BitSet hasChild = new BitSet(n);
            for (int r = 0; r < n; r++) {
                if (served(r)) {
                    servedSet.set(r);
                    int p1 = dag.p1(r);
                    int p2 = dag.p2(r);
                    if (p1 >= 0) {
                        hasChild.set(p1);
                    }
                    if (p2 >= 0) {
                        hasChild.set(p2);
                    }
                }
            }
            BitSet want = new BitSet();
            for (byte[] node : nodes) {
                if (isZero(node) && servedSet.isEmpty()) {
                    continue; // an empty repository has one head, the null revision
                }
                int r = find(node);
                if (r < 0 || !servedSet.get(r)) {
                    throw raced("");
                }
                want.set(r);
            }
            BitSet have = new BitSet();
            for (int r = servedSet.nextSetBit(0); r >= 0; r = servedSet.nextSetBit(r + 1)) {
                if (!hasChild.get(r)) {
                    have.set(r);
                }
            }
            if (!want.equals(have)) {
                throw raced("");
            }
            return;
        }
        BitSet groupHeads = null;
        if (job.topicSupport) {
            // with topic support a head of any group passes
            var data = io.github.search5.hg4j.internal.query.TopicHeads.of(a.ctx.st);
            groupHeads = new BitSet();
            for (var g : io.github.search5.hg4j.internal.query.TopicHeads.groups(data, data.phase(), 0)) {
                for (int h : g.heads()) {
                    groupHeads.set(h);
                }
            }
        }
        for (byte[] node : nodes) {
            int r = isZero(node) ? -1 : find(node);
            if (r < 0 || !served(r)) {
                throw raced("");
            }
            boolean head = groupHeads != null && r < oldCount() ? groupHeads.get(r) : !hasServedDescendantInBranch(r);
            if (!head) {
                throw raced("");
            }
        }
    }

    /** Returns whether a served descendant of {@code rev} lies on the same branch; one forward pass over later revisions (parents always have lower numbers). */
    private boolean hasServedDescendantInBranch(int rev) throws IOException {
        Dag dag = a.ctx.dag;
        int n = dag.count();
        String branch = branchOf(rev);
        BitSet desc = new BitSet(n);
        desc.set(rev);
        for (int r = rev + 1; r < n; r++) {
            int p1 = dag.p1(r);
            int p2 = dag.p2(r);
            if ((p1 >= 0 && desc.get(p1)) || (p2 >= 0 && desc.get(p2))) {
                desc.set(r);
                if (served(r) && branchOf(r).equals(branch)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Returns the current value of a bookmark including changes made by earlier parts of this request, or {@code null} when absent or deleted. */
    byte @Nullable [] currentMark(String name) {
        if (deleted.contains(name)) {
            return null;
        }
        byte[] o = markOverlay.get(name);
        if (o != null) {
            return o;
        }
        return storedMarks().get(name);
    }

    /** Returns a name index of the stored bookmarks, so entries do not scan the list; rebuilt when the list object changes (first entry of a duplicate name wins). */
    private Map<String, byte[]> storedMarks() {
        if (indexedFrom != a.ctx.marks) {
            Map<String, byte[]> m = new java.util.HashMap<>();
            for (var e : a.ctx.marks) {
                m.putIfAbsent(new String(e.name(), StandardCharsets.UTF_8), e.node());
            }
            storedMarkIndex = m;
            indexedFrom = a.ctx.marks;
        }
        return storedMarkIndex;
    }

    /** Returns the {@code ui.fallbackencoding} charset, read once from the configuration. */
    private java.nio.charset.Charset fallback() {
        java.nio.charset.Charset f = fallback;
        if (f == null) {
            f = Bookmarks.fallbackOf(job.repo);
            fallback = f;
        }
        return f;
    }

    /**
     * Text of a name received in a part: valid UTF-8 as is, otherwise decoded with the fallback encoding (no U+FFFD). Decoding
     * is used only for hook environment variables and error texts (raw bytes cannot go into an environment variable); matching
     * against stored names is skipped when {@link #isUtf8} is false.
     */
    private String shown(byte[] raw) {
        return TextDecoding.decode(raw, fallback());
    }

    /** Returns whether the bytes are strictly valid UTF-8 (malformed or unmappable input is reported, not replaced). */
    private static boolean isUtf8(byte[] raw) {
        try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(raw));
            return true;
        } catch (java.nio.charset.CharacterCodingException e) {
            return false;
        }
    }

    /** Abort text that follows Mercurial 7.2 (the shape of a Python UTF-8 decoding error); the name is shown decoded. */
    private String decodingAbort(byte[] raw) {
        int i = 0;
        var dec = StandardCharsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
        java.nio.ByteBuffer in = java.nio.ByteBuffer.wrap(raw);
        dec.decode(in, java.nio.CharBuffer.allocate(raw.length + 1), true);
        i = in.position();
        int b = raw[Math.min(i, raw.length - 1)] & 0xff;
        String why = b >= 0xc2 && b <= 0xf4 ? (i + 1 >= raw.length ? "unexpected end of data" : "invalid continuation byte")
                : "invalid start byte";
        return "decoding near '" + shown(raw) + "': 'utf-8' codec can't decode byte 0x" + String.format("%02x", b) + " in position " + i
                + ": " + why + "!";
    }

    /** Returns whether the application excludes the bookmark name from exchange. */
    private boolean excluded(String name) {
        return io.github.search5.hg4j.internal.write.BookmarkWriter.excluded(job.bookmarkExcluded, name);
    }

    /**
     * Handles {@code check:bookmarks}: each announced bookmark state must equal the current one, otherwise the push is raced.
     *
     * @implNote A name that is not valid UTF-8 matches no stored name: the code does not look it up decoded, so the entry reads as
     *     missing. This follows what Mercurial 7.2 and its Rust variant were observed to do. Error texts show the first 12 hex digits
     *     of nodes; a bookmark whose current target is hidden gives the bare raced text so that the node is not revealed.
     */
    private void checkBookmarks(Part p) throws IOException {
        List<PartPayloads.BookmarkEntry> entries = PartPayloads.decodeBookmarks(p.payloadBytes());
        a.ensureTx();
        for (PartPayloads.BookmarkEntry e : entries) {
            // a non-UTF-8 name matches no stored name (Mercurial 7.2 and its Rust variant do not look it up decoded)
            boolean valid = isUtf8(e.name());
            String name = valid ? new String(e.name(), StandardCharsets.UTF_8) : shown(e.name());
            if (excluded(name)) {
                throw new PushRejection(PushRejection.Type.ABORT, "bookmark " + name + " is not exchanged");
            }
            byte[] cur = valid ? currentMark(name) : null;
            boolean wantMissing = PartPayloads.isAbsentMarker(e.node());
            if (cur != null) {
                int cr = find(cur);
                if (cr >= 0 && !served(cr)) {
                    throw raced(""); // the node of a hidden target must not appear in the text
                }
            }
            if (wantMissing) {
                if (cur != null) {
                    throw raced(" (bookmark \"" + name + "\" set on " + HEX.formatHex(cur).substring(0, 12) + ", expected missing)");
                }
            } else if (cur == null) {
                throw raced(" (bookmark \"" + name + "\" is missing, expected " + HEX.formatHex(e.node()).substring(0, 12) + ")");
            } else if (!Arrays.equals(cur, e.node())) {
                throw raced(" (bookmark \"" + name + "\" move from " + HEX.formatHex(e.node()).substring(0, 12) + " to "
                        + HEX.formatHex(cur).substring(0, 12) + ")");
            }
        }
    }

    /** Returns the display name of a phase number, as used in raced messages. */
    private static String phaseName(int n) {
        return switch (n) {
            case 0 -> "public";
            case 1 -> "draft";
            case 2 -> "secret";
            case 32 -> "archived";
            case 96 -> "internal";
            default -> String.valueOf(n);
        };
    }

    /** Returns whether the number is a phase this library knows: public, draft, secret, archived (32) or internal (96). */
    private static boolean knownPhase(int n) {
        return n == 0 || n == 1 || n == 2 || n == 32 || n == 96;
    }

    /**
     * Handles {@code check:phases}: each announced phase must equal the current phase of the node.
     *
     * @throws PushRejection {@code FAIL} for an unknown phase number or a node that is not present (Mercurial exits abnormally
     *     there), {@code PUSHRACED} for a different phase
     */
    private void checkPhases(Part p) throws IOException {
        List<PartPayloads.PhaseHead> entries = PartPayloads.decodePhases(p.payloadBytes());
        a.ensureTx();
        for (PartPayloads.PhaseHead e : entries) {
            if (!knownPhase(e.phase())) {
                throw new PushRejection(PushRejection.Type.FAIL, "unknown phase"); // Mercurial exits abnormally here
            }
            if (isZero(e.node())) {
                if (e.phase() != 0) {
                    throw raced(" (" + HEX.formatHex(e.node()).substring(0, 12) + " is public expected " + phaseName(e.phase()) + ")");
                }
                continue; // the null revision is always public
            }
            int r = find(e.node());
            if (r < 0 || !present(r)) {
                throw new PushRejection(PushRejection.Type.FAIL, "unknown revision");
            }
            int cur = phases()[r];
            if (cur != e.phase()) {
                throw raced(" (" + HEX.formatHex(e.node()).substring(0, 12) + " is " + phaseName(cur) + " expected "
                        + phaseName(e.phase()) + ")");
            }
        }
    }

    // ------------------------------------------------------------------ phase-heads part

    /**
     * Handles a {@code phase-heads} part: records the announced phases and notes that phases moved if the resulting array differs.
     *
     * @implNote The pre-changegroup Java hook is fired before the first change of the request. A node outside what the server shows
     *     (unproven secret, hidden) is rejected with the same {@code FAIL} text as an unknown node, as in the pushkey part. The
     *     phases are only recorded here; {@link #computePhases} applies them.
     */
    private void phaseHeads(Part p) throws IOException {
        List<PartPayloads.PhaseHead> entries = PartPayloads.decodePhases(p.payloadBytes());
        a.ensureTx();
        a.firePreChangegroupJavaOnly();
        byte[] before = phases().clone();
        for (PartPayloads.PhaseHead e : entries) {
            int ph = e.phase();
            if (!knownPhase(ph)) {
                throw new PushRejection(PushRejection.Type.FAIL, "unknown phase");
            }
            int r = find(e.node());
            // outside what the server shows (unproven secret, hidden) is rejected like an unknown node, as in the pushkey part
            if (r < 0 || !served(r)) {
                throw new PushRejection(PushRejection.Type.FAIL, "unknown revision");
            }
            phaseHeadPhase.add(new int[] {ph});
            phaseHeadNode.add(e.node());
        }
        invalidatePhases();
        if (!Arrays.equals(before, phases())) {
            markPhasesMoved();
        }
    }

    // ------------------------------------------------------------------ bookmarks part

    /** Shares the broken-name test with the {@code pushkey} command (leading and trailing blanks are ASCII blanks). */
    private static boolean brokenName(String name) {
        return io.github.search5.hg4j.internal.write.Pushkey.brokenName(name.getBytes(StandardCharsets.UTF_8));
    }

    /** Returns whether the name looks like a diverged bookmark ({@code name@suffix} with a non-empty suffix). */
    private static boolean divergent(String name) {
        return name.indexOf('@') >= 0 && !name.endsWith("@");
    }

    /**
     * Handles a {@code bookmarks} part (the compatibility form of bookmark pushkeys).
     *
     * <p>Per entry, in order: a diverged name runs {@code prepushkey} and then aborts; an excluded or invalid name aborts; a hidden
     * current target aborts; the {@code prepushkey} hook runs; the change is recorded. All hooks of the part run before the moved
     * marker is set at the end of the part.
     *
     * @implNote A target node that is missing or secret is not rejected at once; it is queued and checked at the end of the request
     *     by {@link #verifyPendingTargets}, so both cases give the same answer at the same point. A name that is not valid UTF-8 is
     *     decoded with the fallback encoding for hooks and messages only: a delete of such a name succeeds without touching any
     *     stored name (the close hooks still run), and a set aborts at the end of the request after the {@code prepushkey} hooks
     *     of all entries ran. This is what the code does; observed in Mercurial 7.2: a delete of such a name succeeds with all close hooks, and a set aborts with a decoding error after the {@code prepushkey} hooks of all entries ran (its {@code pushkey} hooks also ran after the abort; this library does the same, re-observed 2026-12-11).
     */
    private void bookmarksPart(Part p) throws IOException {
        List<PartPayloads.BookmarkEntry> entries = PartPayloads.decodeBookmarks(p.payloadBytes());
        a.ensureTx();
        a.firePreChangegroupJavaOnly();
        for (PartPayloads.BookmarkEntry e : entries) {
            boolean valid = isUtf8(e.name());
            String name = valid ? new String(e.name(), StandardCharsets.UTF_8) : shown(e.name());
            if (divergent(name)) {
                // Mercurial runs the prepushkey hook and then aborts; post pushkey hooks and close hooks do not run
                byte[] cur = valid ? currentMark(name) : null;
                runPrepushkey("bookmarks", name, cur == null ? "" : HEX.formatHex(cur),
                        PartPayloads.isAbsentMarker(e.node()) ? "" : HEX.formatHex(e.node()), false);
                throw new PushRejection(PushRejection.Type.ABORT, "cannot accept divergent bookmark " + name + "!");
            }
            if (excluded(name)) {
                throw new PushRejection(PushRejection.Type.ABORT, "bookmark " + name + " is not exchanged");
            }
            if (brokenName(name) || !PartPayloads.isAbsentMarker(e.node()) && BookmarkWriter.readsAsRevision(name)) {
                throw new PushRejection(PushRejection.Type.ABORT, "invalid bookmark name");
            }
            byte[] old = valid ? currentMark(name) : null;
            if (old != null) {
                int or = find(old);
                if (or >= 0 && !served(or)) {
                    throw new PushRejection(PushRejection.Type.ABORT, "bookmark " + name + " cannot be changed");
                }
            }
            byte[] node = e.node();
            boolean delete = PartPayloads.isAbsentMarker(node);
            if (!delete && !isZero(node)) {
                int r = find(node);
                if (r < 0 || !served(r)) {
                    // a secret node and a missing node give the same answer at the same point (even the hook calls do not differ); checked again at the end of the request
                    pendingTargets.add(node);
                }
            }
            String oldHex = old == null ? "" : HEX.formatHex(old);
            String newHex = delete ? "" : HEX.formatHex(node);
            runPrepushkey("bookmarks", name, oldHex, newHex, false);
            if (!valid) {
                // Mercurial: a delete succeeds without touching any name, and a set aborts after the prepushkey hooks of all entries ran
                if (!delete && undecodableName == null) {
                    undecodableName = e.name();
                }
                if (delete) {
                    noopDeletes.add(name);
                }
            } else {
                setMark(name, delete ? null : node);
            }
            pj.pushkeysDone.add(new PushJob.PushkeyDone("bookmarks", name, oldHex, newHex, true, true));
        }
        // all prepushkey hooks of a part run before any change, so the moved marker is set at the end of the part
        if (!entries.isEmpty()) {
            markBookmarkMoved();
        }
    }

    /** Makes later hooks (including {@code prepushkey}) receive {@code HG_BOOKMARK_MOVED}. */
    private void markBookmarkMoved() {
        io.github.search5.hg4j.internal.hooks.TransactionHooks th = a.th;
        if (th != null) {
            th.bookmarkMoved();
        }
    }

    /** Makes later hooks (including {@code prepushkey}) receive {@code HG_PHASES_MOVED}. */
    private void markPhasesMoved() {
        io.github.search5.hg4j.internal.hooks.TransactionHooks th = a.th;
        if (th != null) {
            th.phasesMoved();
        }
    }

    /** Records a bookmark change (null node deletes) in the operation list and in the overlay that later parts of the request see. */
    private void setMark(String name, byte @Nullable [] node) {
        bookmarkOps.add(new BookmarkOp(name, node));
        if (node == null) {
            deleted.add(name);
            markOverlay.remove(name);
        } else {
            deleted.remove(name);
            markOverlay.put(name, node);
        }
    }

    /** End of the request: every node a bookmark points to must be in the repository and served; also reports a deferred undecodable-name abort. */
    void verifyPendingTargets() throws IOException {
        if (undecodableName != null) {
            throw new PushRejection(PushRejection.Type.ABORT, decodingAbort(undecodableName));
        }
        for (byte[] node : pendingTargets) {
            int r = find(node);
            if (r < 0 || !served(r)) {
                throw new PushRejection(PushRejection.Type.ABORT, "bookmark target is not available");
            }
        }
    }

    // ------------------------------------------------------------------ pushkey part

    /**
     * Handles a {@code pushkey} part.
     *
     * <p>The {@code prepushkey} hook runs first for any namespace and key; only if it passes is the change applied. A reply part
     * with {@code 1} or {@code 0} is always queued. A failed mandatory part aborts the request with {@code PUSHKEY}, returning the
     * received parameter bytes unchanged.
     *
     * @throws PushRejection {@code FAIL} for a missing parameter or a NUL byte (which cannot be put into a hook environment)
     */
    private void pushkeyPart(Part p) throws IOException {
        byte[] rawNs = p.param("namespace");
        byte[] rawKey = p.param("key");
        byte[] rawOld = p.param("old");
        byte[] rawNew = p.param("new");
        if (rawNs == null || rawKey == null || rawOld == null || rawNew == null) {
            throw new PushRejection(PushRejection.Type.FAIL, "missing pushkey parameter");
        }
        if (hasNul(rawNs) || hasNul(rawKey) || hasNul(rawOld) || hasNul(rawNew)) {
            throw new PushRejection(PushRejection.Type.FAIL, "bad pushkey parameter"); // cannot be put into a hook environment
        }
        String ns = new String(rawNs, StandardCharsets.UTF_8);
        String key = TextDecoding.decode(rawKey, fallback()); // a received name is decoded with the fallback encoding and stored as UTF-8
        String oldV = new String(rawOld, StandardCharsets.UTF_8);
        String newV = new String(rawNew, StandardCharsets.UTF_8);
        a.ensureTx();
        a.firePreChangegroupJavaOnly();
        if (ns.equals("bookmarks") && excluded(key)) {
            throw new PushRejection(PushRejection.Type.ABORT, "bookmark " + key + " is not exchanged"); // before the application's own checks
        }
        // the hook runs before the decision, for any namespace and key
        boolean passed = runPrepushkey(ns, key, oldV, newV, true);
        boolean ok = passed && applyPushkey(ns, key, oldV, newV);
        if (passed) {
            pj.pushkeysDone.add(new PushJob.PushkeyDone(ns, key, oldV, newV, false, ok));
        }
        pj.replies.add(new PushJob.Reply("reply:pushkey", true, p.id(), ok ? "1" : "0"));
        if (!ok && p.mandatory()) {
            // the received bytes are returned unchanged (carried as ISO-8859-1 and turned back into bytes in the response)
            Map<String, String> m = new LinkedHashMap<>();
            m.put("in-reply-to", String.valueOf(p.id()));
            m.put("namespace", new String(rawNs, StandardCharsets.ISO_8859_1));
            m.put("key", new String(rawKey, StandardCharsets.ISO_8859_1));
            m.put("new", new String(rawNew, StandardCharsets.ISO_8859_1));
            m.put("old", new String(rawOld, StandardCharsets.ISO_8859_1));
            throw new PushRejection(PushRejection.Type.PUSHKEY, "pushkey failed", m);
        }
    }

    /** Returns whether the bytes contain a NUL. */
    private static boolean hasNul(byte[] v) {
        for (byte b : v) {
            if (b == 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Applies one pushkey part (bookmarks or phases). Returns true on success; an unchanged bookmark value still counts as an update.
     *
     * @implNote Phases: the move is accepted only as a lowering from the stated old phase; a value above 2 and a null or
     *     working-copy pseudo node change nothing but succeed; a negative new value changes nothing and reports failure. Numbers are
     *     parsed like Python integers and anything beyond 63 bits equals no phase.
     */
    private boolean applyPushkey(String ns, String key, String oldV, String newV) throws IOException {
        switch (ns) {
            case "bookmarks" -> {
                if (divergent(key) || brokenName(key) || !newV.isEmpty() && BookmarkWriter.readsAsRevision(key)) {
                    return false;
                }
                byte[] cur = currentMark(key);
                if (cur != null) {
                    int cr = find(cur);
                    if (cr >= 0 && !served(cr)) {
                        return false;
                    }
                }
                String curHex = cur == null ? "" : HEX.formatHex(cur);
                if (!(curHex.equals(oldV) || curHex.equals(newV))) {
                    return false;
                }
                byte[] node = null;
                if (!newV.isEmpty()) {
                    if (newV.length() != 40 || newV.equals("f".repeat(40))) {
                        return false;
                    }
                    try {
                        node = HEX.parseHex(newV);
                    } catch (IllegalArgumentException e) {
                        return false;
                    }
                    int r = find(node);
                    if (r < 0 || !served(r)) {
                        return false;
                    }
                }
                setMark(key, node);
                markBookmarkMoved();
                return true;
            }
            case "phases" -> {
                byte[] node;
                try {
                    node = HEX.parseHex(key);
                } catch (IllegalArgumentException e) {
                    throw new PushRejection(PushRejection.Type.FAIL, "bad key");
                }
                if (node.length != 20 || oldV.isEmpty() || newV.isEmpty()) {
                    throw new PushRejection(PushRejection.Type.FAIL, "bad phase");
                }
                if (isZero(node) || key.equals("f".repeat(40))) {
                    return true; // same as the command: the null revision and the working-copy pseudo revision change nothing
                }
                int r = find(node);
                if (r < 0 || !present(r)) {
                    throw new PushRejection(PushRejection.Type.FAIL, "unknown revision"); // a secret one is the same as a missing one
                }
                if (!served(r)) { // outside what the server shows (secret, hidden): not changed
                    return false;
                }
                java.math.BigInteger oldNumber = io.github.search5.hg4j.internal.txn.PyInt.parse(oldV);
                java.math.BigInteger newNumber = io.github.search5.hg4j.internal.txn.PyInt.parse(newV);
                if (oldNumber == null || newNumber == null) {
                    throw new PushRejection(PushRejection.Type.FAIL, "bad phase");
                }
                // same reading as the command: -1 is like any other negative number; a value beyond the int range equals no phase
                long o = oldNumber.bitLength() < 63 ? oldNumber.longValue() : Long.MAX_VALUE;
                long nw = newNumber.bitLength() < 63 ? newNumber.longValue() : Long.MAX_VALUE;
                int cur = phases()[r];
                if (nw < 0) {
                    return false; // same as the command: a negative new value (also -1) changes nothing and reports 0
                }
                boolean lower = cur == o && nw < cur;
                if (!lower) {
                    return cur == nw;
                }
                if (nw > 2) {
                    return true;
                }
                pushkeyPhase.add(new int[] {(int) nw});
                pushkeyPhaseNode.add(node);
                invalidatePhases();
                markPhasesMoved();
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    /** Whether this request moved phases (through pushkey parts or phase-heads). */
    boolean touchesPhases() {
        return !pushkeyPhaseNode.isEmpty() || !phaseHeadNode.isEmpty();
    }

    // ------------------------------------------------------------------ hooks

    /** Builds the hook environment of a pushkey; {@code HG_PUSHKEYCOMPAT} is set only for the bookmarks compatibility form in a bundle2 push. */
    private Map<String, String> pushkeyEnv(String ns, String key, String oldV, String newV, boolean compat) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("HG_NAMESPACE", ns);
        env.put("HG_KEY", key);
        env.put("HG_OLD", oldV);
        env.put("HG_NEW", newV);
        if (compat && ns.equals("bookmarks") && pj.bundle2) {
            env.put("HG_PUSHKEYCOMPAT", "1");
        }
        return env;
    }

    /**
     * Runs {@code prepushkey} before the transaction is closed. {@code part} is true for a {@code pushkey} part: the shell hook
     * always runs and its rejection prints a {@code pushkey-abort:} line and makes that part fail (false). Any other rejection
     * cancels the whole request. For a bookmarks part the shell hook runs only when {@code server.bookmarks-pushkey-compat} is on;
     * Java hooks always run.
     *
     * @implNote The hook sees a pending view that includes the changesets received so far in this request, because the transaction
     *     is not closed yet. A hook configuration error is reported as {@code HOOK}.
     */
    private boolean runPrepushkey(String ns, String key, String oldV, String newV, boolean part) throws IOException {
        boolean shell = part || pj.bookmarksPushkeyCompat;
        Map<String, String> env = pushkeyEnv(ns, key, oldV, newV, !part && shell);
        env.putAll(a.pendingEnv());
        io.github.search5.hg4j.internal.hooks.TransactionHooks th = a.th;
        if (th == null) {
            return true;
        }
        HookResult r;
        // show the state before closing so that changesets just received in this request are visible (the applied state when no pending file exists)
        try (var view = a.txnHooks.runner().view(true)) {
            PushkeyContext ctx = PushkeyContexts.of(HookPoint.PRE_PUSHKEY, env, view::hg);
            if (shell) {
                r = th.fire("prepushkey", env, ctx);
            } else {
                r = a.txnHooks.runner().runJavaPoint(HookPoint.PRE_PUSHKEY, ctx); // skip the shell hook but call the Java hook
            }
        } catch (io.github.search5.hg4j.internal.error.RepoFormatException e) {
            throw new TxnException(HgErrorKind.HOOK, "invalid hook configuration", null, e);
        }
        if (!r.rejected()) {
            return true;
        }
        if (part && r.shell()) {
            pj.out.write(("pushkey-abort: " + r.abortText() + "\n").getBytes(StandardCharsets.UTF_8));
            return false;
        }
        throw new io.github.search5.hg4j.internal.txn.HookRejection(String.valueOf(r.abortText()), r.cause());
    }

    /** Runs the post pushkey hooks (shell {@code pushkey}, Java {@code postPushkey}) after the transaction is closed. */
    void firePostPushkeys() {
        firePostPushkeys(true);
    }

    /**
     * Post pushkey hooks. On an aborted request only shell hooks run (after {@code rollback completed}, as in Mercurial); Java
     * hooks run only for changes that were applied. A bundle2 bookmarks part with {@code server.bookmarks-pushkey-compat=false}
     * runs only the Java hook.
     *
     * @param runJava false for an aborted request
     * @implNote Failures of a post hook are swallowed: the change is already applied and cannot be undone. The hook of a
     *     {@code pushkey} part gets no transaction environment ({@code HG_TXNID}, {@code HG_SOURCE}, {@code HG_URL},
     *     {@code HG_BUNDLE2}) but gets {@code HG_RET}.
     */
    void firePostPushkeys(boolean runJava) {
        io.github.search5.hg4j.internal.hooks.TransactionHooks th = a.th;
        if (th == null) {
            return;
        }
        for (PushJob.PushkeyDone d : pj.pushkeysDone) {
            Map<String, String> env = pushkeyEnv(d.namespace(), d.key(), d.oldValue(), d.newValue(),
                    d.compat() && (pj.bookmarksPushkeyCompat || !d.namespace().equals("bookmarks")));
            boolean shell = !(pj.bundle2 && d.compat() && !pj.bookmarksPushkeyCompat);
            boolean java = runJava && d.ok();
            try (var view = a.txnHooks.runner().view(false)) {
                if (!d.compat()) {
                    env.put("HG_RET", d.ok() ? "1" : "0");
                }
                io.github.search5.hg4j.hooks.PushkeyContext ctx = PushkeyContexts.of(HookPoint.POST_PUSHKEY, env, view::hg);
                if (!d.compat()) {
                    // the post hook of a pushkey part gets no transaction environment (HG_TXNID, HG_SOURCE, HG_URL, HG_BUNDLE2)
                    a.txnHooks.runner().run("pushkey", env, d.ok() ? ctx : null, pj.out, java);
                } else if (shell) {
                    th.fire("pushkey", env, ctx, java);
                } else if (java) {
                    a.txnHooks.runner().runJavaPostPoint(HookPoint.POST_PUSHKEY, ctx);
                }
            } catch (IOException | RuntimeException e) {
                // a failing post hook does not change what was applied
            }
        }
    }

    // ------------------------------------------------------------------ validation of received data (ReceivedChecks)

    private final ReceivedChecks checks;

    /** Delegates to {@link ReceivedChecks#checkReceived}: validates one received revision (always runs for a push, whatever {@code server.validate} says). */
    void checkReceived(ChangeApplier.Kind kind, byte[] filePath, byte[] node, byte[] p1, byte[] p2, int flags, byte[] text)
            throws IOException {
        checks.checkReceived(kind, filePath, node, p1, p2, flags, text);
    }

    /** Delegates to {@link ReceivedChecks#noteReceivedFile}. */
    void noteReceivedFile(byte[] filePath, byte[] node) {
        checks.noteReceivedFile(filePath, node);
    }

    /** Delegates to {@link ReceivedChecks#verifyFileRevisions}; call at the end of the request, before the transaction closes. */
    void verifyFileRevisions() throws IOException {
        checks.verifyFileRevisions();
    }

    /** Delegates to {@link ReceivedChecks#largefilesEnabled}. */
    boolean largefilesEnabled() {
        return checks.largefilesEnabled();
    }

    /** Delegates to {@link ReceivedChecks#verifyObjects}. */
    void verifyObjects(List<io.github.search5.hg4j.internal.query.ObjectFetch.Want> wants) throws IOException {
        checks.verifyObjects(wants);
    }

    // ------------------------------------------------------------------ end of request

    /** Returns the existing changesets that this request moved out of secret (proven ones whose final phase is below secret). */
    List<byte[]> revealedNodes() {
        List<byte[]> out = new ArrayList<>();
        byte[] ph = phases();
        for (int r = proven.nextSetBit(0); r >= 0; r = proven.nextSetBit(r + 1)) {
            if (ph[r] < 2) {
                out.add(a.ctx.dag.node(r));
            }
        }
        return out;
    }

    /** Java context for changegroup-family hooks; {@code type} is the hook name ({@code prechangegroup} or {@code changegroup}), other names give null. */
    static @Nullable HookContext changegroupContext(String type, Map<String, String> env, List<byte[]> nodes, List<byte[]> revealed,
            java.util.function.Supplier<io.github.search5.hg4j.api.Hg> repository) {
        HookPoint point = type.equals("prechangegroup") ? HookPoint.PRE_CHANGEGROUP
                : type.equals("changegroup") ? HookPoint.POST_CHANGEGROUP : null;
        if (point == null) {
            return null;
        }
        Map<String, String> copy = io.github.search5.hg4j.internal.hooks.HookKinds.contextEnv(env, type);
        List<io.github.search5.hg4j.NodeId> ids = new ArrayList<>();
        for (byte[] n : nodes) {
            ids.add(io.github.search5.hg4j.NodeId.fromBytes(n));
        }
        List<io.github.search5.hg4j.NodeId> rev = new ArrayList<>();
        for (byte[] n : revealed) {
            rev.add(io.github.search5.hg4j.NodeId.fromBytes(n));
        }
        return new io.github.search5.hg4j.hooks.ChangegroupContext() {
            @Override
            public HookPoint point() {
                return point;
            }

            @Override
            public io.github.search5.hg4j.api.Hg repository() {
                return repository.get();
            }

            @Override
            public Map<String, String> env() {
                return copy;
            }

            @Override
            public List<io.github.search5.hg4j.NodeId> nodes() {
                return List.copyOf(ids);
            }

            @Override
            public List<io.github.search5.hg4j.NodeId> revealedNodes() {
                return List.copyOf(rev);
            }
        };
    }

    /** For a request that only revealed secret changesets and added none: runs the Java {@code postChangegroup} hook once. */
    void fireRevealedOnly(List<byte[]> revealed) {
        if (a.txnHooks == null) {
            return;
        }
        try (var view = a.txnHooks.runner().view(false)) {
            HookContext ctx = changegroupContext("changegroup", Map.of(), List.of(), revealed, view::hg);
            if (ctx != null) {
                a.txnHooks.runner().runJavaPostPoint(HookPoint.POST_CHANGEGROUP, ctx);
            }
        }
    }

    /** Writes the notice line with the totals of the whole request, once, just before the transaction is closed. */
    void writeAddedLine() throws IOException {
        if (changesets == 0 && fileGroups == 0) {
            return;
        }
        int delta = headsAtEnd - headsAtStart;
        String line = "added " + changesets + " changesets with " + fileChanges + " changes to " + fileGroups + " files"
                + (delta > 0 ? " (+" + delta + " heads)" : delta < 0 ? " (-" + (-delta) + " heads)" : "") + "\n";
        pj.out.write(line.getBytes(StandardCharsets.UTF_8));
    }
}
