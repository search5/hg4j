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
package io.github.search5.hg4j.internal.wire;

import io.github.search5.hg4j.internal.config.ServerSettings;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.exchange.Bundle2Caps;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.BundleMaker;
import io.github.search5.hg4j.internal.exchange.BundleSelector;
import io.github.search5.hg4j.internal.exchange.PartParam;
import io.github.search5.hg4j.internal.exchange.PartPayloads;
import io.github.search5.hg4j.internal.exchange.PhaseLookup;
import io.github.search5.hg4j.internal.exchange.StreamClone;
import io.github.search5.hg4j.internal.exchange.UrlQuote;
import io.github.search5.hg4j.internal.query.Bookmarks;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.txn.TxnException;
import io.github.search5.hg4j.internal.wire.WireResponse.Kind;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * The commands that send changesets: {@code getbundle}, the old {@code changegroup} and {@code changegroupsubset}, and
 * {@code stream_out}.
 *
 * <p>Responses are streamed: the bundle is written while it is produced, so memory use does not grow with the size of the
 * transfer. Every check that can refuse a request runs before the response object is returned, so the response kind is known
 * before the first byte is written.
 *
 * @apiNote Only changesets that {@link Served} shows are sent; secret, internal, archived and hidden changesets are never
 *     offered. Failure to take the repository lock for a stream clone is reported as a refusal and not as a hang.
 * @implNote Post hooks ({@code outgoing}, {@code listkeys}) run while the response body is written and their output is
 *     collected for the SSH error channel. When the pre-hook of a listkeys request rejects inside the body, an
 *     {@code ERROR:ABORT} part ends the response and {@code outgoing} is skipped.
 */
final class BundleCommands {
    private static final String BUNDLE1_REFUSED =
            "incompatible Mercurial client; bundle2 required\n(see https://www.mercurial-scm.org/wiki/IncompatibleClient)\n";
    private static final Set<String> SERVER_VERSIONS = Set.of("01", "02", "03");
    private static final String CLIENT_BUGGY = "the client seems buggy";

    private final OpenRepo repo;
    private final WireOptions options;

    BundleCommands(OpenRepo repo, WireOptions options) {
        this.repo = repo;
        this.options = options;
    }

    /** Returns the lock wait in milliseconds: the application's setting when positive, otherwise the repository setting combined with the application's lock timeout. */
    private long lockWait(ServerSettings st) throws RepoFormatException {
        long w = options.push.lockWaitMillis;
        return w > 0 ? w : st.lockWaitMillis(options.push.lockTimeout);
    }

    // ---- visible set ----

    /** Rejects the virtual working-copy revision ({@code ffff...}) in any argument; Mercurial 7.2 fails such a request too. */
    private static void noWorkingCopy(byte[] n) {
        for (byte b : n) {
            if (b != -1) {
                return;
            }
        }
        throw new BadRequest("working copy revision");
    }

    /** Tells whether a boolean argument is true: anything except empty text and {@code 0}. */
    private static boolean isTrue(byte[] v) {
        String s = new String(v, StandardCharsets.ISO_8859_1);
        return !(s.isEmpty() || s.equals("0"));
    }

    /** Returns the nodes of the visible heads. */
    private static List<byte[]> visibleHeadNodes(Served s) {
        List<byte[]> out = new ArrayList<>();
        for (int r : s.heads()) {
            out.add(s.cl.node(r));
        }
        return out;
    }

    /** Returns the visible changesets that are ancestors of {@code heads} (inclusive) and not ancestors of {@code common} (inclusive), in revision order. A {@code null} {@code heads} means all heads. */
    private static List<byte[]> outgoing(Served s, List<byte[]> heads, List<byte[]> common) throws IOException {
        List<Integer> picked = null;
        if (heads != null) {
            picked = new ArrayList<>();
            for (byte[] h : heads) {
                if (!s.isNull(h)) {
                    picked.add(s.visibleRev(h));
                }
            }
            if (picked.isEmpty()) {
                return List.of();
            }
        }
        return BundleSelector.select(s.st, s::visible, picked, common, null, false, true);
    }

