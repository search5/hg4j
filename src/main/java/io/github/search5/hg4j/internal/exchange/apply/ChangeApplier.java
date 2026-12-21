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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.common.DeltaCodec;
import io.github.search5.hg4j.internal.common.RepoPathRules;
import io.github.search5.hg4j.internal.exchange.BundleException;
import io.github.search5.hg4j.internal.exchange.BundleReader;
import io.github.search5.hg4j.internal.exchange.ChangegroupReader;
import io.github.search5.hg4j.internal.exchange.DeltaEntry;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.exchange.Segment;
import io.github.search5.hg4j.internal.format.ChangesetCodec;
import io.github.search5.hg4j.internal.format.ChangesetData;
import io.github.search5.hg4j.internal.format.ManifestCodec;
import io.github.search5.hg4j.internal.hooks.HookResult;
import io.github.search5.hg4j.internal.hooks.TransactionHooks;
import io.github.search5.hg4j.internal.query.Bookmarks;
import io.github.search5.hg4j.internal.query.ObjectFetch;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.revlog.NodeHash;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.store.RequirementsFile;
import io.github.search5.hg4j.internal.txn.Transaction;
import io.github.search5.hg4j.internal.txn.TxnException;
import io.github.search5.hg4j.internal.write.StoreWriter;
import io.github.search5.hg4j.internal.write.WriteSupport;
import io.github.search5.hg4j.internal.write.PhaseWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * Applies a received bundle, staged in a temporary file, to the repository in one transaction under the repository lock.
 * Changesets that already exist are skipped. The remote is not trusted: every node is recomputed (for revisions with flags 0),
 * and a missing parent, delta base or linknode cancels the whole application. Hooks run in this order:
 * {@code pretxnopen}, {@code prechangegroup}, {@code pretxnchangegroup}, {@code pretxnclose-*}, {@code pretxnclose},
 * {@code txnclose-*}, {@code txnclose}, {@code changegroup}, {@code incoming}.
 *
 * <p>The transaction is opened lazily: a pull with nothing to change opens nothing, while an unbundle that meets a changegroup
 * part opens it even when nothing is new (the same hook order as Mercurial).
 *
 * @implNote Memory use is bounded: delta data is read in chunks, large file texts go through temporary files under the
 *     repository and only small revisions are applied on the heap. Revisions that fit the small-delta limit may be processed
 *     on parallel lanes (one for the manifest, the rest for filelogs, chosen by index name); other entries run on the reading
 *     thread after all earlier work has drained. Temporary files are removed on every exit path, and on failure the
 *     transaction is rolled back so the repository is unchanged.
 */
public final class ChangeApplier {
    private static final HexFormat HEX = HexFormat.of();
    private static final int SMALL_DELTA = 8 << 20;
    /** Position (start, length) in a temporary file of changelog texts evicted from the cache, found by node. Texts of other revlogs are not stored; they are rebuilt when needed. */
    private final SpillIndex evictedTexts = new SpillIndex();
    private @Nullable Path evictedFile;
    private long evictedEnd;
    private static final byte[] ZERO = new byte[20];
    private static final int FLAG_LFS = 0x2000;
    /** Upper bound on the number of parts in one push request. */
    private static final int MAX_PUSH_PARTS = 100_000;

    final ApplyJob job;
    private final RepoLayout layout;
    private final @Nullable PushLogic pl;
    /** Hook environment supplied by the {@code pushvars} part of a push. */
    final Map<String, String> pushvarEnv = new LinkedHashMap<>();
    io.github.search5.hg4j.internal.txn.@Nullable TxnHooks txnHooks;

    // transaction state
    private @Nullable Transaction tx;
    @Nullable TransactionHooks th;
    private @Nullable StoreWriter sw;
    Ctx ctx;
    private static final System.Logger LOG = System.getLogger("io.github.search5.hg4j.exchange");

    // received in this application
    /** Changesets (in revision order) placed by the installer ({@link ApplyJob.Installer}). They read as existing but are reported as new in the result. */
    private List<byte[]> installedNodes = List.of();
    /**
     * Nodes of the changesets added by this application, in arrival order. The changelog revlog already holds the same list, so
     * its view is used instead of collecting a second copy.
     *
     * @implNote Each node would cost roughly 50 bytes of heap (a 20-byte array with its header, a list slot and padding), which is about 50 MB per million
     *     revisions (estimate from the object layout, not measured).
     */
    private List<byte[]> newNodes() {
        StoreWriter w = sw;
        return w == null ? List.of() : w.addedNodes("00changelog.i");
    }
    private @Nullable ChangesetData newChangeset;
    /** Manifests the new changesets point to; checked at the end to confirm all of them arrived. */
    private byte[] manifestRefs = new byte[20 * 64]; // 20-byte manifest node per new changeset, in the order of newNodes()
    private int manifestRefCount;
    private final List<ObjectFetch.Want> wants = new ArrayList<>();
    private boolean sawLfs;
    /** Version of the changegroup being read (versions 01 and 02 have no flags field in entries). */
    private volatile int cgVersion = 3;
    private boolean sawLargefile;
    private int ignoredBookmarkEntries;
    private final List<int[]> phaseHeads = new ArrayList<>();
    private final List<byte[]> phaseHeadNodes = new ArrayList<>();
    /** Per phase-heads entry: whether it came before the first changegroup part (the new changesets in the file are then still unknown). */
    private final List<Boolean> phaseHeadEarly = new ArrayList<>();
    private int changegroupParts;
    private int targetPhase = -1;
    private final Map<String, byte[]> textCache = new LinkedHashMap<>(16, 0.75f, true);
    /**
     * The last manifest text received, whatever its size. The next entry is usually based on it, and passing the same object lets the check look at
     * changed lines only ({@link ManifestCheck}; the checker already holds the same text, so the heap does not grow). Used from one thread only.
     */
    private byte @Nullable [] lastManifestNode;
    private byte @Nullable [] lastManifestText;
    private long textCacheBytes;
    private final ManifestCheck manifestCheck;
    /** Pull and unbundle only: remaining checks on received revisions and the ledger of file revisions the new manifests point to. Push uses {@link PushLogic} instead. */
    private final @Nullable ReceivedChecks pullChecks;
    private final @Nullable NeededFileRevs neededFiles;
    /** Pull and unbundle: changesets contained in the changelog segment of this application (new and already present; same meaning as {@code contained} in push). */
    private final java.util.BitSet pullContained = new java.util.BitSet();
    private final List<Path> spill = java.util.Collections.synchronizedList(new ArrayList<>());

    private ChangeApplier(ApplyJob job) {
        this.job = job;
        this.layout = job.repo.layout();
        PushJob push = job.push;
        this.pl = push == null ? null : new PushLogic(this, push, job);
        this.pullChecks = push == null ? new ReceivedChecks(this, job) : null;
        this.neededFiles = push == null ? new NeededFileRevs(layout.hgDir(), spill::add) : null;
        this.manifestCheck = neededFiles == null ? new ManifestCheck() : new ManifestCheck(neededFiles::add);
    }

    /**
     * Applies the job in one transaction under the repository lock.
     *
     * @param job the request: bundle file or installer, limits, hooks, phase mode
     * @return the new changesets, bookmark moves and phase changes
     * @throws IOException on a bundle or limit violation, a hook rejection, cancellation or an I/O failure; the transaction is rolled back, so the
     *     repository is unchanged
     * @implNote An {@link OutOfMemoryError} raised after the commit is reported as {@code RESOURCE} (the changes are durable but the result could not be
     *     built); before the commit it is rethrown. Temporary files and the open transaction are always released in {@code finally}.
     */
    public static ApplyResult apply(ApplyJob job) throws IOException {
        ChangeApplier a = new ChangeApplier(job);
        try {
            return a.run();
        } catch (OutOfMemoryError e) {
            if (!a.committed) {
                throw e;
            }
            throw new TxnException(HgErrorKind.RESOURCE, "the changes were applied, but not enough memory to report the result");
        } finally {
            a.cleanup();
        }
    }

    private boolean abortAnnounced;
    /** Id of the last changegroup part (its hook output belongs to that part); -1 if none. */
    private long changegroupPartId = -1;
    /** Whether changegroup application has started (a failure then prints both abort lines even if no bytes were written). */
    private boolean changegroupStarted;

    /**
     * Releases temporary files and closes the transaction, which rolls it back when it was not committed.
     *
     * @implNote Failures here are swallowed so that a failed rollback never hides the caller's original error. For a push, the "transaction abort!" line
     *     was already written by the abort callback before the {@code txnabort} hook ran; "rollback completed" is written here, after rollback and unlock.
     *     The shell pushkey hooks still run for a request that did not commit (for example a cancelled one).
     */
    private void cleanup() {
        if (neededFiles != null) {
            neededFiles.close();
        }
        for (Path p : spill) {
            try {
                Files.deleteIfExists(p);
            } catch (IOException e) {
                // temporary file cleanup is best effort
            }
        }
        Transaction t = tx;
        if (t != null) {
            // "transaction abort!" was printed by the abort callback before the txnabort hook (ensureTx); the rest is printed after rollback and unlock
            try {
                t.close();
                if (abortAnnounced && job.push != null) {
                    job.push.out.write("rollback completed\n".getBytes(StandardCharsets.UTF_8));
                    job.push.aborted = true;
                }
                if (!committed && pl != null) {
                    pl.firePostPushkeys(false); // shell pushkey hooks also run for a cancelled request
                }
            } catch (IOException e) {
                    // a failed rollback must not hide the caller's original error
            }
        }
    }

    // ------------------------------------------------------------------ state

    /** Repository state read while holding the lock. */
    static final class Ctx {
        final RepoState st;
        final Revlog cl;
        final Dag dag;
        final byte[] phases;
        final List<Bookmarks.Entry> marks;

        Ctx(RepoState st, RepoLayout layout, java.nio.charset.Charset fallback) throws IOException {
            this.st = st;
            this.cl = st.revlog();
            this.dag = new Dag(cl);
            this.phases = st.phases().clone();
            this.marks = Bookmarks.load(RepoState.bookmarksFile(layout), cl, fallback, Bookmarks.warningsOf(st.repo())).entries();
        }
    }