    /**
     * Returns the phase lookup for bundle output: a publishing server reports everything as public (0); otherwise the phase is
     * capped at 2 (secret is shown as draft-or-higher but never above 2) and unknown nodes are public.
     */
    private static PhaseLookup phaseLookup(Served s, boolean publishing) {
        return node -> {
            if (publishing) {
                return 0;
            }
            int r = s.cl.find(node);
            return r < 0 ? 0 : Math.min(2, s.st.phases()[r]);
        };
    }

    // ---- getbundle ----

    /**
     * Answers {@code getbundle}.
     *
     * <p>The decision order is: validate {@code heads} and {@code common} (unknown heads and the working-copy revision are
     * bad requests; unknown common nodes are dropped), send a matching pull bundle if one applies, then build the answer from
     * the bundle capabilities of the client. A client without bundle2 gets a changegroup 01 bundle, or the refusal text of an
     * incompatible client when the server does not accept legacy bundles. A bundle2 client gets the parts it asked for
     * ({@code cg}, {@code bookmarks}, {@code phases}, {@code listkeys}, {@code stream}).
     *
     * @param s the served view of this request
     * @param req the request
     * @return the response; a refusal is an {@code ERR} text for a legacy client, and an {@code ERROR:ABORT} bundle2 for a
     *     bundle2 client
     * @throws BadRequest for malformed or unknown arguments, a changegroup that cannot carry lfs, or a locked repository
     *     during a stream clone
     * @throws IOException on I/O failure
     * @apiNote When {@code server.disablefullbundle} is set, a clone that asks for all heads and has no common nodes is refused
     *     with the hint to remove {@code --pull} or upgrade Mercurial. A repository with the {@code lfs} requirement can be sent
     *     only as changegroup version 03. Stream data needs a peer that announces stream version {@code v2}; the server
     *     must allow uncompressed streaming and the repository must not contain secret changesets (unless allowed),
     *     internal or archived changesets, or obsolescence markers, otherwise the request is refused. The stream clone holds the
     *     repository lock only while the file list is fixed, not while the client reads.
     * @implNote A {@code bundle2=} capability with no entries counts as absent: Mercurial 7.2 then produces no changegroup part
     *     and runs no hook. If the client sends the {@code HG2} word without a {@code bundle2=} word, the answer is an empty
     *     bundle2 without parts, or a refusal when phases, bookmarks or stream data were requested. The changegroup version
     *     is the highest one that both sides support; when the peer lists none, version 01 is used without a version
     *     parameter.
     */
    WireResponse getbundle(Served s, WireRequest req) throws IOException {
        ServerSettings st = new ServerSettings(repo.config().toConfigSet());
        Map<String, byte[]> a = req.args();
        List<byte[]> heads = null;
        if (a.containsKey("heads") && a.get("heads").length > 0) {
            heads = Served.nodes(a.get("heads"));
            for (byte[] h : heads) {
                noWorkingCopy(h);
                if (!s.isNull(h) && s.visibleRev(h) < 0) {
                    throw new BadRequest("unknown head");
                }
            }
        }
        List<byte[]> common = new ArrayList<>();
        if (a.containsKey("common")) {
            for (byte[] n : Served.nodes(a.get("common"))) {
                noWorkingCopy(n);
                if (!s.isNull(n) && s.visibleRev(n) >= 0) {
                    common.add(n);
                }
            }
        }
        // a pull bundle comes before the normal answer
        if (pullBundleEnabled(st) && req.peerCaps().contains("partial-pull")) {
            Optional<Path> pb = PullBundles.find(s, repo.layout().hgDir(), heads, common, req.peerCaps(), options.warn, options.skippedLine,
                    options.physicalMemory.getAsLong());
            if (pb.isPresent()) {
                return fileResponse(Kind.STREAM, pb.get(), false);
            }
        }
        boolean bundle2 = false;
        Map<String, List<String>> peer = null;
        if (a.containsKey("bundlecaps")) {
            for (String c : new String(a.get("bundlecaps"), StandardCharsets.ISO_8859_1).split(",", -1)) {
                if (c.startsWith("HG2")) {
                    bundle2 = true;
                } else if (c.startsWith("bundle2=")) {
                    Map<String, List<String>> decoded = Bundle2Caps.decode(new String(UrlQuote.unquote(
                            Served.ascii(c.substring(8))), StandardCharsets.ISO_8859_1));
                    // a value without any capability equals no bundle2= word (see the implementation note)
                    peer = decoded.isEmpty() ? null : decoded;
                }
            }
        }
        boolean lfs = repo.requirements().contains("lfs");
        if (!bundle2) {
            for (String k : new String[] {"cg", "listkeys", "phases", "bookmarks", "cbattempted", "obsmarkers", "stream"}) {
                if (a.containsKey(k)) {
                    throw new BadRequest("bundle2-only argument");
                }
            }
            if (!st.acceptsLegacyBundle(false, repo.layout().has("generaldelta"))) {
                return WireResponse.of(Kind.ERR, Served.ascii(BUNDLE1_REFUSED));
            }
            if (lfs) {
                throw new BadRequest("changegroup 01 cannot carry lfs");
            }
            if (st.disableFullBundle() && fullClone(s, heads, common)) {
                return WireResponse.of(Kind.ERR, Served.ascii("server has pull-based clones disabled\n"));
            }
            List<byte[]> nodes = outgoing(s, heads, common);
            return outgoingHooks(req, nodes, WireResponse.of(Kind.STREAM,
                    out -> BundleMaker.writeChangegroup01(repo.layout(), nodes, phaseLookup(s, false), out,
                            repo.environment().strictNodemap())));
        }
        boolean wantCg = !a.containsKey("cg") || isTrue(a.get("cg"));
        if (wantCg && st.disableFullBundle() && fullClone(s, heads, common)) {
            return abort("server has pull-based clones disabled", "remove --pull if specified or upgrade Mercurial");
        }
        boolean wantBookmarks = a.containsKey("bookmarks") && isTrue(a.get("bookmarks"));
        boolean wantPhases = a.containsKey("phases") && isTrue(a.get("phases"));
        boolean wantStream = a.containsKey("stream") && isTrue(a.get("stream"));
        final boolean wantObs = s.evolution && a.containsKey("obsmarkers") && isTrue(a.get("obsmarkers"));
        final List<byte[]> headsF = heads;
        List<String> listkeys = new ArrayList<>();
        if (a.containsKey("listkeys")) {
            listkeys.addAll(List.of(new String(a.get("listkeys"), StandardCharsets.ISO_8859_1).split(",", -1)));
        }
        if (peer == null) {
            // the HG2 word without a bundle2= word: an empty bundle2 without parts (requested phases or bookmarks are refused)
            if (wantStream) {
                return abort("stream data requested but supported streaming clone versions were not specified", CLIENT_BUGGY);
            }
            if (wantPhases) {
                return abort("no common phases exchange method", null);
            }
            if (wantBookmarks) {
                return abort("no common bookmarks exchange method", null);
            }
            return WireResponse.of(Kind.STREAM, out -> BundleMaker.writeGetbundle(repo.layout(), List.of(), phaseLookup(s, false),
                    0, true, w -> { }, w -> { }, out, repo.environment().strictNodemap()));
        }
        final Map<String, List<String>> pc = peer;
        boolean publishing = KeyCommands.publishing(s);
        if (wantBookmarks && !peer.containsKey("bookmarks")) {
            return abort("no common bookmarks exchange method", null);
        }
        if (wantPhases && !(peer.containsKey("phases") && peer.get("phases").contains("heads"))) {
            return abort("no common phases exchange method", null);
        }
        int cgVersion = 0;
        boolean versionParam = true;
        if (wantCg) {
            List<String> theirs = peer.get("changegroup");
            if (theirs == null) {
                if (lfs) {
                    throw new BadRequest("changegroup 01 cannot carry lfs");
                }
                cgVersion = 1;
                versionParam = false;
            } else {
                TreeSet<String> common2 = new TreeSet<>();
                for (String v : theirs) {
                    if (SERVER_VERSIONS.contains(v) && (!lfs || v.equals("03"))) {
                        common2.add(v);
                    }
                }
                if (common2.isEmpty()) {
                    return abort("no common changegroup version", null);
                }
                cgVersion = Integer.parseInt(common2.last());
            }
        }
        List<byte[]> nodes = outgoing(s, heads, common);
        List<byte[]> phaseNodes = wantPhases ? outgoing(s, heads, List.of()) : List.of();
        final int cg = cgVersion;
        final boolean vp = versionParam;
        PhaseLookup lookup = phaseLookup(s, publishing);
        StreamClone.Snapshot snap = null;
        ByteArrayOutputStream lockHookOut = new BoundedOutput();
        java.util.concurrent.atomic.AtomicBoolean refusedInBody = new java.util.concurrent.atomic.AtomicBoolean(); // when prelistkeys rejects, outgoing does not run
        ByteArrayOutputStream tail = new BoundedOutput(); // output of the post hooks (listkeys, outgoing) that run while the response is written: for the SSH error channel
        if (wantStream) {
            WireResponse refused = streamRefusal(pc);
            if (refused != null) {
                return refused;
            }
            try {
                snap = snapshot(st, !publishing, req, lockHookOut);
            } catch (PreLockRejected e) {
                return abort(e.getMessage(), null).diagnosticOutput(lockHookOut::writeTo);
            } catch (Blocked e) {
                return abort("stream data requested but server does not allow this feature", CLIENT_BUGGY);
            } catch (TxnException e) {
                throw new BadRequest("repository is locked");
            }
        }
        final StreamClone.Snapshot streamSnap = snap;
        final boolean phaseroots = !publishing;
        WireResponse resp = WireResponse.of(Kind.STREAM, out -> BundleMaker.writeGetbundle(repo.layout(), nodes, lookup, cg, vp,
                w -> {
                    if (streamSnap != null) {
                        streamSnap.writeV2Part(w, phaseroots);
                    }
                },
                w -> extraParts(s, w, pc, wantBookmarks, listkeys, wantPhases, phaseNodes, lookup, req, tail, refusedInBody, wantObs, headsF), out,
                repo.environment().strictNodemap()));
        resp = outgoingHooks(req, wantCg ? nodes : List.of(), resp, true, tail, refusedInBody);
        resp.trailingDiagnostic(tail::writeTo);
        if (lockHookOut.size() > 0) {
            resp = resp.diagnosticOutput(lockHookOut::writeTo); // SSH sends it on the error channel, HTTP does not
        }
        return snap == null ? resp : resp.onClose(snap);
    }

    /** Tells whether pull bundles are enabled by {@code server.pullbundle}, true when unset. */
    private boolean pullBundleEnabled(ServerSettings st) throws RepoFormatException {
        String v = repo.config().get("server", "pullbundle");
        return v == null || io.github.search5.hg4j.internal.config.ConfigValues.parseBool("server", "pullbundle", v);
    }

    /** Tells whether the request is a full clone: the given heads are exactly all visible heads and no common node is given (null node excluded). */
    private static boolean fullClone(Served s, List<byte[]> heads, List<byte[]> common) {
        if (heads == null || !common.isEmpty()) {
            return false;
        }
        Set<String> given = new HashSet<>();
        for (byte[] h : heads) {
            given.add(Served.hex(h));
        }
        Set<String> all = new HashSet<>();
        for (byte[] h : visibleHeadNodes(s)) {
            all.add(Served.hex(h));
        }
        return given.equals(all);
    }

    /**
     * Builds a bundle2 that consists of one {@code ERROR:ABORT} part with the message and an optional advisory hint. The
     * response is marked as an error bundle so that HTTP chooses its compression without negotiation.
     */
    private static WireResponse abort(String message, String hint) {
        return WireResponse.of(Kind.STREAM, out -> {
            Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE);
            List<PartParam> ps = new ArrayList<>();
            ps.add(PartParam.mandatory("message", message));
            if (hint != null) {
                ps.add(PartParam.advisory("hint", hint));
            }
            w.writePart("ERROR:ABORT", ps, new byte[0]);
            w.finish();
            w.close();
        }).errorBundle();
    }

    /**
     * Writes the optional parts that follow the changegroup: {@code BOOKMARKS} (omitted when empty), one {@code LISTKEYS} part per
     * requested namespace, and {@code PHASE-HEADS}.
     *
     * @implNote A rejection by the {@code prelistkeys} hook is reported, as Mercurial 7.2 does, by an {@code ERROR:ABORT} part
     *     that ends the response (HTTP status 200 with a bundle2 body); {@code refusedInBody} then tells the caller to skip the
     *     {@code outgoing} hook.
     */
    private void extraParts(Served s, Bundle2Writer w, Map<String, List<String>> peer, boolean bookmarks, List<String> listkeys,
            boolean phases, List<byte[]> nodes, PhaseLookup lookup, WireRequest req, ByteArrayOutputStream tail,
            java.util.concurrent.atomic.AtomicBoolean refusedInBody, boolean obs, List<byte[]> heads) throws IOException {
        io.github.search5.hg4j.internal.hooks.HookRunner runner = io.github.search5.hg4j.internal.write.WriteSupport.runner(repo, req.hooks()).withCancel(req.cancelled());
        if (bookmarks) {
            List<PartPayloads.BookmarkEntry> entries = new ArrayList<>();
            for (Bookmarks.Entry b : s.exchangedBookmarks()) {
                entries.add(new PartPayloads.BookmarkEntry(b.node(), b.name()));
            }
            if (!entries.isEmpty()) {
                w.writePart("BOOKMARKS", List.of(), PartPayloads.encodeBookmarks(entries));
            }
        }
        if (peer.containsKey("listkeys")) {
            for (String ns : listkeys) {
                byte[] name = Served.ascii(ns);
                byte[] payload;
                try {
                    payload = PartPayloads.encodeKeys(KeyCommands.keysWithHooks(s, name, false, runner, tail));
                } catch (HookRefused e) {
                    // see the implementation note: a prelistkeys rejection ends the response with an ERROR:ABORT part
                    w.writePart("ERROR:ABORT", List.of(PartParam.mandatory("message", String.valueOf(e.getMessage()))), new byte[0]);
                    refusedInBody.set(true);
                    return;
                }
                w.writePart("LISTKEYS", List.of(PartParam.mandatory("namespace", ns)), payload);
            }
        }
        if (obs) {
            writeObsmarkers(s, w, peer, heads);
        }
        if (phases) {
            w.writePart("PHASE-HEADS", List.of(), BundleMaker.phaseHeads(repo.layout(), nodes, lookup, repo.environment().strictNodemap()));
        }
    }

    /**
     * Writes the {@code OBSMARKERS} part: the markers relevant to the changesets the client will have, in the highest
     * format version the client announced ({@code V1} over {@code V0}; unknown versions are ignored). Nothing is written when no
     * marker is relevant, or when the client announced no version this server knows.
     */
    private void writeObsmarkers(Served s, Bundle2Writer w, Map<String, List<String>> peer, List<byte[]> heads) throws IOException {
        List<String> versions = peer.get("obsmarkers");
        int version = -1;
        if (versions != null) {
            for (String v : versions) {
                if (v.equals("V1")) {
                    version = 1;
                } else if (v.equals("V0") && version < 0) {
                    version = 0;
                }
            }
        }
        if (version < 0) {
            return;
        }
        java.util.BitSet a = new java.util.BitSet();
        byte[] phases = s.st.phases();
        if (heads == null) {
            for (int r = 0; r < s.cl.count(); r++) {
                if (s.visible(r) && phases[r] < 2) {
                    a.set(r);
                }
            }
        } else {
            java.util.ArrayDeque<Integer> work = new java.util.ArrayDeque<>();
            for (byte[] h : heads) {
                int r = s.isNull(h) ? -1 : s.visibleRev(h);
                if (r >= 0 && phases[r] < 2 && !a.get(r)) {
                    a.set(r);
                    work.add(r);
                }
            }
            while (!work.isEmpty()) {
                int r = work.poll();
                for (int p : new int[] {s.cl.p1(r), s.cl.p2(r)}) {
                    if (p >= 0 && !a.get(p)) {
                        a.set(p);
                        work.add(p);
                    }
                }
            }
        }
        io.github.search5.hg4j.internal.exchange.ObsPart.write(w, repo.layout().storeDir().resolve("obsstore"), s.cl, phases, a, version);
    }

    // ---- stream ----

    /**
     * Decides, inside the same lock that fixes the file list, whether a stream clone must be refused.
     *
     * @return {@code true} to refuse: streaming is not enabled, the repository has changesets in the internal or archived phase
     *     (phase values 32 and 96), has secret changesets while {@code uncompressedallowsecret} is not set, or has obsolescence
     *     markers
     */
    private boolean streamBlocked(ServerSettings st) throws IOException {
        if (!st.uncompressed()) {
            return true;
        }
        Served fresh = new Served(repo, n -> false);
        fresh.evolution = options.push.evolutionExchange;
        boolean secret = false;
        for (int r = 0; r < fresh.cl.count(); r++) {
            int p = fresh.st.phases()[r];
            if (p == 32 || p == 96) {
                return true;
            }
            secret |= p == 2;
        }
        if (secret && !st.uncompressedAllowSecret()) {
            return true;
        }
        try {
            if (Files.size(repo.layout().storeDir().resolve("obsstore")) > 0) {
                return true;
            }
        } catch (java.nio.file.NoSuchFileException e) {
            // no obsolescence markers
        }
        return false;
    }

    /** Signals that the repository state does not allow a stream clone. */
    private static final class Blocked extends IOException {
        private static final long serialVersionUID = 1L;

        Blocked() {
            super("blocked");
        }
    }

    /** Signals that the {@code prelock} hook, run just before the repository lock, rejected the request. */
    private static final class PreLockRejected extends IOException {
        private static final long serialVersionUID = 1L;

        PreLockRejected(String message) {
            super(message);
        }
    }

    /**
     * Takes a stream-clone snapshot: waits for the repository lock, runs the {@code prelock} hook, and evaluates the block
     * decision under that lock.
     *
     * @implNote Only the store lock is taken for a stream clone, so only {@code prelock} runs (not {@code prewlock} or
     *     {@code pretxnopen}).
     * @throws PreLockRejected when {@code prelock} rejects
     * @throws Blocked when the repository state forbids a stream clone
     * @throws TxnException when the lock cannot be obtained in time or the request is cancelled
     */
    private StreamClone.Snapshot snapshot(ServerSettings st, boolean phaseroots, WireRequest req,
            ByteArrayOutputStream hookOut) throws IOException {
        io.github.search5.hg4j.internal.hooks.HookRunner runner = io.github.search5.hg4j.internal.write.WriteSupport.runner(repo, req.hooks()).withCancel(req.cancelled());
        return StreamClone.snapshot(repo.layout(), phaseroots,
                io.github.search5.hg4j.internal.txn.LockWait.of(repo, lockWait(st), req.cancelled()), () -> {
            // see the implementation note: only prelock runs for a stream clone
            io.github.search5.hg4j.internal.hooks.HookResult r = runner.run("prelock", java.util.Map.of(), null, hookOut);
            if (r.rejected()) {
                throw new PreLockRejected(String.valueOf(r.message()));
            }
        }, () -> {
            if (streamBlocked(st)) {
                throw new Blocked();
            }
        });
    }

    /** Returns a refusal bundle2 when the peer capabilities cannot receive a stream, else {@code null}. */
    private static WireResponse streamRefusal(Map<String, List<String>> peer) {
        List<String> versions = peer.get("stream");
        if (versions == null) {
            return abort("stream data requested but supported streaming clone versions were not specified", CLIENT_BUGGY);
        }
        if (!versions.contains("v2")) {
            // case matters; the reported list has no duplicates and is in byte order
            return abort("no common supported version with the client: v2; " + String.join(",", new java.util.TreeSet<>(versions)), null);
        }
        return null;
    }

    /**
     * Answers the old {@code stream_out} command with a raw stream (stream clone version 1).
     *
     * @apiNote The first line tells the client the outcome: {@code 1} when the repository does not allow streaming, {@code 2}
     *     when the lock could not be obtained (or the request was cancelled). A rejection by {@code prelock} is a {@code FAIL}
     *     with the hook output as diagnostic text.
     */
    WireResponse streamOut(Served s, WireRequest req) throws IOException {
        ServerSettings st = new ServerSettings(repo.config().toConfigSet());
        StreamClone.Snapshot snap;
        ByteArrayOutputStream lockHookOut = new BoundedOutput();
        try {
            snap = snapshot(st, false, req, lockHookOut);
        } catch (PreLockRejected e) {
            return WireResponse.fail().diagnosticOutput(lockHookOut::writeTo).failMessage(e.getMessage());
        } catch (Blocked e) {
            return WireResponse.of(Kind.RAWSTREAM, Served.ascii("1\n"));
        } catch (TxnException e) {
            return WireResponse.of(Kind.RAWSTREAM, Served.ascii("2\n"));
        }
        return WireResponse.of(Kind.RAWSTREAM, snap::writeV1).onClose(snap);
    }

    // ---- old commands ----

    /** Returns the revisions that are the given roots or their descendants, found with one forward pass because children have higher numbers. */
    private static BitSet descendants(Served s, List<byte[]> roots) {
        int n = s.cl.count();
        BitSet set = new BitSet(n);
        for (byte[] r : roots) {
            if (!s.isNull(r)) {
                set.set(s.find(r));
            }
        }
        for (int r = 0; r < n; r++) {
            int a = s.cl.p1(r);
            int b = s.cl.p2(r);
            if ((a >= 0 && set.get(a)) || (b >= 0 && set.get(b))) {
                set.set(r);
            }
        }
        return set;
    }

    /** Returns the revisions that are the given tips or their ancestors, found with one backward pass. */
    private static BitSet ancestors(Served s, List<byte[]> tips) {
        BitSet set = new BitSet(s.cl.count());
        for (byte[] t : tips) {
            if (!s.isNull(t)) {
                set.set(s.find(t));
            }
        }
        for (int r = set.length() - 1; r >= 0; r--) {
            if (set.get(r)) {
                int a = s.cl.p1(r);
                int b = s.cl.p2(r);
                if (a >= 0) {
                    set.set(a);
                }
                if (b >= 0) {
                    set.set(b);
                }
            }
        }
        return set;
    }

    /**
     * Wraps a response with the outgoing hooks, for a client that is not bundle2: when there is something to send,
     * {@code preoutgoing} may reject, and after the response is fully written {@code outgoing} runs (its result does not
     * matter).
     */
    private WireResponse outgoingHooks(WireRequest req, List<byte[]> nodes, WireResponse inner) throws IOException {
        return outgoingHooks(req, nodes, inner, false);
    }

    /**
     * Wraps a response with the outgoing hooks.
     *
     * @param bundle2 {@code true} for a {@code getbundle} whose peer receives bundle2: a {@code preoutgoing} rejection is then
     *     reported as a bundle2 with one {@code ERROR:ABORT} part (HTTP keeps a normal status and an SSH session continues).
     *     Other requests get a {@code FAIL} (SSH writes the hook output and {@code abort: <text>} to the error channel and ends
     *     the session)
     */
    private WireResponse outgoingHooks(WireRequest req, List<byte[]> nodes, WireResponse inner, boolean bundle2) throws IOException {
        return outgoingHooks(req, nodes, inner, bundle2, new BoundedOutput());
    }

    /** Same as above, collecting the output of the {@code outgoing} hook in {@code tail}. */
    private WireResponse outgoingHooks(WireRequest req, List<byte[]> nodes, WireResponse inner, boolean bundle2, ByteArrayOutputStream tail)
            throws IOException {
        return outgoingHooks(req, nodes, inner, bundle2, tail, new java.util.concurrent.atomic.AtomicBoolean());
    }

    /**
     * The full form: {@code refusedInBody} is set when a {@code prelistkeys} rejection already ended the response, in which case
     * the {@code outgoing} hook is skipped.
     *
     * @implNote The returned response owns {@code inner}: closing it closes {@code inner}, and {@code inner} is closed at once
     *     when {@code preoutgoing} rejects. With no nodes to send, {@code inner} is returned unchanged and no hook runs.
     */
    private WireResponse outgoingHooks(WireRequest req, List<byte[]> nodes, WireResponse inner, boolean bundle2, ByteArrayOutputStream tail,
            java.util.concurrent.atomic.AtomicBoolean refusedInBody) throws IOException {
        if (nodes.isEmpty()) {
            return inner;
        }
        ByteArrayOutputStream hookOut = new BoundedOutput();
        try {
            io.github.search5.hg4j.internal.hooks.SourceHooks.preoutgoing(repo, req.hooks(), "serve", hookOut, req.cancelled());
        } catch (TxnException e) {
            inner.close();
            if (bundle2) {
                // HTTP has nowhere to put the hook output; SSH sends it on the error channel (the transport writes the diagnostic)
                return abort(e.getMessage(), null).diagnosticOutput(hookOut::writeTo);
            }
            return WireResponse.fail().diagnosticOutput(hookOut::writeTo).failMessage(e.getMessage());
        }
        return WireResponse.of(inner.kind(), out -> {
            inner.writeTo(out);
            if (!refusedInBody.get()) {
                io.github.search5.hg4j.internal.hooks.SourceHooks.outgoing(repo, req.hooks(), "serve", nodes.get(0), tail, req.cancelled());
            }
        }).onClose(inner::close);
    }

    /** Builds the changegroup 01 response for the visible revisions in {@code set}; a repository with lfs cannot be sent this way. */
    private WireResponse oldChangegroup(WireRequest req, Served s, BitSet set) throws IOException {
        List<byte[]> nodes = new ArrayList<>();
        for (int r = set.nextSetBit(0); r >= 0; r = set.nextSetBit(r + 1)) {
            if (s.visible(r)) {
                nodes.add(s.cl.node(r));
            }
        }
        if (repo.requirements().contains("lfs")) {
            throw new BadRequest("changegroup 01 cannot carry lfs");
        }
        return outgoingHooks(req, nodes, WireResponse.of(Kind.STREAM,
                out -> BundleMaker.writeChangegroup01(repo.layout(), nodes, phaseLookup(s, false), out,
                            repo.environment().strictNodemap())));
    }

    /** Throws {@link BadRequest} when a non-null node is unknown to the repository. */
    private static void requireKnown(Served s, List<byte[]> nodes) {
        for (byte[] n : nodes) {
            if (!s.isNull(n) && s.find(n) < 0) {
                throw new BadRequest("unknown node");
            }
        }
    }

    /**
     * Answers the old {@code changegroup} command: all descendants of the given roots, or everything when a root is the null
     * node.
     *
     * @throws BadRequest for empty or unknown roots
     */
    WireResponse changegroup(WireRequest req, Served s, byte[] rootsArg) throws IOException {
        List<byte[]> roots = Served.nodes(rootsArg);
        if (roots.isEmpty()) {
            throw new BadRequest("empty roots");
        }
        requireKnown(s, roots);
        BitSet set;
        if (roots.stream().anyMatch(s::isNull)) {
            set = new BitSet();
            set.set(0, s.cl.count());
        } else {
            set = descendants(s, roots);
        }
        return oldChangegroup(req, s, set);
    }

    /**
     * Answers the old {@code changegroupsubset} command: ancestors of the heads that are also descendants of the bases (the
     * descendant restriction is dropped when a base is the null node).
     *
     * @throws BadRequest for empty bases or unknown nodes
     */
    WireResponse changegroupsubset(WireRequest req, Served s, byte[] basesArg, byte[] headsArg) throws IOException {
        List<byte[]> bases = Served.nodes(basesArg);
        List<byte[]> heads = Served.nodes(headsArg);
        if (bases.isEmpty()) {
            throw new BadRequest("empty bases");
        }
        requireKnown(s, bases);
        requireKnown(s, heads);
        BitSet set = ancestors(s, heads);
        if (bases.stream().noneMatch(s::isNull)) {
            set.and(descendants(s, bases));
        }
        return oldChangegroup(req, s, set);
    }

    // ---- files as they are ----

    /**
     * Builds a response that sends a file byte for byte.
     *
     * @param kind the response kind
     * @param file the file to send
     * @param uvarintLength whether the size of the file is sent first as an unsigned varint (7 bits per byte, low bits first)
     * @implNote The file is opened when the body is written and the length is the size of that open channel, so the length
     *     and the content come from the same file even when the path is replaced afterwards. Exactly that many bytes are sent,
     *     and a file that turns out shorter is an error.
     */
    static WireResponse fileResponse(Kind kind, Path file, boolean uvarintLength) {
        return WireResponse.of(kind, out -> {
            try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.READ)) {
                long length = ch.size();
                if (uvarintLength) {
                    ByteArrayOutputStream h = new ByteArrayOutputStream();
                    long v = length;
                    while (v >= 0x80) {
                        h.write((int) (v & 0x7f) | 0x80);
                        v >>>= 7;
                    }
                    h.write((int) v);
                    out.write(h.toByteArray());
                }
                java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(64 << 10);
                long sent = 0;
                while (sent < length) {
                    buf.clear().limit((int) Math.min(buf.capacity(), length - sent));
                    int n = ch.read(buf, sent);
                    if (n < 0) {
                        throw new IOException("the file is shorter than the length that was sent: " + file.getFileName());
                    }
                    out.write(buf.array(), 0, n);
                    sent += n;
                }
            }
        });
    }
}