    /**
     * Returns whether the file starts with the {@code HG20} bundle2 magic; an unreadable file counts as not bundle2.
     */
    private static boolean isBundle2File(Path file) {
        try (java.io.InputStream in = Files.newInputStream(file)) {
            return Arrays.equals(in.readNBytes(4), "HG20".getBytes(StandardCharsets.US_ASCII));
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Kind of work of this application (hook context and {@code WRITE_COMPLETED} use the same value): {@code PULL} for local or
     * remote pull, {@code UNBUNDLE} for server receive and file unbundle. A fork fills a new repository and has none ({@code null}; no notification, no gate).
     */
    static io.github.search5.hg4j.@Nullable OperationKind operation(ApplyJob job) {
        if (job.push == null && "fork".equals(job.txnName)) {
            return null;
        }
        return job.txnName.startsWith("pull") ? io.github.search5.hg4j.OperationKind.PULL : io.github.search5.hg4j.OperationKind.UNBUNDLE;
    }

    /**
     * Opens the transaction once, on first need.
     *
     * <p>Order: build the hook runner (cancellation, application {@code preTransaction} gate for local pull and unbundle), open the transaction (takes the
     * repository lock, runs {@code pretxnopen}), set the hook environment, run the installer if any, then re-read the repository state because it must be
     * read while the lock is held, and create the {@link StoreWriter}.
     *
     * @implNote For a bundle2 push the output of {@code pretxnopen} is discarded through a {@link GatedOutput}, which is opened after the transaction is open.
     *     The abort callback is registered with {@code onAbortFirst} so that "transaction abort!" precedes the output of the {@code txnabort} hook; it prints
     *     only when the changegroup was started or the transaction already has truncation entries, so a rejection in {@code prechangegroup} prints nothing.
     *     The file-revision ledger of the final check is enabled in the store writer only for pull and unbundle.
     */
    void ensureTx() throws IOException {
        if (tx != null) {
            return;
        }
        io.github.search5.hg4j.internal.txn.TxnHooks hooks = WriteSupport.hooks(job.repo, job.hooks).withCancel(job.cancelled);
        if (job.push == null) {
            // local write command (library pull and unbundle): application preTransaction gate. A server receive already called it where the request was accepted
            hooks = hooks.forOperation(operation(job));
        }
        GatedOutput gate = null;
        if (job.push != null) {
            java.io.OutputStream target = job.push.out;
            if (job.push.bundle2 && !job.push.outputToChannel) {
                gate = new GatedOutput(target); // the output part of a bundle2 reply never receives pretxnopen output
                target = gate;
            }
            hooks = new io.github.search5.hg4j.internal.txn.TxnHooks(hooks.runner(), hooks.common(), target, hooks.preTransaction(),
                    hooks.cancelled());
        }
        txnHooks = hooks;
        // if the name already carries the source URL (pull + newline + URL), do not write the same line twice into the description file
        List<String> extraDesc = job.undoLines.stream().filter(l -> !job.txnName.contains(l)).toList();
        Transaction t = Transaction.open(layout, job.txnName, extraDesc, job.lockWaitMillis, hooks);
        if (gate != null) {
            gate.open();
        }
        tx = t;
        t.onCommittedLocked(c -> io.github.search5.hg4j.internal.query.BranchCache.refresh(job.repo));
        th = t.hooks();
        TransactionHooks h = th;
        if (h != null) {
            if (job.push == null && job.phaseMode == ApplyJob.PhaseMode.FILE
                    && (job.installsBundle2 || job.bundleFile != null && isBundle2File(job.bundleFile))) {
                h.putCommon("HG_BUNDLE2", "1"); // library unbundle: HG_BUNDLE2 is set for bundle2 files
            }
            h.putCommon("HG_SOURCE", job.hookSource);
            if (job.hookUrl != null) {
                h.putCommon("HG_URL", job.hookUrl);
            }
            if (job.push != null) {
                if (job.push.bundle2) {
                    h.putCommon("HG_BUNDLE2", "1");
                }
                pushvarEnv.forEach(h::putCommon);
            }
        }
        if (job.push != null) {
            // "transaction abort!" (before txnabort hook output) and "rollback completed" (after, cleanup) are printed only when the truncate list has entries or a changegroup was started.
            // A rejection in prechangegroup has neither entry, so neither line appears. An abort while closing (pretxnclose rejection) takes the same path.
            t.onAbortFirst(tt -> {
                if (changegroupStarted || tt.hasTruncationEntries()) {
                    abortAnnounced = true;
                    job.push.outputPart.accept(-1); // the cancellation notice goes outside the part
                    job.push.out.write("transaction abort!\n".getBytes(StandardCharsets.UTF_8));
                }
            });
        }
        ApplyJob.Installer installer = job.installer;
        if (installer != null) {
            installedNodes = installer.install(t);
        }
        job.repo.invalidateState();
        ctx = new Ctx(RepoState.of(job.repo), layout, Bookmarks.fallbackOf(job.repo)); // re-read after the lock is held
        sw = new StoreWriter(t, job.repo.environment().strictNodemap());
        if (neededFiles != null) {
            sw.rememberFileRevisions(); // keeps the final file-revision check from re-reading the revlogs it removed
        }
        sw.setLevels(io.github.search5.hg4j.internal.write.CompressionLevels.read(job.repo.config()::get));
        if (installer != null && !installedNodes.isEmpty()) {
            noteInstalledObjects();
        }
    }

    /**
     * Records the objects referenced by revisions placed by the received stream (all of them, since the repository was empty) in the same
     * list as an ordinary receive. The rest follows the changegroup path: one {@link #fetchObjects} before closing; objects not obtained go to the result list.
     */
    private void noteInstalledObjects() throws IOException {
        for (ObjectFetch.Want w : ObjectFetch.scan(RepoState.of(job.repo), null)) {
            wants.add(w);
            if (w.largefile()) {
                sawLargefile = true;
            } else {
                sawLfs = true;
            }
        }
    }

    /**
     * Throws {@code CANCELLED} when the job's cancellation supplier says so; polled per part and per delta entry.
     */
    private void checkCancelled() throws IOException {
        if (job.cancelled.getAsBoolean()) {
            throw new TxnException(HgErrorKind.CANCELLED, "cancelled");
        }
    }

    /**
     * Creates the error for a malformed or inconsistent bundle ({@code BAD_BUNDLE}).
     */
    private static TxnException bad(String message) {
        return new TxnException(HgErrorKind.BAD_BUNDLE, message);
    }

    // ------------------------------------------------------------------ execution

    /**
     * Reads the staged bundle and applies it, then runs the finishing phase.
     *
     * <p>A bundle1 file is one changegroup. A bundle2 file is processed part by part; for a push, parts that need the changegroup's hooks ({@code bookmarks},
     * {@code pushkey}) first flush {@code pretxnchangegroup} for the changegroup received so far.
     *
     * @implNote Cancellation is checked before each part. A push request is limited to 100,000 parts ({@code MAX_PUSH_PARTS}) and must carry a
     *     {@code replycaps} part. The end marker is verified only after all parts were consumed, and nothing is committed before that (the commit happens in
     *     {@link #finish}), so a truncated bundle changes nothing.
     */
    private ApplyResult run() throws IOException {
        if (job.installer != null) {
            ensureTx();
        }
        Path file = job.bundleFile;
        if (file != null) {
            try (InputStream in = Files.newInputStream(file)) {
                BundleReader r = BundleReader.open(in, job.limits);
                if (r.kind() == BundleReader.Kind.BUNDLE1) {
                    startChangegroup();
                    if (pl != null) {
                        pl.beginChangegroup();
                    }
                    ingest(r.bundle1Body(), 1);
                    if (pl != null) {
                        job.push.bundle1Result = pl.endChangegroup();
                    }
                } else {
                    Part p;
                    int parts = 0;
                    while ((p = r.nextPart()) != null) {
                        checkCancelled();
                        if (pl != null && ++parts > MAX_PUSH_PARTS) {
                            throw new PushRejection(PushRejection.Type.ABORT, "too many bundle2 parts");
                        }
                        if (pl != null && (p.kind().equals("bookmarks") || p.kind().equals("pushkey"))) {
                            job.push.outputPart.accept(changegroupPartId);
                            flushChangegroup(true); // pretxnchangegroup runs after the changegroup part and before the next part's prepushkey (more changegroup parts may follow)
                        }
                        if (pl != null) {
                            job.push.partOrder.add(p.id());
                            job.push.outputPart.accept(p.id());
                            if (p.kind().equals("changegroup")) {
                                changegroupPartId = p.id();
                            }
                        }
                        try {
                            if (pl == null || !pl.handlePart(p)) {
                                handlePart(p);
                            }
                        } finally {
                            if (pl != null) {
                                job.push.outputPart.accept(-1); // rollback output goes outside the part
                            }
                        }
                    }
                    if (pl != null && !job.push.sawReplycaps) {
                        throw new PushRejection(PushRejection.Type.ABORT, "bundle2 request without replycaps");
                    }
                }
                r.verifyEnd();
            }
        }
        return finish();
    }

    /**
     * Handles one bundle2 part of a pull or unbundle (the push logic handles its own parts first and falls back here).
     *
     * @implNote {@code changegroup}: {@code treemanifest} is refused; {@code targetphase} must be an integer not above 2 (a negative value is ignored, and a
     *     push ignores the value, so any integer is accepted there); {@code nbchanges} must be an integer. The hooks of the previous changegroup part run
     *     before the next part starts. {@code phase-heads}: the payload must be a multiple of 24 bytes and each phase 0, 1 or 2; unknown nodes are judged later in
     *     {@code plan}. {@code bookmarks}: only the form is checked and entries are counted, nothing changes. A mandatory {@code obsmarkers} part is refused
     *     ({@code UNSUPPORTED_OPTION}, with the text Mercurial 7.2 gives in its default configuration: creating obsolete markers is
     *     not enabled on this repo, observed for {@code hg unbundle}); an advisory one is dropped. {@code error:abort} from the peer becomes a {@code REMOTE_ABORT} bundle error. Any other
     *     part kind is a format error.
     */
    private void handlePart(Part p) throws IOException {
        switch (p.kind()) {
            case "changegroup" -> {
                changegroupParts++;
                if (p.param("treemanifest") != null) {
                    throw bad("treemanifest is not supported");
                }
                byte[] v = p.param("version");
                int version = ChangegroupReader.parseVersion(v == null ? "01" : new String(v, StandardCharsets.ISO_8859_1));
                byte[] tp = p.param("targetphase");
                if (tp != null) {
                    // Mercurial 7.2: a non-integer or a value above 2 (secret) is rejected; a negative value is accepted and ignored
                    java.math.BigInteger t = io.github.search5.hg4j.internal.common.PyInt.parse(tp);
                    // push ignores targetphase, so large numbers are accepted (observed Mercurial 7.2 push)
                    if (t == null || pl == null && t.compareTo(java.math.BigInteger.TWO) > 0) {
                        throw bad("bad targetphase");
                    }
                    targetPhase = t.signum() < 0 ? -1 : t.intValue();
                }
                byte[] nb = p.param("nbchanges");
                if (nb != null && io.github.search5.hg4j.internal.common.PyInt.parse(nb) == null) {
                    throw bad("bad nbchanges");
                }
                // Mercurial 7.2: prechangegroup and pretxnchangegroup run for every changegroup part. The hooks of the previous part run first
                flushChangegroup(true);
                startChangegroup();
                if (pl != null) {
                    pl.beginChangegroup();
                }
                ingest(p.payload(), version);
                if (pl != null) {
                    int ret = pl.endChangegroup();
                    job.push.replies.add(new PushJob.Reply("reply:changegroup", false, p.id(), String.valueOf(ret)));
                }
            }
            case "phase-heads" -> {
                byte[] b = p.payloadBytes();
                if (b.length % 24 != 0) {
                    throw bad("bad phase-heads stream");
                }
                ByteBuffer bb = ByteBuffer.wrap(b);
                while (bb.hasRemaining()) {
                    int ph = bb.getInt();
                    byte[] node = new byte[20];
                    bb.get(node);
                    if (ph < 0 || ph > 2) {
                throw bad("bad phase-heads phase"); // Mercurial 7.2: a phase outside 0, 1, 2 is rejected
                    }
                    phaseHeads.add(new int[] {ph});
                    phaseHeadNodes.add(node);
                    phaseHeadEarly.add(changegroupParts == 0);
                }
            }
            case "bookmarks" -> {
                // only the format is checked; nothing is changed
                InputStream in = p.payload();
                while (true) {
                    byte[] node = in.readNBytes(20);
                    if (node.length == 0) {
                        break;
                    }
                    byte[] len = in.readNBytes(2);
                    if (node.length < 20 || len.length < 2) {
                        throw bad("bad bookmark stream");
                    }
                    int n = ((len[0] & 0xff) << 8) | (len[1] & 0xff);
                    byte[] name = in.readNBytes(n);
                    if (name.length < n) {
                        throw bad("bad bookmark stream");
                    }
                    ignoredBookmarkEntries++;
                }
            }
            case "obsmarkers" -> {
                if (job.evolutionExchange) {
                    if (obs == null) {
                        obs = new ObsIntake(this, job);
                    }
                    obs.part(p);
                } else if (p.mandatory()) {
                    throw new TxnException(HgErrorKind.UNSUPPORTED_OPTION, "creating obsolete markers is not enabled on this repo");
                }
            }
            case "listkeys" -> {
                // Mercurial 7.2: a missing namespace argument or a key line not shaped 'key TAB value' is rejected; anything else is read and dropped
                if (p.param("namespace") == null) {
                    throw bad("listkeys without a namespace");
                }
                io.github.search5.hg4j.internal.exchange.PartPayloads.decodeKeys(p.payloadBytes());
            }
            case "output" -> io.github.search5.hg4j.internal.remote.RemoteLines.relay(p.payload(), job.output);
            case "hgtagsfnodes", "cache:rev-branch-cache", "replycaps", "pushvars" -> {
                // read and dropped (the reader skips the remaining payload)
            }
            case "error:abort" -> {
                byte[] m = p.param("message");
                throw new BundleException(BundleException.Reason.REMOTE_ABORT,
                        m == null ? "" : new String(m, StandardCharsets.ISO_8859_1));
            }
            default -> throw bad("unexpected bundle part " + p.kind()); // stream2, remote-changegroup, pushkey, check:*, reply:*
        }
    }

    private @Nullable ObsIntake obs;

    /** What the application's policy callbacks may see of this request. */
    private io.github.search5.hg4j.server.RequestContext requestContext() {
        return new io.github.search5.hg4j.server.RequestContext() {
            private io.github.search5.hg4j.internal.hooks.RepositoryViews.@Nullable View view;

            @Override
            public io.github.search5.hg4j.api.Hg repository() {
                if (txnHooks == null) {
                    throw new IllegalStateException("the repository view is not available");
                }
                if (view == null) {
                    view = txnHooks.runner().view(true);
                }
                return view.hg();
            }

            @Override
            public @Nullable String remoteUser() {
                return job.remoteUser;
            }
        };
    }

    /** The open transaction (opened by {@link #ensureTx}). */
    Transaction transaction() {
        return java.util.Objects.requireNonNull(tx);
    }

    /** The refusal of a received marker or of the application's policy: {@code error:abort} for a push, a bundle error otherwise. */
    TxnException obsRefusal(String message) {
        return obsRefusal(message, false);
    }

    /** Like {@link #obsRefusal(String)}; a refusal over a limit is a {@code LIMIT_EXCEEDED} error for a library call. */
    TxnException obsRefusal(String message, boolean limit) {
        if (pl != null) {
            if (message.getBytes(StandardCharsets.UTF_8).length > 255) {
                // a bundle2 parameter carries at most 255 bytes, so the whole text goes out as a line of output as well; every
                // refusal of the marker intake, the application's policy and the publish check passes here
                try {
                    obsLine(message + "\n");
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
            return new PushRejection(PushRejection.Type.ABORT, message);
        }
        return limit ? new TxnException(HgErrorKind.LIMIT_EXCEEDED, message) : bad(message);
    }

    /** Revision of a node among the existing and the received changesets, or -1. */
    int revOf(byte[] node) {
        return node.length == 20 ? ctx.dag.find(node) : -1;
    }

    /** Phase number (0 public, 1 draft, 2 secret, 32 archived, 96 internal) of a revision as the request stands now. */
    int phaseOf(int rev) {
        if (pl != null) {
            return pl.phases()[rev];
        }
        if (rev < ctx.dag.oldCount()) {
            return ctx.phases[rev];
        }
        var remote = job.remote;
        return remote != null && remote.publishing() ? 0 : 1;
    }

    /** After one {@code obsmarkers} part: hook variable, the reply part and the lines the client sees. */
    void obsPartDone(Part p, long added, long servedObsoleted, long totalNew) throws IOException {
        if (th != null && totalNew > 0) {
            th.putCommon("HG_NEW_OBSMARKERS", Long.toString(totalNew));
        }
        if (pl != null) {
            job.push.replies.add(new PushJob.Reply("reply:obsmarkers", true, p.id(), String.valueOf(added)));
        }
        if (added > 0) {
            obsLine(added + " new obsolescence markers\n");
        }
        if (servedObsoleted > 0) {
            obsLine("obsoleted " + servedObsoleted + " changesets\n");
        }
    }

    private void obsLine(String line) throws IOException {
        if (job.push != null) {
            note(line);
        } else {
            job.output.accept(line.substring(0, line.length() - 1));
        }
    }

    private boolean preChangegroupFired;
    private boolean javaPreFired;
    private boolean committed;

    /**
     * A request that changes things without a changegroup (phases only, bookmarks only) still calls the application's {@code preChangegroup} hook once before
     * applying (the gate for read-only connections). The shell {@code prechangegroup} runs only at a changegroup part.
     */
    void firePreChangegroupJavaOnly() throws IOException {
        if (preChangegroupFired || javaPreFired || txnHooks == null) {
            return;
        }
        javaPreFired = true;
        HookResult r;
        try (var view = txnHooks.runner().view(false)) {
            io.github.search5.hg4j.hooks.HookContext c = PushLogic.changegroupContext("prechangegroup", Map.of(), List.of(), List.of(), view::hg);
            r = txnHooks.runner().runJavaPoint(io.github.search5.hg4j.hooks.HookPoint.PRE_CHANGEGROUP, c);
        }
        if (r.rejected()) {
            throw new io.github.search5.hg4j.internal.txn.HookRejection(r.abortText() == null ? "prechangegroup hook failed" : r.abortText(), r.cause());
        }
    }

    /** Once per changegroup part (or bundle1 changegroup): the shell {@code prechangegroup} every time, the application's Java hook once per request. */
    private void startChangegroup() throws IOException {
        boolean first = !preChangegroupFired;
        preChangegroupFired = true;
        ensureTx();
        fire("prechangegroup", Map.of(), first);
        changegroupStarted = true; // a hook rejection does not print two lines
    }

    /** Application hooks of library pull and unbundle also receive the changegroup context; the value gets the request's source added. */
    private Map<String, String> javaEnv(Map<String, String> env) {
        if (job.push != null) {
            return env;
        }
        Map<String, String> all = new LinkedHashMap<>(env);
        all.put("HG_SOURCE", job.hookSource);
        if (job.hookUrl != null) {
            all.put("HG_URL", job.hookUrl);
        }
        return all;
    }

    private void fire(String type, Map<String, String> env) throws IOException {
        fire(type, env, true);
    }

    /**
     * Runs the shell hook and, when allowed, the application hook of one hook type inside the open transaction.
     *
     * @param javaAllowed {@code false} to skip the application hook; it is also skipped for {@code prechangegroup} once the Java-only call already ran
     * @throws io.github.search5.hg4j.internal.txn.HookRejection if a hook rejects; the transaction is then rolled back
     */
    private void fire(String type, Map<String, String> env, boolean javaAllowed) throws IOException {
        TransactionHooks h = th;
        if (h == null) {
            return;
        }
        HookResult r;
        try (var view = txnHooks.runner().view(false)) {
            r = h.fire(type, env, PushLogic.changegroupContext(type, javaEnv(env), List.of(), List.of(), view::hg),
                    javaAllowed && !(javaPreFired && type.equals("prechangegroup")));
        }
        if (r.rejected()) {
            throw new io.github.search5.hg4j.internal.txn.HookRejection(r.abortText() == null ? type + " hook failed" : r.abortText(), r.cause());
        }
    }

    // ------------------------------------------------------------------ changegroup

    enum Kind { CHANGELOG, MANIFEST, FILE }

    /** Number of lanes processed in parallel (0 means sequential): one for the manifest, the rest for filelogs. */
    private int laneCountFor() {
        if (job.push != null || job.ingestLanes == 0) {
            return 0;
        }
        int n = job.ingestLanes;
        if (n < 0) {
            int cores = Runtime.getRuntime().availableProcessors();
            n = cores <= 2 ? 0 : 1 + Math.min(3, cores - 2);
        }
        return n >= 2 ? n : 0;
    }

    /** Lane owned by a filelog index name (written by the reading thread only): the same revlog always maps to the same lane. */
    private final Map<String, Integer> fileLanes = new java.util.HashMap<>();

    /**
     * Reads one changegroup and stores its revisions through the {@link StoreWriter}.
     *
     * <p>Entries arrive as changelog, manifest, then file groups. With lanes enabled, small manifest and filelog entries are read ahead and processed on worker
     * threads; changelog entries and anything that is not {@linkplain #laneable laneable} run on this thread after earlier lane work has drained.
     *
     * @param cg the unframed changegroup bytes
     * @param version the changegroup version, 1 to 3
     * @implNote Error precedence equals sequential processing: on failure the lanes are drained first so the failure with the lowest sequence wins. The
     *     lane budget is 24 MiB of queued data. A file group that contained no entry is rejected for a push; the kept base text of a large file is dropped
     *     when the group ends so that no temporary file stays under {@code .hg} while hooks run.
     */
    private void ingest(InputStream cg, int version) throws IOException {
        cgVersion = version;
        final StoreWriter writer = sw;
        final Ctx c = ctx;
        int[] fileEntries = new int[1];
        boolean[] inFile = new boolean[1];
        int laneCount = laneCountFor();
        final IngestLanes lanes = laneCount == 0 ? null : new IngestLanes(laneCount, 24 << 20);
        if (lanes != null) {
            writer.orderListsByEntry(true);
        }
        try {
            new ChangegroupReader(cg, version, job.limits).read(new ChangegroupReader.Visitor() {
                private Kind kind = Kind.CHANGELOG;
                private String index = "00changelog.i";
                private byte[] filePath = new byte[0];
                private long seq;

                @Override
                public void segment(Segment s) throws IOException {
                    switch (s.kind()) {
                        case CHANGELOG -> {
                            kind = Kind.CHANGELOG;
                            index = "00changelog.i";
                            note("adding changesets\n");
                        }
                        case MANIFEST -> {
                            kind = Kind.MANIFEST;
                            index = "00manifest.i";
                            note("adding manifests\n");
                        }
                        case FILE -> {
                            if (pl != null) {
                                pl.fileGroups++;
                                if (inFile[0] && fileEntries[0] == 0) {
                                    throw bad("received file revlog group is empty");
                                }
                            }
                            inFile[0] = true;
                            fileEntries[0] = 0;
                            kind = Kind.FILE;
                            filePath = s.name();
                            if (!RepoPathRules.isValidPath(filePath)) {
                                throw bad("data/" + io.github.search5.hg4j.internal.common.TextDecoding.decode(filePath, java.nio.charset.StandardCharsets.ISO_8859_1) + ": invalid file name in changegroup");
                            }
                            index = StoreWriter.fileIndex(filePath);
                            if (filePath.length >= 6 && new String(filePath, 0, 6, StandardCharsets.ISO_8859_1).equals(".hglf/")) {
                                sawLargefile = true;
                            }
                        }
                        default -> throw new IllegalStateException();
                    }
                }

                @Override
                public void files() throws IOException {
                    note("adding file changes\n");
                }

                @Override
                public void delta(DeltaEntry e) throws IOException {
                    checkCancelled();
                    if (kind == Kind.FILE) {
                        fileEntries[0]++;
                    }
                    long order = seq++;
                    if (lanes != null && kind != Kind.CHANGELOG && laneable(kind, filePath, e)) {
                        submitToLane(lanes, kind, index, filePath, e, order);
                        return;
                    }
                    if (lanes != null) {
                        lanes.drain(); // entries processed in order wait until earlier submitted work is done
                    }
                    writer.setEntryOrder(order);
                    addEntry(writer, c, kind, index, filePath, e, false);
                }
            });
            if (lanes != null) {
                lanes.drain();
            }
            io.github.search5.hg4j.internal.query.HeapInjection.point("exchange.apply");
        } catch (Throwable t) {
            if (lanes != null) {
                try {
                    lanes.drain(); // a failure from an earlier position on a lane is the error that would have occurred first
                } catch (Throwable first) {
                    throw first;
                }
            }
            throw t;
        } finally {
            if (lanes != null) {
                lanes.close();
                writer.orderListsByEntry(false);
            }
            dropLastLarge(); // at the end of the group, delete the kept base-text file (no temporary file stays in .hg while hooks run)
        }
        if (job.push != null && inFile[0] && fileEntries[0] == 0) {
            throw bad("received file revlog group is empty");
        }
    }

    /**
     * Whether the entry may be processed in parallel: its data is small enough to read ahead, and it is not an externally stored flag or a largefile,
     * which leave work outside the received revision. Everything else is handled on this thread, in order, after all earlier work has finished.
     */
    private boolean laneable(Kind kind, byte[] filePath, DeltaEntry e) {
        long len = e.dataLength();
        if (len > SMALL_DELTA || len > job.limits.maxMemoryTotal()) {
            return false;
        }
        if (kind == Kind.MANIFEST) {
            return true;
        }
        return e.flags() == 0 && !(filePath.length >= 6 && new String(filePath, 0, 6, StandardCharsets.ISO_8859_1).equals(".hglf/"));
    }

    /** Queues the entry with its data already read: the manifest goes to lane 0, a filelog to one of the remaining lanes chosen by its index name. */
    private void submitToLane(IngestLanes lanes, Kind kind, String index, byte[] filePath, DeltaEntry e, long order)
            throws IOException {
        byte[] data = null;
        IOException readError = null;
        try {
            data = e.data().readAllBytes();
        } catch (IOException ex) {
            readError = ex;
        }
        final IOException failedRead = readError;
        final InputStream replay = failedRead != null ? new InputStream() {
            @Override
            public int read() throws IOException {
                throw failedRead;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                throw failedRead;
            }
        } : new java.io.ByteArrayInputStream(data);
        final DeltaEntry copy = e.withData(replay);
        int lane;
        if (kind == Kind.MANIFEST) {
            lane = 0;
        } else {
            Integer known = fileLanes.get(index);
            if (known == null) {
                known = fileLanes.size() % (lanes.laneCount() - 1) + 1; // new indexes are spread over the lanes round robin
                fileLanes.put(index, known);
            }
            lane = known;
        }
        final StoreWriter writer = sw;
        final Ctx c = ctx;
        lanes.submit(lane, order, (data == null ? 0 : data.length) + 512, () -> {
            writer.setEntryOrder(order);
            addEntry(writer, c, kind, index, filePath, copy, true);
        });
        if (failedRead != null) {
            throw failedRead; // the stream being read is broken: read no further (an earlier error on a lane comes out first)
        }
    }

    /** Notice lines of a push that the client can see. */
    private void note(String line) throws IOException {
        if (job.push != null) {
            job.push.out.write(line.getBytes(StandardCharsets.UTF_8));
        }
    }

    private String shortName(Kind kind, String index) {
        return kind == Kind.FILE ? index.substring(5, index.length() - 2) : index.substring(0, index.length() - 2);
    }

    /**
     * Validates and stores one received delta entry, or skips it when the node already exists.
     *
     * <p>Checks, in order: existing node (skip, but record it as contained), parents known, linknode belongs to this request, size limits, delta applies, node
     * hash matches (flags 0 and content verification on), content shape for the kind (changeset, manifest, LFS pointer, flags). The revision is then
     * appended and the bookkeeping for phases, objects and the text cache is updated.
     *
     * @param lane {@code true} when called on a lane thread (no text cache sharing for filelogs)
     * @throws TxnException with {@code BAD_BUNDLE} for any violation, or {@code LIMIT_EXCEEDED} when a delta or a base exceeds the memory total
     * @implNote A delta larger than 8 MiB ({@code SMALL_DELTA}), or based on a text larger than that, takes the file-based path {@link #addLarge}, so a large
     *     revision never has to be on the heap. A censored revision is detected from the stored-text metadata; it restores the censored flag and skips the node
     *     check, as versions 01 and 02 carry no flags field.
     */
    private void addEntry(StoreWriter writer, Ctx c, Kind kind, String index, byte[] filePath, DeltaEntry e, boolean lane)
            throws IOException {
        byte[] node = e.node();
        byte[] p1 = e.p1();
        byte[] p2 = e.p2();
        byte[] baseNode = e.base();
        byte[] link = e.linknode();
        int existing = writer.find(index, node);
        if (existing >= 0) {
            if (pl != null && kind == Kind.CHANGELOG) {
                if (ctx.phases[existing] >= 2 && !pl.proven.get(existing)) {
                    proveSecret(e, existing); // a secret changeset counts as contained only once its content is proven
                } else {
                    drain(e.data());
                }
                pl.contained.set(existing);
                pl.invalidatePhases();
                return;
            }
            if (kind == Kind.CHANGELOG) {
                pullContained.set(existing); // an existing changeset sent again is still contained in this request
            }
            drain(e.data()); // an existing node is skipped
            return;
        }
        int r1 = parentRev(writer, kind, index, p1);
        int r2 = parentRev(writer, kind, index, p2);
        int linkrev;
        if (kind == Kind.CHANGELOG) {
            linkrev = writer.count(index);
        } else {
            linkrev = writer.find("00changelog.i", link);
            if (linkrev < 0 || (pl != null ? !pl.contained.get(linkrev) : !pullContained.get(linkrev))) {
                throw bad(shortName(kind, index) + "@" + HEX.formatHex(node) + ": unknown linknode");
            }
        }
        int flags = e.flags();
        final int receivedFlags = flags;
        long len = e.dataLength();
        // a standin is shape-checked from its text whatever its size
        boolean standin = kind == Kind.FILE && pl != null && io.github.search5.hg4j.internal.lfs.Standin.isStandinPath(filePath)
                && pl.largefilesEnabled();
        boolean large = len > SMALL_DELTA && !standin;
        // For versions without a flags field (01, 02), a censored revision is one small chunk that puts the whole text on an empty base. The base need not be read however large it is, so take the small path
        boolean censoredWhole = false;
        if (!large && !standin && kind == Kind.FILE && flags == 0 && cgVersion < 3 && len >= HUNK_HEADER && len <= (4 << 10)) {
            byte[] peeked = e.data().readAllBytes();
            e = e.withData(new java.io.ByteArrayInputStream(peeked));
            censoredWhole = wholeTextInsertion(peeked)
                    && ReceivedChecks.hasCensoredMeta(Arrays.copyOfRange(peeked, HUNK_HEADER, peeked.length), peeked.length - HUNK_HEADER);
        }
        if (!large && !standin && !censoredWhole && kind == Kind.FILE && flags == 0 && !isZero(baseNode)
                && (lane || !textCache.containsKey(cacheKey(false, baseNode)))) {
            large = writer.fullLength(index, baseNode) > SMALL_DELTA; // a large base takes the path that keeps it off the heap
        }
        if (kind == Kind.FILE && large && flags == 0) {
            addLarge(writer, index, filePath, e, node, p1, p2, baseNode, r1, r2, linkrev);
            if (pl != null) {
                pl.noteReceivedFile(filePath, node);
                pl.fileChanges++;
            }
            return;
        }
        if (len > job.limits.maxMemoryTotal()) {
            throw new TxnException(HgErrorKind.LIMIT_EXCEEDED, "a revision delta is too large to hold in memory");
        }
        byte[] delta = e.data().readAllBytes();
        if (censoredWhole && !isZero(baseNode) && writer.find(index, baseNode) < 0) {
            throw bad(shortName(kind, index) + "@" + HEX.formatHex(baseNode) + ": unknown delta base");
        }
        byte[] base = isZero(baseNode) || censoredWhole ? new byte[0] : baseText(writer, kind, index, baseNode, lane && kind == Kind.FILE);
        boolean emptyBased = false;
        if (kind == Kind.FILE && !isZero(baseNode) && ReceivedChecks.hasCensoredMeta(base, base.length)) {
            // A version-01 bundle made by Mercurial sends a revision after a censored revision as one chunk (0, 0, length) that puts the whole text on an empty base. It is
            // accepted when the base is a censored revision whose flag was just restored in this same group and the text matches the node (Mercurial applies this chunk to the censored text and stores a broken text; this library does not follow that).
            // A censored revision that already existed in the repository as the base is rejected
            if (!(cgVersion < 3 && flags == 0 && groupCensored.contains(cacheKey(false, baseNode))
                    && wholeTextInsertion(delta) && Arrays.equals(NodeHash.of(p1, p2, Arrays.copyOfRange(delta, HUNK_HEADER, delta.length)), node))) {
                // an out-of-range delta is the same rejection, so check before applying
                throw bad(censoredBase(filePath, baseNode, base.length, delta, delta.length));
            }
            emptyBased = true;
        }
        byte[] text;
        try {
            if (!emptyBased && kind == Kind.FILE && flags == 0 && cgVersion < 3 && wholeTextInsertion(delta)
                    && ReceivedChecks.hasCensoredMeta(Arrays.copyOfRange(delta, HUNK_HEADER, delta.length), delta.length - HUNK_HEADER)) {
                emptyBased = true; // a censored revision is sent as (0, 0, length): do not prepend the base text before storing
            }
            text = emptyBased ? Arrays.copyOfRange(delta, HUNK_HEADER, delta.length) : DeltaCodec.apply(base, delta);
        } catch (IOException ex) {
            throw bad(shortName(kind, index) + "@" + HEX.formatHex(node) + ": bad delta");
        }
        boolean derivedCensor = false;
        if (kind == Kind.FILE && flags == 0 && cgVersion < 3 && ReceivedChecks.hasCensoredMeta(text, text.length)) {
            if (!isZero(p1) || !isZero(p2)) {
                groupCensored.add(cacheKey(false, node)); // only a parentless censored revision counts as a base for rejecting later deltas (as observed in Mercurial)
            }
            flags = ReceivedChecks.FLAG_CENSORED; // versions without a flags field restore the mark from the censored stored-text metadata and skip the node check
            derivedCensor = true;
        }
        if (flags == 0 && verifyContent() && !Arrays.equals(NodeHash.of(p1, p2, text), node)) {
            throw bad(shortName(kind, index) + "@" + HEX.formatHex(node) + ": integrity check failed");
        }
        switch (kind) {
            case CHANGELOG -> {
                try {
                    ChangesetData d = ChangesetCodec.parse(text);
                    addManifestRef(d.manifest());
                    newChangeset = d;
                } catch (IOException | RuntimeException ex) {
                    throw bad("00changelog@" + HEX.formatHex(node) + ": malformed changeset");
                }
            }
            case MANIFEST -> checkManifest(text, node, base, delta);
            default -> { }
        }
        if (pl != null) {
            pl.checkReceived(kind, filePath, node, p1, p2, flags, text);
        } else if (!derivedCensor) {
            ReceivedChecks.checkPulledFlags(kind, receivedFlags, text); // pull and unbundle also filter flags
            ReceivedChecks pc = pullChecks;
            if (pc != null) {
                pc.checkPulledRevision(kind, filePath, node, p1, p2, receivedFlags, text); // LFS pointer shape
            }
        }
        writer.addReceived(index, node, text, r1, r2, linkrev, flags, isZero(baseNode) || emptyBased ? null : baseNode, emptyBased ? null : delta);
        if (kind == Kind.CHANGELOG) {
            c.dag.attach(writer);
            int rev = c.dag.add(node, r1, r2);
            if (rev != linkrev) {
                throw new IllegalStateException("changelog revision numbering");
            }
            if (pl == null) {
                pullContained.set(rev);
            }
            if (pl != null) {
                pl.contained.set(rev);
                pl.changesets++;
                ChangesetData nc = newChangeset;
                if (nc != null) {
                    pl.noteNewChangeset(rev, nc);
                }
                pl.invalidatePhases();
            }
        } else if (kind == Kind.FILE) {
            noteObject(filePath, text, flags, link);
            if (pl != null) {
                pl.fileChanges++;
            }
        }
        if (!(lane && kind == Kind.FILE)) {
            remember(kind == Kind.CHANGELOG, node, text); // the text of a filelog processed in parallel is remembered by the revlog
        }
        if (kind == Kind.MANIFEST) {
            lastManifestNode = node.clone();
            lastManifestText = text;
        }
    }

    /**
     * If a new file revision is an LFS pointer or a largefile standin, records the object it points to.
     *
     * @implNote A malformed LFS pointer does not fail the application here: it is recorded as an object without an id, so a later fetch reports it.
     *     Whether the pointer shape is accepted at receive time is decided by {@code ReceivedChecks}, not here.
     */
    private void noteObject(byte[] path, byte[] text, int flags, byte[] changeset) {
        if ((flags & FLAG_LFS) != 0) {
            sawLfs = true;
            String oid = null;
            long size = -1;
            try {
                io.github.search5.hg4j.internal.lfs.LfsPointer p = io.github.search5.hg4j.internal.lfs.LfsPointer.parse(text);
                oid = p.oid();
                size = p.size();
            } catch (io.github.search5.hg4j.internal.lfs.PointerFormatException e) {
                // a malformed pointer is reported as an entry without an id
            }
            wants.add(new ObjectFetch.Want(false, oid, size, path, changeset));
        } else if (path.length > 6 && new String(path, 0, 6, StandardCharsets.ISO_8859_1).equals(".hglf/")) {
            // only surrounding ASCII whitespace is trimmed, and a 40-character hash must remain
            String hash = io.github.search5.hg4j.internal.lfs.Standin.hashOf(text);
            // the listed path is the large file's own path (as in scan: the same text whether received by this path or by stream)
            wants.add(new ObjectFetch.Want(true, hash, -1,
                    io.github.search5.hg4j.internal.lfs.Standin.largePath(path), changeset));
        }
    }

    /**
     * Whether the node is recomputed from the content of received revisions: the application may turn it off for pull and unbundle, while push receive always does it. Only this
     * recomputation is switched off; the parent, linknode, format, path and flags checks stay.
     */
    private boolean verifyContent() {
        return job.verifyContent || job.push != null;
    }

    private static final int HUNK_HEADER = 12;

    /** Keys of file revisions received in this changegroup without a flags field (versions 01, 02) whose censored mark was restored. */
    private final Set<String> groupCensored = ConcurrentHashMap.newKeySet();

    /** Whether the delta is one chunk {@code (0, 0, length)} that puts the whole text on an empty base. */
    private static boolean wholeTextInsertionHeader(byte[] header, long deltaLength) {
        ByteBuffer h = ByteBuffer.wrap(header, 0, HUNK_HEADER);
        return h.getInt() == 0 && h.getInt() == 0 && h.getInt() == deltaLength - HUNK_HEADER;
    }

    private static boolean wholeTextInsertion(byte[] delta) {
        if (delta.length < HUNK_HEADER) {
            return false;
        }
        ByteBuffer h = ByteBuffer.wrap(delta, 0, HUNK_HEADER);
        return h.getInt() == 0 && h.getInt() == 0 && h.getInt() == delta.length - HUNK_HEADER;
    }

    /**
     * Rejection text for a delta based on a censored revision. If the delta is a single chunk replacing the whole tombstone text, the text says the file is censored;
     * otherwise it says the base is censored.
     *
     * @param head start of the delta (at least the chunk header {@code start, end, length})
     */
    private static String censoredBase(byte[] filePath, byte[] baseNode, long baseLength, byte[] head, long deltaLength) {
        String path = new String(filePath, StandardCharsets.UTF_8);
        if (deltaLength >= HUNK_HEADER) {
            ByteBuffer hunk = ByteBuffer.wrap(head, 0, HUNK_HEADER);
            int start = hunk.getInt();
            int end = hunk.getInt();
            int length = hunk.getInt();
            if (start == 0 && end == baseLength && length == deltaLength - HUNK_HEADER) {
                return "file censored " + path + ":" + HEX.formatHex(baseNode, 0, 6);
            }
        }
        return "received delta base is censored: " + path;
    }

    /**
     * Receives a large file revision with the delta, base and result kept in temporary files under {@code .hg}.
     *
     * @implNote The base is the previous large text when it is still kept (file reuse saves unpacking the whole base per revision), otherwise it is rebuilt
     *     into a file. The result is hashed while it is written, so no second pass is needed. Only one large text is kept after the call: on the heap if it
     *     is at most {@code min(12 MiB, maxMemoryTotal / 4)} ({@link #keepLimit}), otherwise as the single kept file. All temporary files are also
     *     registered for deletion in {@link #cleanup}. A base that is a censored revision is rejected unless the delta is the whole-text insertion that
     *     restores a censored revision of this group.
     */
    private void addLarge(StoreWriter writer, String index, byte[] filePath, DeltaEntry e, byte[] node, byte[] p1, byte[] p2, byte[] baseNode,
            int r1, int r2, int linkrev) throws IOException {
        LastLarge last = isZero(baseNode) ? null : takeLastLarge(index, baseNode);
        byte[] baseBytes = last == null ? null : last.text();
        if (baseBytes != null && e.dataLength() <= Math.min(SMALL_DELTA, job.limits.maxMemoryTotal())) {
            // the previous revision's text is on the heap (a large text on the small side) and the delta is small: apply on the heap without a file
            addLargeInMemory(writer, index, filePath, e, node, p1, p2, baseNode, baseBytes, r1, r2, linkrev);
            return;
        }
        Path dir = layout.hgDir();
        Path deltaFile = Files.createTempFile(dir, "recv-delta-", ".tmp");
        spill.add(deltaFile);
        try (OutputStream o = Files.newOutputStream(deltaFile)) {
            e.data().transferTo(o);
        }
        // when the previous revision's text file is the base (the usual case), use that file as the base instead of rebuilding it (saves unpacking the whole base text per revision)
        Path reused = last == null ? null : last.file();
        if (reused == null && baseBytes != null) {
            // the text is on the heap but the delta is large, so the file path is taken: move the text to a file
            reused = Files.createTempFile(dir, "recv-base-", ".tmp");
            spill.add(reused);
            Files.write(reused, baseBytes);
        }
        Path baseFile;
        if (reused != null) {
            baseFile = reused;
        } else {
            baseFile = Files.createTempFile(dir, "recv-base-", ".tmp");
            spill.add(baseFile);
            if (!isZero(baseNode)) {
                try (OutputStream o = Files.newOutputStream(baseFile)) {
                    if (!writer.copyText(index, baseNode, o)) {
                        throw bad(shortName(Kind.FILE, index) + "@" + HEX.formatHex(baseNode) + ": unknown delta base");
                    }
                }
            }
        }
        if (!isZero(baseNode)) {
            try (InputStream bi = Files.newInputStream(baseFile)) {
                if (ReceivedChecks.hasCensoredMeta(new java.io.BufferedInputStream(bi, 1 << 16))) { // judged on the whole base text (streamed)
                    // If the base is a censored revision whose flag was just restored in this group and the delta is one chunk (0, 0, length) on an empty base, it is accepted
                    // (same rule as the small-revision path: a revision after a censored one can exceed 8 MiB). Whether the text matches the node is checked below
                    boolean whole = false;
                    if (cgVersion < 3 && groupCensored.contains(cacheKey(false, baseNode))) {
                        try (InputStream head = Files.newInputStream(deltaFile)) {
                            byte[] h = head.readNBytes(HUNK_HEADER);
                            whole = h.length == HUNK_HEADER && wholeTextInsertionHeader(h, Files.size(deltaFile));
                        }
                    }
                    if (!whole) {
                        try (InputStream head = Files.newInputStream(deltaFile)) {
                            throw bad(censoredBase(filePath, baseNode, Files.size(baseFile), head.readNBytes(HUNK_HEADER),
                                    Files.size(deltaFile)));
                        }
                    }
                    baseFile = Files.createTempFile(dir, "recv-base-", ".tmp"); // empty base
                    spill.add(baseFile);
                }
            }
        }
        Path textFile = Files.createTempFile(dir, "recv-text-", ".tmp");
        spill.add(textFile);
        java.security.MessageDigest md = NodeHash.start(p1, p2);
        long written;
        try (java.nio.channels.FileChannel bc = java.nio.channels.FileChannel.open(baseFile);
                InputStream di = new java.io.BufferedInputStream(Files.newInputStream(deltaFile), 1 << 16);
                OutputStream to = verifyContent()
                        ? new java.security.DigestOutputStream(new java.io.BufferedOutputStream(Files.newOutputStream(textFile), 1 << 16), md)
                        : new java.io.BufferedOutputStream(Files.newOutputStream(textFile), 1 << 16)) {
            DeltaCodec.apply(new DeltaCodec.BaseSource() {
                @Override
                public long length() throws IOException {
                    return bc.size();
                }

                @Override
                public void readFully(long position, byte[] dst, int off, int len) throws IOException {
                    ByteBuffer bb = ByteBuffer.wrap(dst, off, len);
                    long pos = position;
                    while (bb.hasRemaining()) {
                        int n = bc.read(bb, pos);
                        if (n < 0) {
                            throw new IOException("short base");
                        }
                        pos += n;
                    }
                }
            }, di, to);
        } catch (IOException ex) {
            throw bad(shortName(Kind.FILE, index) + "@" + HEX.formatHex(node) + ": bad delta");
        }
        written = Files.size(textFile);
        if (!verifyContent() ? !(cgVersion < 3 && written <= job.limits.maxMemoryTotal() && censoredText(textFile))
                : Arrays.equals(md.digest(), node)) {
            // tell the caller when the received delta is small enough for the heap: recomputing would cut the whole text into pieces per revision, which costs time
            long deltaLength = Files.size(deltaFile);
            byte[] hint = !isZero(baseNode) && deltaLength <= Math.min(SMALL_DELTA, job.limits.maxMemoryTotal())
                    ? Files.readAllBytes(deltaFile) : null;
            writer.addRevisionFromFile(index, textFile, written, r1, r2, linkrev, hint == null ? null : baseNode, hint, node);
        } else if (cgVersion < 3 && written <= job.limits.maxMemoryTotal() && censoredText(textFile)) {
            // a censored revision that came this way because its base is large also restores the mark and skips the node check; the tombstone text is small
            byte[] text = Files.readAllBytes(textFile);
            if (pl != null) {
                pl.checkReceived(Kind.FILE, filePath, node, p1, p2, ReceivedChecks.FLAG_CENSORED, text);
            }
            writer.addReceived(index, node, text, r1, r2, linkrev, ReceivedChecks.FLAG_CENSORED);
        } else {
            throw bad(shortName(Kind.FILE, index) + "@" + HEX.formatHex(node) + ": integrity check failed");
        }
        Files.deleteIfExists(deltaFile);
        Files.deleteIfExists(baseFile);
        if (written <= keepLimit()) {
            keepLastLarge(index, node, null, Files.readAllBytes(textFile)); // the next revision is applied on the heap without a file
            Files.deleteIfExists(textFile);
        } else {
            keepLastLarge(index, node, textFile, null);
        }
    }

    /** Text of the large file revision received just before (candidate base of the next one): {@code text} on the heap if small, otherwise {@code file}. Read and written only under {@code lastLargeLock}. */
    private record LastLarge(String index, byte[] node, @Nullable Path file, byte @Nullable [] text) {}

    /** Upper bound of a text kept on the heap: a larger one goes to a file (the outer limit of the flow that keeps large texts off the heap). */
    private long keepLimit() {
        return Math.min(12L << 20, job.limits.maxMemoryTotal() / 4);
    }

    private final Object lastLargeLock = new Object();
    private @Nullable LastLarge lastLarge;

    /** Takes the text of base revision {@code node} if it is still kept (ownership passes to the caller); otherwise null. */
    private @Nullable LastLarge takeLastLarge(String index, byte[] node) {
        synchronized (lastLargeLock) {
            LastLarge l = lastLarge;
            if (l != null && l.index().equals(index) && Arrays.equals(l.node(), node)) {
                lastLarge = null;
                return l;
            }
            return null;
        }
    }

    private void dropLastLarge() {
        LastLarge old;
        synchronized (lastLargeLock) {
            old = lastLarge;
            lastLarge = null;
        }
        if (old != null && old.file() != null) {
            try {
                Files.deleteIfExists(old.file());
            } catch (IOException e) {
                // temporary file cleanup is best effort (cleanup deletes it again)
            }
        }
    }

    /** Keeps the file just written and deletes the one kept before (only one large text stays on disk). */
    private void keepLastLarge(String index, byte[] node, @Nullable Path textFile, byte @Nullable [] text) throws IOException {
        LastLarge old;
        synchronized (lastLargeLock) {
            old = lastLarge;
            lastLarge = new LastLarge(index, node.clone(), textFile, text);
        }
        if (old != null && old.file() != null) {
            Files.deleteIfExists(old.file());
        }
    }

    /**
     * Receives a large file revision by applying the base text and the delta on the heap (the same result as {@link #addLarge}, without file I/O). A hash mismatch is judged the same way.
     */
    private void addLargeInMemory(StoreWriter writer, String index, byte[] filePath, DeltaEntry e, byte[] node, byte[] p1, byte[] p2,
            byte[] baseNode, byte[] base, int r1, int r2, int linkrev) throws IOException {
        byte[] delta = e.data().readAllBytes();
        if (ReceivedChecks.hasCensoredMeta(base, base.length)) { // judged on the whole base text
            throw bad(censoredBase(filePath, baseNode, base.length, delta, delta.length));
        }
        byte[] text;
        try {
            text = DeltaCodec.apply(base, delta);
        } catch (IOException ex) {
            throw bad(shortName(Kind.FILE, index) + "@" + HEX.formatHex(node) + ": bad delta");
        }
        if (!verifyContent() ? !(cgVersion < 3 && text.length <= job.limits.maxMemoryTotal() && ReceivedChecks.hasCensoredMeta(text, text.length))
                : Arrays.equals(NodeHash.of(p1, p2, text), node)) {
            writer.addReceived(index, node, text, r1, r2, linkrev, 0, baseNode, delta);
        } else if (cgVersion < 3 && text.length <= job.limits.maxMemoryTotal() && ReceivedChecks.hasCensoredMeta(text, text.length)) {
            // censored revision (same handling as the file path above)
            if (pl != null) {
                pl.checkReceived(Kind.FILE, filePath, node, p1, p2, ReceivedChecks.FLAG_CENSORED, text);
            }
            writer.addReceived(index, node, text, r1, r2, linkrev, ReceivedChecks.FLAG_CENSORED);
            return;
        } else {
            throw bad(shortName(Kind.FILE, index) + "@" + HEX.formatHex(node) + ": integrity check failed");
        }
        if (text.length <= keepLimit()) {
            keepLastLarge(index, node, null, text);
        }
    }

    private static boolean censoredText(Path textFile) throws IOException {
        try (InputStream in = Files.newInputStream(textFile)) {
            return ReceivedChecks.hasCensoredMeta(in);
        }
    }

    /**
     * Returns the revision number of a parent node (-1 for the null node).
     *
     * @throws TxnException with {@code BAD_BUNDLE} if the parent is unknown, or for a push if a changelog parent is not part of this request's visible set
     */
    private int parentRev(StoreWriter writer, Kind kind, String index, byte[] parent) throws IOException {
        if (isZero(parent)) {
            return -1;
        }
        int r = writer.find(index, parent);
        if (r < 0 || pl != null && kind == Kind.CHANGELOG && !pl.present(r)) {
            throw bad(shortName(kind, index) + "@" + HEX.formatHex(parent) + ": unknown parent");
        }
        return r;
    }

    /**
     * Returns the text a delta is based on.
     *
     * <p>Lookup order: text cache, last manifest text, evicted changelog texts or text rebuilt from the file being written, then the repository's own revlog.
     *
     * @throws TxnException with {@code BAD_BUNDLE} for an unknown base, or {@code LIMIT_EXCEEDED} if a repository base exceeds the memory total
     */
    private byte[] baseText(StoreWriter writer, Kind kind, String index, byte[] baseNode, boolean noCache) throws IOException {
        byte[] t = noCache ? null : textCache.get(cacheKey(kind == Kind.CHANGELOG, baseNode));
        if (t == null && kind == Kind.MANIFEST && Arrays.equals(baseNode, lastManifestNode)) {
            t = lastManifestText;
        }
        if (t != null) {
            return t;
        }
        t = evictedOrRebuilt(writer, kind == Kind.CHANGELOG, index, baseNode);
        if (t != null) {
            return t;
        }
        if (kind == Kind.CHANGELOG && writer.find(index, baseNode) >= ctx.dag.oldCount()) {
            throw bad("00changelog@" + HEX.formatHex(baseNode) + ": delta base is not available");
        }
        if (pl != null && kind == Kind.CHANGELOG) {
            int br = ctx.dag.find(baseNode);
            if (br >= 0 && !pl.present(br)) {
                throw bad("00changelog@" + HEX.formatHex(baseNode) + ": unknown delta base");
            }
        }
        Revlog rl = openRevlog(index);
        int r = rl.find(baseNode);
        if (r < 0) {
            throw bad(shortName(kind, index) + "@" + HEX.formatHex(baseNode) + ": unknown delta base");
        }
        if (rl.fullLength(r) > job.limits.maxMemoryTotal()) {
            throw new TxnException(HgErrorKind.LIMIT_EXCEEDED, "a delta base is too large to hold in memory");
        }
        return rl.rawText(r);
    }

    /**
     * Opens a revlog of the transaction's store (the files as they are while the transaction runs).
     */
    private Revlog openRevlog(String index) throws IOException {
        Transaction t = tx;
        Path idx = t.storeFile(index);
        return Revlog.open(idx, t.storeFile(index.substring(0, index.length() - 1) + "d"));
    }

    /** Text of a revision already received by this request or present in the repository (null if none). Used by the push manifest check to read parents. */
    byte @Nullable [] knownText(String index, byte[] node) throws IOException {
        boolean changelog = index.equals("00changelog.i");
        byte[] t = textCache.get(cacheKey(changelog, node));
        if (t != null) {
            return t;
        }
        t = evictedOrRebuilt(sw, changelog, index, node);
        if (t != null) {
            return t;
        }
        Path idx = tx.storeFile(index);
        if (!Files.exists(idx)) {
            return null;
        }
        Revlog rl = openRevlog(index);
        int r = rl.find(node);
        if (r < 0 || r >= rl.count() || rl.fullLength(r) > (16 << 20)) {
            return null;
        }
        return rl.rawText(r);
    }

    /** Revlog in the repository (null if none; those added by this request are known to {@code StoreWriter}). */
    @Nullable Revlog storeRevlog(String index) throws IOException {
        return Files.exists(tx.storeFile(index)) ? openRevlog(index) : null;
    }

    /** Cache key: a mark character telling whether it is a changelog text, plus the hex node (so equal nodes of different revlogs are never mixed up). */
    private static String cacheKey(boolean changelog, byte[] node) {
        return (changelog ? "c" : "o") + HEX.formatHex(node);
    }

    /**
     * Adds a received text to the bounded text cache.
     *
     * @implNote A text above 4 MiB is never cached. The cache is access-ordered and bounded by {@code textCacheBytes} (16 MiB by default). Evicted changelog
     *     texts go to a temporary file because a new changelog revision cannot be re-read from the repository before its index is published.
     */
    private void remember(boolean changelog, byte[] node, byte[] text) throws IOException {
        if (text.length > (4 << 20)) {
            // do not keep a large text on the heap. A new changelog revision cannot be re-read from the repository files, so it goes straight to a temporary file
            if (changelog) {
                evict(node, text);
            }
            return;
        }
        textCache.put(cacheKey(changelog, node), text);
        textCacheBytes += text.length;
        var it = textCache.entrySet().iterator();
        while (textCacheBytes > job.textCacheBytes && it.hasNext()) {
            var en = it.next();
            textCacheBytes -= en.getValue().length;
            it.remove();
            if (en.getKey().charAt(0) == 'c') {
                evict(HEX.parseHex(en.getKey().substring(1)), en.getValue());
            }
        }
    }

    /**
     * Keeps a changelog text evicted from the cache in a temporary file. A new changelog revision cannot be re-read from the repository files before its
     * index is published, yet a later delta may use the evicted revision as its base (the texts are small, so the file is small). Texts of the manifest and filelogs can be
     * rebuilt from the file written ({@link StoreWriter#addedText}), so they are not stored: writing every full text to a temporary file would cost disk and time
     * equal to the total text size when receiving a large manifest history (300,000 revisions at 18 KiB of manifest each is about 5 GiB).
     *
     * @implNote The arithmetic holds (300,000 x 18 KiB is 5.15 GiB); the 18 KiB average manifest size is an assumed example, not a measured figure.
     *     The spill file is created under {@code .hg}, appended through one channel position ({@code evictedEnd}), indexed by {@link SpillIndex}, and
     *     removed in {@link #cleanup}.
     */
    private void evict(byte[] node, byte[] text) throws IOException {
        if (evictedTexts.contains(node)) {
            return;
        }
        Path f = evictedFile;
        if (f == null) {
            f = Files.createTempFile(layout.hgDir(), "recv-texts-", ".tmp");
            spill.add(f);
            evictedFile = f;
        }
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(f, java.nio.file.StandardOpenOption.WRITE)) {
            ch.position(evictedEnd);
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(text);
            while (bb.hasRemaining()) {
                ch.write(bb);
            }
        }
        evictedTexts.put(node, evictedEnd, text.length);
        evictedEnd += text.length;
    }

    /**
     * Returns an evicted changelog text from the spill file, or for other revlogs the text rebuilt from the file written so far; {@code null} if unknown.
     */
    private byte @Nullable [] evictedOrRebuilt(@Nullable StoreWriter writer, boolean changelog, String index, byte[] node)
            throws IOException {
        if (!changelog) {
            return writer == null ? null : writer.addedText(index, node);
        }
        int at = evictedTexts.find(node);
        Path f = evictedFile;
        if (at < 0 || f == null) {
            return null;
        }
        byte[] out = new byte[evictedTexts.length(at)];
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(f, java.nio.file.StandardOpenOption.READ)) {
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(out);
            long pos = evictedTexts.offset(at);
            while (bb.hasRemaining()) {
                int n = ch.read(bb, pos);
                if (n < 0) {
                    throw new IOException("short spill read");
                }
                pos += n;
            }
        }
        return out;
    }

    private static void drain(InputStream in) throws IOException {
        in.transferTo(OutputStream.nullOutputStream());
    }

    private static boolean isZero(byte[] node) {
        for (byte b : node) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    /** Checks an already present secret changeset entry like a new one to prove its content (nothing is stored). */
    private void proveSecret(DeltaEntry e, int rev) throws IOException {
        byte[] node = e.node();
        byte[] p1 = e.p1();
        byte[] p2 = e.p2();
        byte[] baseNode = e.base();
        String where = "00changelog@" + HEX.formatHex(node);
        for (byte[] par : new byte[][] {p1, p2}) {
            if (!isZero(par)) {
                int pr = ctx.dag.find(par);
                if (pr < 0 || !pl.present(pr)) {
                    throw bad("00changelog@" + HEX.formatHex(par) + ": unknown parent");
                }
            }
        }
        byte[] base;
        if (isZero(baseNode)) {
            base = new byte[0];
        } else {
            int br = ctx.dag.find(baseNode);
            if (br < 0 || !pl.present(br)) {
                throw bad("00changelog@" + HEX.formatHex(baseNode) + ": unknown delta base");
            }
            byte[] cached = textCache.get(cacheKey(true, baseNode));
            if (cached == null) {
                cached = evictedOrRebuilt(null, true, "00changelog.i", baseNode);
            }
            if (cached != null) {
                base = cached;
            } else {
                if (br >= ctx.dag.oldCount()) {
                    throw bad("00changelog@" + HEX.formatHex(baseNode) + ": delta base is not available");
                }
                base = ctx.cl.rawText(br);
            }
        }
        if (e.dataLength() > job.limits.maxMemoryTotal()) {
            throw new TxnException(HgErrorKind.LIMIT_EXCEEDED, "a revision delta is too large to hold in memory");
        }
        byte[] delta = e.data().readAllBytes();
        byte[] text;
        try {
            text = DeltaCodec.apply(base, delta);
        } catch (IOException ex) {
            throw bad(where + ": bad delta");
        }
        if (e.flags() != 0 || verifyContent() && !Arrays.equals(NodeHash.of(p1, p2, text), node)) {
            throw bad(where + ": integrity check failed");
        }
        try {
            ChangesetCodec.parse(text);
        } catch (IOException | RuntimeException ex) {
            throw bad(where + ": malformed changeset");
        }
        pl.proven.set(rev);
        remember(true, node, text);
    }

    /**
     * Checks a received manifest and maps each problem to a {@code BAD_BUNDLE} message (malformed, invalid path, order or duplicates, file and folder clash).
     *
     * @implNote Only lines that differ from the delta base are checked, and file revisions they refer to are collected in the {@link NeededFileRevs} ledger.
     */
    private void checkManifest(byte[] text, byte[] node, byte[] base, byte[] delta) throws IOException {
        try {
            manifestCheck.check(text, base, delta);
        } catch (ManifestCheck.Problem p) {
            String what = switch (p.kind) {
                case MALFORMED -> ": malformed manifest";
                case PATH -> ": invalid file name in manifest";
                case ORDER -> ": manifest entries are not sorted or are duplicated";
                case CONFLICT -> ": a file and a folder have the same name in a manifest";
            };
            throw bad("00manifest@" + HEX.formatHex(node) + what);
        }
    }

    // ------------------------------------------------------------------ finishing: phase, bookmark, hooks

    private record Plan(byte[] phases, List<ApplyResult.PhaseChange> phaseChanges, List<ApplyResult.BookmarkChange> bookmarks,
            List<ApplyResult.SkippedBookmark> skipped, boolean phaseFileChanged) {
        boolean empty() {
            return phaseChanges.isEmpty() && bookmarks.isEmpty();
        }
    }

    /** A bundle2 request received by a server opens the transaction even if nothing changed (observed Mercurial 7.2). */
    private boolean opensEmptyTransaction() {
        return job.push != null && job.push.bundle2;
    }

    /**
     * Finishes the application: plans phases and bookmarks, verifies what was received, runs hooks, commits, and runs the post-commit hooks.
     *
     * <p>Order: (1) if nothing was received and nothing can change, return an empty result without opening the transaction; (2) open the transaction;
     * (3) plan phases and bookmarks; (4) add the {@code lfs} and {@code largefiles} requirements; (5) verify manifests and file revisions; (6) run
     * {@code pretxnchangegroup}; (7) publish phase roots and bookmarks; (8) write pending files and fetch objects; (9) register {@code pretxnclose} and
     * {@code txnclose} callbacks; (10) check cancellation and commit; (11) run {@code changegroup} and {@code incoming}.
     *
     * @throws IOException for any error before the commit; the transaction is then rolled back
     * @implNote Cancellation is observed up to the last check before {@code commit}, never after, because reporting {@code CANCELLED} for a committed change
     *     would say the repository was not changed. A failure after the commit (a hook, out of memory) is logged and does not change the result. A bundle2
     *     request received by a server opens the transaction even when nothing changed, as Mercurial 7.2 does. With several changegroup parts, the
     *     {@code changegroup} hook runs once per part and {@code incoming} once per new changeset of that part, in part order.
     */
    private ApplyResult finish() throws IOException {
        if (tx == null) {
            // nothing was received: first check, without the lock, whether the pull can change only phases or bookmarks
            if (job.phaseMode != ApplyJob.PhaseMode.PULL && job.placements.isEmpty()) {
                if (!phaseHeadNodes.isEmpty()) {
                    // a file without a changegroup still rejects phase-heads for an unknown node (Mercurial 7.2 fails too)
                    Revlog cl = RepoState.of(job.repo).revlog();
                    for (byte[] node : phaseHeadNodes) {
                        if (!isNull(node) && cl.find(node) < 0) {
                            throw bad("phase-heads names an unknown node");
                        }
                    }
                }
                if (!opensEmptyTransaction()) {
                    return emptyResult();
                }
                ensureTx(); // as in Mercurial, a bundle2 request without changes also opens the transaction and runs hooks (nothing changed, so undo is not overwritten)
            }
            Ctx probe = new Ctx(RepoState.of(job.repo), layout, Bookmarks.fallbackOf(job.repo));
            Plan pre = plan(probe);
            if (pre.empty() && !opensEmptyTransaction()) {
                return emptyResult(pre.skipped()); // the warning for a skipped bookmark is reported even when nothing changed
            }
            ensureTx();
        }
        final Transaction t = tx;
        final StoreWriter writer = sw;
        final Ctx c = ctx;
        Plan plan = plan(c);
        // requirements (lfs, largefiles): added in the publish step of the same transaction
        boolean lfs = sawLfs;
        boolean large = sawLargefile && (pl == null || pl.largefilesEnabled());
        if (lfs || large) {
            boolean shareSafe = layout.has("share-safe");
            t.backup(shareSafe ? "" : "plain", "requires");
            t.addRequirementPublication(() -> { // no later than the changelog index publication
                if (lfs) {
                    RequirementsFile.add(layout, "lfs");
                }
                if (large) {
                    RequirementsFile.add(layout, "largefiles");
                }
            });
        }
        // check that the new changesets point to manifests that exist (missing ones are rejected)
        verifyManifests(writer);
        verifyPulledFileRevisions(writer);
        if (pl != null) {
            pl.verifyPendingTargets();
            pl.verifyFileRevisions();
            pl.verifyObjects(wants);
        }
        // pretxnchangegroup: show the received changesets as pending (phase and bookmark moves not yet) and call the hook
        TransactionHooks h = th;
        if (pl != null) {
            job.push.outputPart.accept(changegroupPartId);
        }
        flushChangegroup(false);
        if (pl != null) {
            job.push.outputPart.accept(-1);
        }
        if (pullChecks != null && verifyContent()) {
            pullChecks.verifyPulledLfsNodes(); // when no hook ran it above (nothing to do if it already did)
        }
        // publish phaseroots and bookmarks
        if (!plan.phaseChanges().isEmpty()) {
            if (plan.phaseFileChanged()) {
                PhaseWriter.publish(t, rootsFile(c, plan.phases()));
            }
            // wire push reports HG_PHASES_MOVED only when phaseroots really changed (not when the only change is new changesets made public)
            if (h != null && (job.phaseMode != ApplyJob.PhaseMode.PUSH || plan.phaseFileChanged())) {
                h.phasesMoved();
            }
        }
        if (!plan.bookmarks().isEmpty()) {
            t.publishReplace(Transaction.ORDER_BOOKMARKS, layout.has("bookmarksinstore") ? "" : "plain", "bookmarks",
                    bookmarkFile(c, plan.bookmarks()), "bookmarks.pending");
            if (h != null) {
                h.bookmarkMoved();
            }
        }
        if (pl != null && h != null) {
            t.afterPretxnclose(tt -> pl.writeAddedLine());
            t.beforeTxnclose(tt -> pl.firePostPushkeys());
        }
        if (h != null) {
            writer.preparePublications();
            t.writePendingFiles();
            fetchObjectsOnce();
            t.beforePretxnclose(tt -> {
                for (ApplyResult.BookmarkChange m : plan.bookmarks()) {
                    fire("pretxnclose-bookmark", bookmarkEnv(m));
                }
                for (ApplyResult.PhaseChange pc : plan.phaseChanges()) {
                    fire("pretxnclose-phase", phaseEnv(pc));
                }
            });
            t.beforeTxnclose(tt -> {
                for (ApplyResult.BookmarkChange m : plan.bookmarks()) {
                    fireQuiet("txnclose-bookmark", bookmarkEnv(m));
                }
                for (ApplyResult.PhaseChange pc : plan.phaseChanges()) {
                    fireQuiet("txnclose-phase", phaseEnv(pc));
                }
            });
        }
        if (obs != null) {
            obs.judge(job.obsMarkerPolicy, requestContext());
        }
        if (pl != null && !job.push.publishing && (job.rejectPublishCreatingHeads || job.publishPolicy != null)) {
            // The built-in check and the application's policy come after the markers and before the hooks of the close
            String refusal = new PublishJudge(this, pl).judge(plan.phases(), job.rejectPublishCreatingHeads, job.publishPolicy,
                    requestContext(), pl.publishesViaPhaseHeads(), pl.publishesViaPushkey());
            if (refusal != null) {
                throw obsRefusal(refusal);
            }
        }
        checkCancelled();
        t.commit();
        committed = true;
        job.committed = true;
        io.github.search5.hg4j.internal.query.HeapInjection.point("exchange.committed");
        io.github.search5.hg4j.OperationKind operation = operation(job);
        if (operation != null) {
            job.repo.markWritten(operation);
        }
        try {
            List<byte[]> newNodes = newNodes();
            if (h != null && !newNodes.isEmpty()) {
                // the changegroup hook per changegroup part and the incoming hook per new changeset of that part (Mercurial 7.2: in part order)
                List<int[]> groups = groupRanges.isEmpty() ? List.of(new int[] {0, newNodes.size()}) : groupRanges;
                for (int gi = 0; gi < groups.size(); gi++) {
                    int[] g = groups.get(gi);
                    List<byte[]> part = newNodes.subList(g[0], g[1]);
                    Map<String, String> env = new LinkedHashMap<>();
                    env.put("HG_NODE", HEX.formatHex(part.get(0)));
                    env.put("HG_NODE_LAST", HEX.formatHex(part.get(part.size() - 1)));
                    List<byte[]> revealedNow = gi == groups.size() - 1 && pl != null ? revealed(pl) : List.of();
                    try (var view = txnHooks.runner().view(false)) {
                        h.fire("changegroup", env, PushLogic.changegroupContext("changegroup", javaEnv(env), part, revealedNow, view::hg));
                    }
                    for (byte[] n : part) {
                        h.fire("incoming", Map.of("HG_NODE", HEX.formatHex(n)), null);
                    }
                }
            } else if (h != null && pl != null && !revealed(pl).isEmpty()) {
                pl.fireRevealedOnly(revealed(pl)); // Java postChangegroup only
            }
            if (pl != null) {
                job.push.revealed.addAll(revealed(pl));
            }
        } catch (IOException | RuntimeException e) {
            // a hook failure after closing does not change what was applied
            LOG.log(System.Logger.Level.WARNING, "a step after the commit failed", e);
        } catch (OutOfMemoryError e) {
            LOG.log(System.Logger.Level.WARNING, "a step after the commit failed: not enough memory");
        }
        List<byte[]> all = installedNodes.isEmpty() ? newNodes() : concat(installedNodes, newNodes());
        return new ApplyResult(all, plan.bookmarks().stream().filter(m -> !Arrays.equals(m.oldNode(), m.newNode())).toList(), plan.phaseChanges(), mergeSkipped(plan.skipped()), ignoredBookmarkEntries, lfs,
                large, wants, objectFailures);
    }

    private List<ObjectFetch.Failure> objectFailures = List.of();

    private List<byte[]> revealedCache = List.of();
    private boolean revealedDone;

    /** Existing changesets that this request made no longer secret (computed once after closing). */
    private List<byte[]> revealed(PushLogic push) {
        if (!revealedDone) {
            revealedCache = push.revealedNodes();
            revealedDone = true;
        }
        return revealedCache;
    }

    /**
     */
    private void fetchObjects() throws IOException {
        var fetcher = job.objectFetcher;
        if (fetcher == null || wants.isEmpty()) {
            return;
        }
        objectFailures = fetcher.apply(wants).failures();
        // an LFS-stored standin knows the large file it points to only after the object has been received
        List<ObjectFetch.Want> targets = new ArrayList<>();
        for (ObjectFetch.Want w : wants) {
            ObjectFetch.Want t = ObjectFetch.standinTarget(job.repo.layout(), w);
            if (t != null && !wants.contains(t)) {
                targets.add(t);
            }
        }
        if (!targets.isEmpty()) {
            List<ObjectFetch.Failure> all = new ArrayList<>(objectFailures);
            all.addAll(fetcher.apply(targets).failures());
            objectFailures = all;
            wants.addAll(targets);
        }
    }

    private void fireQuiet(String type, Map<String, String> env) throws IOException {
        TransactionHooks h = th;
        if (h != null) {
            h.fire(type, env, null);
        }
    }

    private int hookedUpTo;
    /** New changeset range {@code [start, end)} reported to hooks per changegroup part (for the {@code changegroup} and {@code incoming} hooks after closing). */
    private final List<int[]> groupRanges = new ArrayList<>();
    private boolean commonNodeSet;
    private boolean objectsFetched;

    /**
     * If there are new changesets not yet reported to hooks, verifies them, builds the pre-close files and calls {@code pretxnchangegroup}
     * (at the changegroup part's position, before the {@code prepushkey} of a following bookmark part). Does nothing if no hook exists.
     *
     * @implNote The first call fixes {@code HG_NODE} and {@code HG_NODE_LAST} for every later hook (including {@code txnabort}) to the first new changeset
     *     of the request and the last of that part, so with two changegroup parts {@code pretxnclose} sees the first part's values (as observed in
     *     Mercurial 7.2); this follows from the {@code commonNodeSet} guard. On a non-publishing server the phase after the changegroup is shown as draft in
     *     {@code phaseroots.pending}.
     * @param interim whether this is an intermediate call (more changegroup parts may follow; the pre-close files stay re-creatable)
     */
    private void flushChangegroup(boolean interim) throws IOException {
        TransactionHooks h = th;
        if (h == null || tx == null || hookedUpTo >= newNodes().size()) {
            return;
        }
        List<byte[]> newNodes = newNodes();
        verifyManifests(sw);
        verifyPulledFileRevisions(sw);
        if (pl != null) {
            pl.verifyFileRevisions();
            pl.verifyObjects(wants);
        }
        if (interim) {
            sw.prepareInterim();
        } else {
            sw.preparePublications();
        }
        tx.writePendingFiles();
        fetchObjectsOnce();
        if (pullChecks != null && verifyContent()) {
            pullChecks.verifyPulledLfsNodes(); // checks the node of LFS revisions against the content of the objects just received
        }
        Map<String, String> env = new LinkedHashMap<>();
        env.put("HG_NODE", HEX.formatHex(newNodes.get(hookedUpTo)));
        env.put("HG_NODE_LAST", HEX.formatHex(newNodes.get(newNodes.size() - 1)));
        // From here on every hook (txnabort included) gets the first new changeset of the request and the last of this part (NODE and NODE_LAST).
        // Mercurial 7.2: with two changegroup parts, pretxnclose sees the first part's values
        if (!commonNodeSet) {
            commonNodeSet = true;
            h.putCommon("HG_NODE", HEX.formatHex(newNodes.get(0)));
            h.putCommon("HG_NODE_LAST", env.get("HG_NODE_LAST"));
        }
        groupRanges.add(new int[] {hookedUpTo, newNodes.size()});
        hookedUpTo = newNodes.size();
        if (interim) {
            sw.invalidatePending(); // if the next part adds revisions, the pre-close index is rebuilt before the next hook
        }
        fire("pretxnchangegroup", env);
        if (pl != null && job.push != null && !job.push.publishing) {
            writeInterimDraftPhases(h);
        }
    }

    /**
     * On a server that does not publish, shows the phase right after applying the changegroup (new changesets are draft) as the pre-close state ({@code phaseroots.pending}).
     * The following {@code prepushkey} then sees draft and receives {@code HG_PHASES_MOVED}.
     */
    private void writeInterimDraftPhases(TransactionHooks h) throws IOException {
        Ctx c = ctx;
        int n = c.dag.count();
        byte[] ph = Arrays.copyOf(c.phases, n);
        for (int r = c.dag.oldCount(); r < n; r++) {
            ph[r] = 1;
        }
        Path pending = tx.newTemp("", "phaseroots.pending");
        Files.write(pending, rootsFile(c, ph));
        h.phasesMoved();
    }

    /** Returns {@code HG_PENDING} if the pre-close (pending) files have already been written (for {@code prepushkey} after a changegroup). */
    Map<String, String> pendingEnv() {
        return hookedUpTo > 0 ? Map.of("HG_PENDING", io.github.search5.hg4j.internal.hooks.HookValues.pending(layout.root())) : Map.of();
    }

    private void fetchObjectsOnce() throws IOException {
        if (!objectsFetched) {
            objectsFetched = true;
            fetchObjects();
        }
    }

    private static List<byte[]> concat(List<byte[]> a, List<byte[]> b) {
        List<byte[]> out = new ArrayList<>(a.size() + b.size());
        out.addAll(a);
        out.addAll(b);
        return out;
    }

    private List<ApplyResult.SkippedBookmark> mergeSkipped(List<ApplyResult.SkippedBookmark> found) {
        if (job.preSkipped.isEmpty()) {
            return found;
        }
        List<ApplyResult.SkippedBookmark> all = new ArrayList<>(job.preSkipped);
        all.addAll(found);
        return all;
    }

    private ApplyResult emptyResult() {
        return emptyResult(List.of());
    }

    private ApplyResult emptyResult(List<ApplyResult.SkippedBookmark> skipped) {
        return new ApplyResult(List.of(), List.of(), List.of(), mergeSkipped(skipped), ignoredBookmarkEntries, false, false, List.of(),
                List.of());
    }

    private static String phaseName(int n) {
        return n < 0 ? "" : n == 0 ? "public" : n == 1 ? "draft" : n == 2 ? "secret" : String.valueOf(n);
    }

    private static Map<String, String> phaseEnv(ApplyResult.PhaseChange pc) {
        Map<String, String> e = new LinkedHashMap<>();
        e.put("HG_NODE", HEX.formatHex(pc.node()));
        e.put("HG_OLDPHASE", phaseName(pc.oldPhase()));
        e.put("HG_PHASE", phaseName(pc.newPhase()));
        return e;
    }

    private static Map<String, String> bookmarkEnv(ApplyResult.BookmarkChange m) {
        Map<String, String> e = new LinkedHashMap<>();
        e.put("HG_BOOKMARK", m.name());
        e.put("HG_OLDNODE", m.oldNode() == null ? "" : HEX.formatHex(m.oldNode()));
        e.put("HG_NODE", m.newNode() == null ? "" : HEX.formatHex(m.newNode()));
        return e;
    }

    /**
     * Checks that every manifest referenced by a new changeset exists (received now or already present); a missing one is a {@code BAD_BUNDLE} error. The null manifest is skipped.
     */
    private void verifyManifests(StoreWriter writer) throws IOException {
        byte[] manifest = new byte[20];
        for (int i = 0; i < manifestRefCount; i++) {
            System.arraycopy(manifestRefs, i * 20, manifest, 0, 20);
            if (isZero(manifest)) {
                continue;
            }
            if (writer.find("00manifest.i", manifest) < 0) {
                throw bad("00changelog@" + HEX.formatHex(newNodes().get(i)) + ": missing manifest "
                        + HEX.formatHex(manifest));
            }
        }
    }

    /**
     * Pull and unbundle: checks that the file revisions pointed to by changed entries of a new manifest (lines that differ from the delta base; all lines if the base is an old manifest of the repository)
     * exist in the repository or were received now. The base is trusted, so every entry of the new manifest is verified even if the base differs from the parents.
     */
    private void verifyPulledFileRevisions(StoreWriter writer) throws IOException {
        NeededFileRevs n = neededFiles;
        if (n == null || n.count() == 0) {
            return;
        }
        n.drain((path, node) -> {
            if (!writer.hasFileRevision(StoreWriter.fileIndex(path), node)) {
                throw bad("missing file data for " + new String(path, StandardCharsets.UTF_8) + ":" + HEX.formatHex(node));
            }
        });
    }

    /**
     * Remembers the manifest node of a new changeset in a packed 20-byte array (grown by half when full) to keep the heap small.
     */
    private void addManifestRef(String manifestHex) {
        if ((manifestRefCount + 1) * 20 > manifestRefs.length) {
            manifestRefs = Arrays.copyOf(manifestRefs, manifestRefs.length + manifestRefs.length / 2);
        }
        System.arraycopy(HEX.parseHex(manifestHex), 0, manifestRefs, manifestRefCount * 20, 20);
        manifestRefCount++;
    }

    // ------------------------------------------------------------------ phase and bookmark plans

    /**
     * Computes the new phase of every revision and then the bookmark moves.
     *
     * @implNote Mode {@code FILE}: new changesets get the {@code targetphase} or draft, then {@code phase-heads} entries lower the phase of the head and its
     *     new ancestors (a secret entry does not raise a draft; entries for existing nodes are not written). A phase-heads node that is unknown (except the
     *     null node), or that did not exist yet when its part was handled, is rejected. Mode {@code PULL}: new changesets follow the remote; existing
     *     ones only move to a lower phase. Mode {@code SECRET}: all new changesets are secret. Mode {@code PUSH}: decided by {@code PushLogic}. In every
     *     mode a new changeset is never less secret than its parents.
     */
    private Plan plan(Ctx c) throws IOException {
        Dag dag = c.dag;
        int n = dag.count();
        int oldCount = dag.oldCount();
        byte[] ph = Arrays.copyOf(c.phases, n);
        byte[] before = ph.clone();
        // phase of the new changesets
        switch (job.phaseMode) {
            case SECRET -> {
                for (int r = oldCount; r < n; r++) {
                    ph[r] = 2;
                }
            }
            case PULL -> {
                ApplyJob.RemotePhases rem = job.remote;
                for (int r = oldCount; r < n; r++) {
                    int p = rem == null ? 1 : rem.publishing() ? 0 : Math.max(0, rem.phaseOf().apply(dag.node(r)));
                    ph[r] = (byte) (rem == null ? 1 : p);
                }
                if (rem != null) {
                    for (int r = 0; r < oldCount; r++) {
                        int cur = ph[r];
                        if (cur != 1 && cur != 2) {
                            continue;
                        }
                        if (job.pullRange != null && !job.pullRange.test(dag.node(r))) {
                            continue;
                        }
                        int rp = rem.phaseOf().apply(dag.node(r));
                        if (rp < 0) {
                            continue;
                        }
                        int target = rem.publishing() ? 0 : rp;
                        if (target < cur) {
                            ph[r] = (byte) target;
                        }
                    }
                }
            }
            case PUSH -> {
                byte[] pp = pl.computePhases();
                System.arraycopy(pp, 0, ph, 0, n);
            }
            case FILE -> {
                int dflt = targetPhase >= 0 ? targetPhase : 1;
                for (int r = oldCount; r < n; r++) {
                    ph[r] = (byte) dflt;
                }
                if (!phaseHeadNodes.isEmpty()) {
                    for (int r = oldCount; r < n; r++) {
                        ph[r] = (byte) dflt;
                    }
                    int[] best = new int[n - oldCount];
                    Arrays.fill(best, Integer.MAX_VALUE);
                    for (int i = 0; i < phaseHeadNodes.size(); i++) {
                        int head = dag.find(phaseHeadNodes.get(i));
                        boolean nullNode = true;
                        for (byte nb : phaseHeadNodes.get(i)) {
                            nullNode &= nb == 0;
                        }
                        // Mercurial 7.2: a node that is unknown (except null), or did not yet exist when this part is handled, is rejected
                        if (!nullNode && (head < 0 || phaseHeadEarly.get(i) && head >= oldCount)) {
                            throw bad("phase-heads names an unknown node");
                        }
                        if (head < oldCount) {
                            continue; // marks on already existing nodes are not written
                        }
                        int hp = phaseHeads.get(i)[0];
                        if (hp == 2) {
                            continue; // Mercurial 7.2: a secret entry does not raise the phase (it stays draft)
                        }
                        java.util.BitSet seen = new java.util.BitSet(n - oldCount);
                        java.util.ArrayDeque<Integer> work = new java.util.ArrayDeque<>();
                        work.add(head);
                        seen.set(head - oldCount);
                        while (!work.isEmpty()) {
                            int r = work.poll();
                            best[r - oldCount] = Math.min(best[r - oldCount], hp);
                            for (int p : new int[] {dag.p1(r), dag.p2(r)}) {
                                if (p >= oldCount && !seen.get(p - oldCount)) {
                                    seen.set(p - oldCount);
                                    work.add(p);
                                }
                            }
                        }
                    }
                    for (int r = oldCount; r < n; r++) {
                        if (best[r - oldCount] != Integer.MAX_VALUE) {
                            ph[r] = (byte) best[r - oldCount];
                        }
                    }
                }
            }
            default -> throw new IllegalStateException();
        }
        // a child cannot be less secret than its parent (new changesets only)
        for (int r = oldCount; r < n; r++) {
            int p1 = dag.p1(r);
            int p2 = dag.p2(r);
            int m = ph[r];
            if (p1 >= 0) {
                m = Math.max(m, ph[p1] > 2 ? 0 : ph[p1]);
            }
            if (p2 >= 0) {
                m = Math.max(m, ph[p2] > 2 ? 0 : ph[p2]);
            }
            ph[r] = (byte) m;
        }
        List<ApplyResult.PhaseChange> changes = new ArrayList<>();
        boolean fileChanged = false;
        for (int r = 0; r < n; r++) {
            if (r < oldCount) {
                if (ph[r] != before[r]) {
                    changes.add(new ApplyResult.PhaseChange(dag.node(r), before[r], ph[r]));
                    fileChanged = true;
                }
            } else {
                // new changesets made public also run the phase hook (for wire push, HG_OLDPHASE is empty)
                boolean pull = job.phaseMode == ApplyJob.PhaseMode.PULL || job.phaseMode == ApplyJob.PhaseMode.PUSH;
                if (pull || ph[r] != 0) {
                    int old = -1; // a new changeset has no previous phase (HG_OLDPHASE is empty)
                    changes.add(new ApplyResult.PhaseChange(dag.node(r), old, ph[r]));
                }
                if (ph[r] != 0) {
                    fileChanged = true;
                }
            }
        }
        return planBookmarks(c, ph, changes, fileChanged);
    }

    /**
     * Computes the bookmark moves: remote bookmarks of a pull, explicit placements, then push operations.
     *
     * <p>A remote bookmark moves forward when the local one is an ancestor of it, is ignored when the remote is older, and otherwise is stored under a diverged
     * name ({@code name@suffix}, or {@code name@1} to {@code name@99}).
     *
     * @throws TxnException with {@code BOOKMARK} when a placement would move to a non-descendant without force, or {@code UNKNOWN} for an unknown target
     */
    private Plan planBookmarks(Ctx c, byte[] ph, List<ApplyResult.PhaseChange> changes, boolean fileChanged)
            throws IOException {
        Dag dag = c.dag;
        TreeMap<String, byte[]> marks = new TreeMap<>();
        for (Bookmarks.Entry e : c.marks) {
            marks.put(new String(e.name(), StandardCharsets.UTF_8), e.node());
        }
        List<ApplyResult.BookmarkChange> moves = new ArrayList<>();
        List<ApplyResult.SkippedBookmark> skipped = new ArrayList<>();
        if (job.applyRemoteBookmarks) {
            for (Map.Entry<String, byte[]> re : new TreeMap<>(job.remoteBookmarks).entrySet()) {
                String name = re.getKey();
                byte[] rnode = re.getValue();
                if (job.bookmarkExcluded.test(name)) {
                    skipped.add(new ApplyResult.SkippedBookmark(name, ApplyResult.SkippedBookmark.Reason.EXCLUDED));
                    continue;
                }
                int rrev = dag.find(rnode);
                if (rrev < 0) {
                    continue; // pointing to a changeset that was not received is skipped
                }
                byte[] local = marks.get(name);
                boolean explicit = job.importBookmarks.contains(name);
                if (local == null) {
                    move(moves, marks, name, null, rnode);
                    continue;
                }
                if (Arrays.equals(local, rnode)) {
                    continue;
                }
                int lrev = dag.find(local);
                if (explicit || isNull(local)) {
                    move(moves, marks, name, local, rnode); // a named bookmark, and one that pointed to null, is moved without diverging
                } else if (lrev >= 0 && dag.isAncestor(lrev, rrev)) {
                    move(moves, marks, name, local, rnode);
                } else if (lrev >= 0 && dag.isAncestor(rrev, lrev)) {
                    // the remote is older: unchanged
                } else {
                    String suffix = job.divergeSuffix != null ? job.divergeSuffix : sourceAlias(job);
                    String div = null;
            String stem = name.equals("@") ? "@" : name + "@"; // the name @ gives @<suffix>
                    if (suffix != null) {
                        div = stem + suffix;
                    } else {
                        for (int k = 1; k < 100; k++) { // the number is 1 to 99
                            String cand = stem + k;
                            byte[] ex = marks.get(cand);
                            if (ex == null || Arrays.equals(ex, rnode)) {
                                div = cand;
                                break;
                            }
                        }
                    }
                    if (div == null) {
                        skipped.add(new ApplyResult.SkippedBookmark(name,
                                ApplyResult.SkippedBookmark.Reason.DIVERGENT_NUMBER_EXHAUSTED));
                    } else if (job.bookmarkExcluded.test(div)) {
                        skipped.add(new ApplyResult.SkippedBookmark(name, ApplyResult.SkippedBookmark.Reason.EXCLUDED));
                    } else if (!Arrays.equals(marks.get(div), rnode)) {
                        move(moves, marks, div, marks.get(div), rnode);
                    }
                }
            }
        }
        for (ApplyJob.Placement pl : job.placements) {
            byte[] cur = marks.get(pl.name());
            if (cur != null && Arrays.equals(cur, pl.node())) {
                continue;
            }
            if (cur != null && !pl.force()) {
                int cr = dag.find(cur);
                int nr = dag.find(pl.node());
                if (cr >= 0 && nr >= 0 && !dag.isAncestor(cr, nr)) {
                    throw new TxnException(HgErrorKind.BOOKMARK, "bookmark would move to a non-descendant without force");
                }
            }
            if (dag.find(pl.node()) < 0) {
                throw new TxnException(HgErrorKind.UNKNOWN, "unknown revision for bookmark");
            }
            move(moves, marks, pl.name(), cur, pl.node());
        }
        if (pl != null) {
            for (PushLogic.BookmarkOp op : pl.bookmarkOps) {
                byte[] cur = marks.get(op.name());
                if (op.node() == null) {
                    if (cur != null) {
                        move(moves, marks, op.name(), cur, null);
                    } else {
                        // Deleting a name that is not in the repository also runs pretxnclose-bookmark and txnclose-bookmark and rewrites the bookmarks file in Mercurial
                        // The result list does not get it (nothing changed)
                        moves.add(new ApplyResult.BookmarkChange(op.name(), null, null));
                    }
                } else {
                    move(moves, marks, op.name(), cur, op.node()); // setting the same value also counts as an update
                }
            }
        }
        if (pl != null) {
            for (String name : pl.noopDeletes) {
                moves.add(new ApplyResult.BookmarkChange(name, null, null));
            }
            moves = byName(moves);
        }
        return new Plan(ph, changes, moves, skipped, fileChanged);
    }

    /**
     */
    private static List<ApplyResult.BookmarkChange> byName(List<ApplyResult.BookmarkChange> moves) {
        TreeMap<byte[], ApplyResult.BookmarkChange> m = new TreeMap<>(Arrays::compareUnsigned);
        for (ApplyResult.BookmarkChange c : moves) {
            m.merge(c.name().getBytes(StandardCharsets.UTF_8), c,
                    (first, last) -> new ApplyResult.BookmarkChange(first.name(), first.oldNode(), last.newNode()));
        }
        return new ArrayList<>(m.values());
    }

    private static boolean isNull(byte[] node) {
        for (byte b : node) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Suffix of a diverged bookmark name: the name among the receiving repository's {@code [paths]} whose value equals the source address (rules of {@link SourceAlias}). If several match,
     * the first by name bytes ({@code default} is not put first). null if none matches (a number is used).
     */
    private static @Nullable String sourceAlias(ApplyJob job) {
        if (job.sourceKey == null) {
            return null;
        }
        io.github.search5.hg4j.internal.config.ConfigSet cfg = job.repo.config().toConfigSet();
        java.nio.file.Path root = job.repo.layout().root();
        List<String> names = new ArrayList<>();
        for (String n : cfg.names("paths")) {
            String v = cfg.get("paths", n);
            // a value path://othername is that name's address (loops that point at each other are followed only a few times)
            for (int hop = 0; hop < 8 && v != null && v.startsWith("path://"); hop++) {
                v = cfg.get("paths", v.substring("path://".length()));
            }
            if (n.indexOf(':') < 0 && v != null && SourceAlias.matches(v, job.sourceKey, root)) {
                names.add(n);
            }
        }
        if (names.isEmpty()) {
            return null;
        }
        return names.stream().min(Comparator.comparing(
                (String n) -> n.getBytes(StandardCharsets.UTF_8), Arrays::compareUnsigned)).orElseThrow();
    }

    private static void move(List<ApplyResult.BookmarkChange> moves, TreeMap<String, byte[]> marks, String name,
            byte @Nullable [] old, byte @Nullable [] now) {
        if (now == null) {
            marks.remove(name);
        } else {
            marks.put(name, now);
        }
        moves.add(new ApplyResult.BookmarkChange(name, old, now));
    }

    /**
     * Builds the new {@code bookmarks} file text: existing entries plus the moves, sorted by name bytes.
     */
    private byte[] bookmarkFile(Ctx c, List<ApplyResult.BookmarkChange> moves) {
        TreeMap<byte[], byte[]> all = new TreeMap<>(Arrays::compareUnsigned);
        for (Bookmarks.Entry e : c.marks) {
            all.put(e.name(), e.node());
        }
        for (ApplyResult.BookmarkChange m : moves) {
            if (m.oldNode() == null && m.newNode() == null) {
                continue; // a deletion that changes nothing: only the hooks and a file rewrite happen
            }
            if (m.newNode() == null) {
                all.remove(m.name().getBytes(StandardCharsets.UTF_8));
            } else {
                all.put(m.name().getBytes(StandardCharsets.UTF_8), m.newNode());
            }
        }
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        all.forEach((name, node) -> {
            o.writeBytes(HEX.formatHex(node).getBytes(StandardCharsets.US_ASCII));
            o.write(' ');
            o.writeBytes(name);
            o.write('\n');
        });
        return o.toByteArray();
    }

    /** New {@code phaseroots}. */
    private static byte[] rootsFile(Ctx c, byte[] phase) {
        Dag dag = c.dag;
        return PhaseWriter.rootsFile(dag.count(), phase, dag::p1, dag::p2, dag::node);
    }
}
