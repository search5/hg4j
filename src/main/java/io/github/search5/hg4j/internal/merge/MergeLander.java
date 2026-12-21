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
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.changelog.Changelog;
import io.github.search5.hg4j.internal.commit.CommitRequests;
import io.github.search5.hg4j.internal.common.HgDates;
import io.github.search5.hg4j.internal.common.Whitespace;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.format.ChangesetCodec;
import io.github.search5.hg4j.internal.format.ChangesetData;
import io.github.search5.hg4j.internal.format.ExtraEntry;
import io.github.search5.hg4j.internal.format.FilelogText;
import io.github.search5.hg4j.internal.format.ManifestCodec;
import io.github.search5.hg4j.internal.format.ManifestEntry;
import io.github.search5.hg4j.internal.hooks.HookResult;
import io.github.search5.hg4j.internal.merge.MergeModel.Conflict;
import io.github.search5.hg4j.internal.merge.MergeModel.Ent;
import io.github.search5.hg4j.internal.merge.MergeModel.Plan;
import io.github.search5.hg4j.internal.merge.MergeModel.Refused;
import io.github.search5.hg4j.internal.merge.MergeModel.Res;
import io.github.search5.hg4j.internal.query.Bookmarks;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.revlog.NodeHash;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.txn.StoreLocks;
import io.github.search5.hg4j.internal.txn.Transaction;
import io.github.search5.hg4j.internal.txn.TxnHooks;
import io.github.search5.hg4j.internal.txn.WriteGuard;
import io.github.search5.hg4j.internal.write.BookmarkWriter;
import io.github.search5.hg4j.internal.write.PhaseWriter;
import io.github.search5.hg4j.internal.write.StoreWriter;
import io.github.search5.hg4j.internal.write.WriteSupport;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.internal.config.Extensions;
import io.github.search5.hg4j.internal.lfs.LfsObjectDir;
import io.github.search5.hg4j.internal.lfs.LfsPointer;
import io.github.search5.hg4j.internal.lfs.LfsTrack;
import io.github.search5.hg4j.internal.lfs.ObjectDir;
import io.github.search5.hg4j.internal.store.RequirementsFile;

/**
 * Computes and writes the changesets of a merge, a squash and a graft.
 *
 * <p>The computation never writes to the repository: new file revisions are kept as a pending list (see {@link Files}), and a
 * dry run performs exactly the same computation. A write request is one transaction.
 *
 * @apiNote Not thread safe per request; the static entry points keep no state between calls apart from a test-only heap
 *     probe. A write request holds both store locks from the start of {@link #run} until the transaction has ended; a dry
 *     run takes no lock and runs no hook.
 * @implNote The three modes share one pipeline: {@code Run.init} loads the repository state, {@code parentsMerge} or
 *     {@code graft} plans the tree merge and calls {@code build} per changeset, and {@code write} stores everything in a single
 *     {@link Transaction}. Nothing is made visible before that transaction commits.
 */
public final class MergeLander {
    private static final HexFormat HEX = HexFormat.of();
    private static final String ZERO = "0".repeat(40);
    private static final Comparator<byte[]> BYTES = Arrays::compareUnsigned;

    private MergeLander() {}

    /** What kind of changeset a request creates. */
    public enum Mode {
        /** A two-parent merge changeset. */
        MERGE,
        /** A single-parent changeset holding the result of merging another line, without recording its parent. */
        SQUASH,
        /** One changeset per source, each replayed on top of the destination. */
        GRAFT
    }

    /**
     * One merge, squash or graft request. All fields are plain inputs; byte fields are used as given and never re-encoded.
     * Fields that do not apply to the selected {@link #mode} are ignored.
     */
    public static final class Request {
        /** What to create; default {@link Mode#MERGE}. */
        public Mode mode = Mode.MERGE;
        /** Full 40-digit hex node of the first parent (merge and squash). */
        public String p1Hex = "";
        /** Full 40-digit hex node of the second parent (merge and squash). */
        public String p2Hex = "";
        /** Full 40-digit hex node of the changeset the sources are grafted onto (graft). */
        public String destHex = "";
        /** Full hex nodes of the graft sources, in the order they are applied; duplicates are dropped. */
        public List<String> sourceHexes = List.of();
        /** Hex node of an explicit merge base, or {@code null} to select the bases automatically. A graft accepts it for exactly one source. */
        public @Nullable String baseHex;
        /** Whether a merge with an ancestor or descendant of the other parent is allowed instead of refused. */
        public boolean allowAncestor;
        /** Whether the {@code .hgsigs} file is merged by taking the union of the lines. */
        public boolean unionHgsigs;
        /** Size limit for one input text of a line merge in bytes; the entry point passes {@code HgLimits.mergeFileMaxBytes}. */
        public long mergeFileMaxBytes = Files.MAX_TEXT;
        /** Line-count limit for one input text of a line merge; the entry point passes {@code HgLimits.mergeFileMaxLines}. */
        public long mergeFileMaxLines = Files.MAX_LINES;
        /** Graft only: whether a source that produces no change is skipped instead of creating an empty changeset. */
        public boolean skipEmpty;
        /** Graft only: whether the message gets a trailing {@code (grafted from <node>)} line. */
        public boolean logNote;
        /** Whether secret changesets may be named as inputs. */
        public boolean includeSecret;
        /** Whether to compute only. A dry run takes no lock, writes nothing and runs no hook. */
        public boolean dryRun;
        /** Committer name; required for a write unless the mode is graft, where {@code null} keeps the source's user. */
        public byte @Nullable [] user;
        /** Commit time in seconds since the epoch, or {@code null} for the current time (merge, squash) or the source's time (graft). */
        public @Nullable Long time;
        /** Time zone offset in seconds as stored in the changeset, used only with {@link #time}. */
        public int tz;
        /** Commit message; required for a write unless the mode is graft. */
        public byte @Nullable [] message;
        /** Named branch of the new changeset, or {@code null} to keep the first parent's branch. Not used by graft. */
        public byte @Nullable [] branch;
        /** Extra changeset metadata entries added to every new changeset (a graft refuses {@code source} and {@code intermediate-source}). */
        public List<CommitRequests.ExtraItem> extra = List.of();
        /** Label written after the first conflict marker line ({@code <<<<<<<}); must not contain LF, CR or NUL. */
        public byte[] labelOurs = "working copy".getBytes(StandardCharsets.US_ASCII);
        /** Label written after the last conflict marker line ({@code >>>>>>>}); must not contain LF, CR or NUL. */
        public byte[] labelTheirs = "merge rev".getBytes(StandardCharsets.US_ASCII);
        /** Bookmark to move to the new changeset, or {@code null} for none. Trimmed in place when the request runs. */
        public byte @Nullable [] bookmark;
        /** What the bookmark must look like when the request runs; a mismatch is refused as {@code CONCURRENT}. */
        public CommitRequests.BookmarkExpectation expected = new CommitRequests.BookmarkExpectation.Unchecked();
        /** Whether the new changesets and all their ancestors become public. */
        public boolean publish;
        /** Requested phase name ({@code public}, {@code draft}, {@code secret} or the digits 0 to 2), or {@code null} for {@code phases.new-commit}. */
        public @Nullable String phase;
        /** Application hooks to run, or {@code null} for none. */
        public @Nullable HgHooks hooks;
        /** How long to wait for the store locks in milliseconds. */
        public long lockWaitMillis;
        /** Polled between steps; returning {@code true} aborts the request as {@code CANCELLED}. May be {@code null}. */
        public @Nullable BooleanSupplier cancelled;
        /** Access to LFS objects, or {@code null} to use the repository's local object directory. */
        public @Nullable LfsObjectAccess lfs;
    }

    /** Overall outcome of a request. */
    public enum Status {
        /** At least one changeset was (or, in a dry run, would be) created or found to exist already. */
        CREATED,
        /** The merge has conflicts; nothing was written. */
        CONFLICT,
        /** There is nothing to create. */
        NOCHANGE
    }

    /**
     * One changeset that was created, or that a dry run would create.
     *
     * @param sourceHex the graft source's node, or {@code null} for a merge or squash
     * @param nodeHex the new changeset's node, or {@code null} for a dry run that lacked a user or message
     * @param alreadyExisted whether a changeset with this node already existed in the store
     * @param empty whether the changeset lists no changed files
     * @param phaseName the resulting phase name ({@code public}, {@code draft} or {@code secret})
     */
    public record Step(@Nullable String sourceHex, @Nullable String nodeHex, boolean alreadyExisted, boolean empty, String phaseName) {}

    /**
     * A graft source that was not applied.
     *
     * @param sourceHex the source's node
     * @param reason {@code merge}, {@code ancestor} or {@code grafted}
     */
    public record Skipped(String sourceHex, String reason) {}

    /** Outcome of a request. The fields are filled as far as the request got. */
    public static final class Result {
        /** Overall outcome. */
        public Status status = Status.CREATED;
        /** The changesets created, in creation order. */
        public List<Step> steps = new ArrayList<>();
        /** Graft sources that were skipped, with the reason. */
        public List<Skipped> skipped = new ArrayList<>();
        /** Graft sources whose result was empty. */
        public List<String> emptySources = new ArrayList<>();
        /** The conflicts when {@link #status} is {@link Status#CONFLICT}. */
        public List<Conflict> conflicts = new ArrayList<>();
        /** Graft only: the source at which a conflict stopped the run. */
        public @Nullable String blockedHex;
        /** Graft only: the sources after {@link #blockedHex} that were not processed. */
        public List<String> unprocessed = new ArrayList<>();
        /** The bookmark moves made by the write. */
        public List<CommitRequests.BookmarkMove> bookmarkMoves = new ArrayList<>();
        /** Whether the write made changesets public because of {@link Request#publish}. */
        public boolean published;
        /** Whether the store was changed at all (new changesets, phase roots or bookmarks). */
        public boolean written;
        /** The tree merge used for the request; gives access to file contents of the plan. */
        public @Nullable TreeMerge tree;
        /** The last merge plan computed, including conflicts. */
        public @Nullable Plan plan;
        /** Whether a squash or merge found that the result equals the first parent. */
        public boolean noChange;
    }

    private static String hex(byte[] node) {
        return HEX.formatHex(node);
    }

    /**
     * Result of a tree merge: the computed plan and the reader for file contents. Nothing is written to the repository.
     *
     * @param plan the merge plan
     * @param tree the tree merge that can produce the contents the plan refers to
     */
    public record TreeResult(Plan plan, TreeMerge tree) {}

    /**
     * Computes a tree merge of two changesets without writing anything.
     *
     * @param repo the open repository
     * @param oursHex full hex node of the first side
     * @param theirsHex full hex node of the second side
     * @param baseHex full hex node of the base; {@code null} selects the bases automatically, forty zeros means an empty tree
     * @param includeSecret whether secret changesets may be named
     * @param union whether {@code .hgsigs} is merged by line union
     * @param labelOurs conflict marker label of the first side
     * @param labelTheirs conflict marker label of the second side
     * @param cancelled polled during the merge, may be {@code null}
     * @param lfs LFS object access, or {@code null} for the local object directory
     * @param mergeFileMaxBytes size limit of one line-merge input in bytes
     * @param mergeFileMaxLines line limit of one line-merge input
     * @return the plan and the tree merge
     * @throws IOException on I/O failure or an unreadable repository
     * @apiNote Takes no lock and writes nothing. An ancestor relation between the two sides is not refused. Out of memory is
     *     reported as a refusal of kind {@code RESOURCE}, cancellation as {@code CANCELLED}, a marker label with a line break
     *     or NUL as {@code CONFIG}, an unknown revision as {@code UNKNOWN} and a hidden one as {@code HIDDEN}.
     */
    public static TreeResult tree(OpenRepo repo, String oursHex, String theirsHex, @Nullable String baseHex, boolean includeSecret,
            boolean union, byte[] labelOurs, byte[] labelTheirs, @Nullable BooleanSupplier cancelled, @Nullable LfsObjectAccess lfs,
            long mergeFileMaxBytes, long mergeFileMaxLines)
            throws IOException {
        Request q = new Request();
        q.includeSecret = includeSecret;
        q.unionHgsigs = union;
        q.labelOurs = labelOurs;
        q.labelTheirs = labelTheirs;
        q.cancelled = cancelled;
        q.lfs = lfs;
        q.mergeFileMaxBytes = mergeFileMaxBytes;
        q.mergeFileMaxLines = mergeFileMaxLines;
        q.dryRun = true;
        checkLabels(labelOurs, labelTheirs);
        Run r = new Run(repo, q, null);
        try {
            return r.tree(oursHex, theirsHex, baseHex);
        } catch (OutOfMemoryError e) {
            throw refuse(HgErrorKind.RESOURCE, "out of memory: the tree merge was not computed");
        } catch (java.util.concurrent.CancellationException e) {
            throw refuse(HgErrorKind.CANCELLED, "cancelled");
        }
    }

    private static Refused refuse(HgErrorKind kind, String msg) {
        return new Refused(kind, msg);
    }

    // ------------------------------------------------------------------ execution

    /**
     * Test injection point. Names the stage at which {@link #heapProbe} throws an {@link OutOfMemoryError}: {@code "plan"} when
     * the merge computation starts, {@code "write"} right after a file revision is written, {@code "manifest"} after the manifest,
     * {@code "changelog"} after the changeset, {@code "hook"} just before the hooks run. A real heap shortage takes the same path
     * and becomes a {@code RESOURCE} refusal.
     */
    static volatile String injectHeapExhaustion;

    private static void heapProbe(String stage) {
        if (stage.equals(injectHeapExhaustion)) {
            throw new OutOfMemoryError("injected " + stage);
        }
    }

    /**
     * Runs a merge, squash or graft request.
     *
     * @param repo the open repository
     * @param q the request
     * @return the outcome; conflicts and empty results are reported in the result, not thrown
     * @throws IOException on I/O failure
     * @apiNote A write takes both store locks (waiting up to {@link Request#lockWaitMillis}), checks the write guard,
     *     discards cached repository state and then runs in one transaction. A dry run takes no lock and runs no hook.
     *     Invalid inputs, an unknown or hidden revision, a failed bookmark expectation and a rejecting hook are refused with
     *     the matching {@code HgErrorKind}. Out of memory is reported as {@code RESOURCE} instead of an {@link OutOfMemoryError}
     *     even for inputs within the size limits; cancellation, including cancellation in the middle of a line merge, is
     *     reported as {@code CANCELLED}. In both cases the locks are released and the repository is as before the call
     *     (an open transaction is rolled back).
     */
    public static Result run(OpenRepo repo, Request q) throws IOException {
        try {
            return runUnguarded(repo, q);
        } catch (OutOfMemoryError e) {
            throw refuse(HgErrorKind.RESOURCE, "out of memory: the merge was not applied");
        } catch (java.util.concurrent.CancellationException e) {
            // cancelled during a line merge: the transaction is already rolled back and the locks are released
            throw refuse(HgErrorKind.CANCELLED, "cancelled");
        }
    }

    private static Result runUnguarded(OpenRepo repo, Request q) throws IOException {
        checkInputs(q);
        if (q.dryRun) {
            return new Run(repo, q, null).execute();
        }
        TxnHooks hooks = new TxnHooks(WriteSupport.runner(repo, q.hooks), Map.of(), new io.github.search5.hg4j.internal.hooks.HookLog()).forOperation(switch (q.mode) {
            case MERGE -> io.github.search5.hg4j.OperationKind.MERGE;
            case SQUASH -> io.github.search5.hg4j.OperationKind.SQUASH;
            case GRAFT -> io.github.search5.hg4j.OperationKind.GRAFT;
        }).withCancel(q.cancelled);
        try (StoreLocks locks = StoreLocks.acquire(repo.layout(), q.lockWaitMillis, hooks)) {
            WriteGuard.check(repo.layout(), locks.brokeStale());
            repo.invalidateState();
            return new Run(repo, q, hooks).execute();
        }
    }

    /**
     * Rejects conflict marker labels that contain LF, CR or NUL.
     *
     * @implNote A label is written verbatim into a single marker line, so a line break or NUL would break the line structure of
     *     the conflict text. Mercurial builds its labels itself and has no such input; this library refuses it with kind
     *     {@code CONFIG}.
     */
    private static void checkLabels(byte[] ours, byte[] theirs) {
        for (byte[] l : new byte[][] {ours, theirs}) {
            if (l == null) {
                continue;
            }
            for (byte b : l) {
                if (b == '\n' || b == '\r' || b == 0) {
                    throw refuse(HgErrorKind.CONFIG, "a marker label must not contain a line break or a NUL byte");
                }
            }
        }
    }

    private static void checkInputs(Request q) {
        checkLabels(q.labelOurs, q.labelTheirs);
        if (q.mode == Mode.GRAFT) {
            for (CommitRequests.ExtraItem x : q.extra) {
                // source and intermediate-source are written by the graft itself and decide later skip checks, so they are not accepted
                String k = new String(x.key(), StandardCharsets.UTF_8);
                if (!x.acceptable() || k.equals("source") || k.equals("intermediate-source")) {
                    throw refuse(HgErrorKind.EXTRA, "invalid extra key");
                }
            }
            if (q.user != null) {
                checkUser(q.user);
            }
            if (q.time != null) {
                checkDate(q.time, q.tz);
            }
            return;
        }
        for (CommitRequests.ExtraItem x : q.extra) {
            if (!x.acceptable()) {
                throw refuse(HgErrorKind.EXTRA, "invalid extra key");
            }
        }
        if (q.branch != null) {
            checkBranchName(q.branch);
        }
        if (!q.dryRun && q.user == null) {
            throw refuse(HgErrorKind.USER, "a user is required");
        }
        if (!q.dryRun && q.message == null) {
            throw refuse(HgErrorKind.MESSAGE, "a message is required");
        }
        // everything that was given is validated, so a dry run refuses exactly what the real run refuses
        if (q.user != null) {
            checkUser(q.user);
        }
        if (q.message != null && Whitespace.trim(q.message).length == 0) {
            throw refuse(HgErrorKind.MESSAGE, "empty commit message");
        }
        if (q.time != null) {
            checkDate(q.time, q.tz);
        }
    }

    private static String checkBranchName(byte[] raw) {
        byte[] n = Whitespace.trim(raw);
        String s = new String(n, StandardCharsets.UTF_8);
        boolean bad = n.length == 0 || s.equals("tip") || s.equals("null") || s.equals(".") || s.matches("[+-]?[0-9]+");
        for (byte b : n) {
            bad |= b == ':' || b == '\n' || b == '\r' || b == 0;
        }
        if (bad) {
            throw refuse(HgErrorKind.BRANCH, "invalid branch name");
        }
        return s;
    }

    private static void checkUser(byte[] raw) {
        byte[] user = Whitespace.trim(raw);
        if (user.length == 0) {
            throw refuse(HgErrorKind.USER, "empty username");
        }
        for (byte b : user) {
            if (b == '\n') {
                throw refuse(HgErrorKind.USER, "username contains a newline");
            }
            if (b == 0) {
                throw refuse(HgErrorKind.USER, "username contains a NUL character");
            }
        }
    }

    private static void checkDate(long time, int tz) {
        try {
            HgDates.checkStored(time, tz);
        } catch (IllegalArgumentException e) {
            throw refuse(HgErrorKind.DATE, e.getMessage());
        }
    }

    /** A new file revision to be written: its hash, parents and how to obtain the stored text. */
    private record NewRev(String path, String node, java.util.function.Supplier<byte[]> text, @Nullable String p1, @Nullable String p2,
            @Nullable LfsStore lfs, @Nullable StreamedText streamed) {}

    /** Stored text (including the metadata header) of a new file revision that is streamed instead of held in memory, and its length. */
    private record StreamedText(io.github.search5.hg4j.internal.write.TextSource source, long length) {}

    /** A new file revision stored through LFS: when written, the content is obtained again, put into the object directory, and the pointer becomes the stored text. */
    private record LfsStore(java.util.function.Supplier<byte[]> content, io.github.search5.hg4j.internal.write.@Nullable TextSource opener,
            byte @Nullable [] copyPath, @Nullable String copyRev) {}

    /** Everything needed to write one computed changeset. */
    private static final class Built {
        String nodeHex;
        String manifestHex;
        byte[] manifestText;
        @Nullable String manifestP1;
        @Nullable String manifestP2;
        boolean reuseManifest;
        byte[] changesetText;
        String p1Hex;
        String p2Hex;
        List<NewRev> fileRevs = new ArrayList<>();
        Set<String> createdPaths = new TreeSet<>();
        String sourceHex;
        boolean empty;
        boolean noChange;
        int phase;
        /** Phase requested for the new changeset ({@code phases.new-commit} or the request's phase), before taking the maximum with the parents' phases. When it is public, no phase hook fires. */
        int target;
        TreeMap<String, Ent> tree;
    }

    /** State and steps of one request: load state, plan, build the changesets, write. */
    private static final class Run {
        /** Builds the context that the application's {@code PRE_COMMIT_CHANGESET} hook receives. */
        io.github.search5.hg4j.hooks.CommitContext hookContext(java.util.function.Supplier<io.github.search5.hg4j.api.Hg> view,
                Map<String, String> env, Built b, List<BookmarkChange> moves) throws IOException {
            ChangesetData cd = ChangesetCodec.parse(b.changesetText);
            String branch = "default";
            for (ExtraEntry x : cd.extra()) {
                if (new String(x.key(), StandardCharsets.US_ASCII).equals("branch")) {
                    branch = new String(x.value(), StandardCharsets.UTF_8);
                }
            }
            List<io.github.search5.hg4j.BookmarkMove> bm = new ArrayList<>();
            for (BookmarkChange m : moves) {
                bm.add(new io.github.search5.hg4j.BookmarkMove(new String(m.name(), StandardCharsets.UTF_8),
                        m.oldHex() == null ? null : io.github.search5.hg4j.NodeId.fromHex(m.oldHex()),
                        m.newHex() == null ? null : io.github.search5.hg4j.NodeId.fromHex(m.newHex())));
            }
            io.github.search5.hg4j.OperationKind kind = switch (q.mode) {
                case MERGE -> io.github.search5.hg4j.OperationKind.MERGE;
                case SQUASH -> io.github.search5.hg4j.OperationKind.SQUASH;
                case GRAFT -> io.github.search5.hg4j.OperationKind.GRAFT;
            };
            return io.github.search5.hg4j.internal.hooks.CommitContexts.of(view, env, b.nodeHex, b.p1Hex, b.p2Hex, branch,
                    new String(cd.user(), StandardCharsets.UTF_8), kind, bm, List.of(), null);
        }

        final OpenRepo repo;
        final Request q;
        final @Nullable TxnHooks hooks;
        RepoState st;
        Revlog cl;
        Changelog changelog;
        Files files;
        TreeMerge tm;
        TreeMerge.Options opt;
        boolean incl;
        final Result res = new Result();
        /** Changesets whose contents this request reads (inputs and merge bases); used to name the changeset that a missing LFS object belongs to. */
        private final Set<Integer> involved = new LinkedHashSet<>();

        Run(OpenRepo repo, Request q, @Nullable TxnHooks hooks) {
            this.repo = repo;
            this.q = q;
            this.hooks = hooks;
            this.incl = q.includeSecret;
        }

        void cancelCheck() {
            if (q.cancelled != null && q.cancelled.getAsBoolean()) {
                throw refuse(HgErrorKind.CANCELLED, "cancelled");
            }
        }

        /** Runs the request; a refusal for missing LFS objects is first attributed to the changeset that holds them. */
        Result execute() throws IOException {
            try {
                return executeInputs();
            } catch (MergeModel.Refused x) {
                throw attributed(x);
            }
        }

        private MergeModel.Refused attributed(MergeModel.Refused x) throws IOException {
            List<MergeModel.Refused.Missing> missing = x.missing();
            for (int i = 0; i < missing.size(); i++) {
                MergeModel.Refused.Missing m = missing.get(i);
                for (int r : involved) {
                    MergeModel.Refused.Missing there = files.missingOf(files.manifest(r).get(m.path()));
                    if (there != null && java.util.Objects.equals(there.oid(), m.oid())) {
                        missing.set(i, new MergeModel.Refused.Missing(m.path(), m.oid(), m.size(), hex(cl.node(r))));
                        break;
                    }
                }
            }
            return x;
        }

        private Result executeInputs() throws IOException {
            init();
            checkBookmarkExpectation();
            List<Built> built = q.mode == Mode.GRAFT ? graft() : parentsMerge();
            if (res.status != Status.CREATED) {
                return res;
            }
            if (built.isEmpty()) {
                res.status = Status.NOCHANGE;
                return res;
            }
            for (Built b : built) {
                // a node that would be created but already exists hidden is refused, in a dry run too
                int existing = b.nodeHex == null ? -1 : cl.find(HEX.parseHex(b.nodeHex));
                if (existing >= 0 && st.isHidden(existing)) {
                    throw refuse(HgErrorKind.HIDDEN, io.github.search5.hg4j.internal.query.HiddenText.message(st, existing, b.nodeHex, incl));
                }
            }
            if (q.dryRun) {
                for (Built b : built) {
                    res.steps.add(new Step(b.sourceHex, b.nodeHex, b.nodeHex != null && cl.find(HEX.parseHex(b.nodeHex)) >= 0, b.empty, PhaseWriter.phaseName(b.phase)));
                }
                return res;
            }
            write(built);
            return res;
        }

        TreeResult tree(String oursHex, String theirsHex, @Nullable String baseHex) throws IOException {
            try {
                return treeInputs(oursHex, theirsHex, baseHex);
            } catch (MergeModel.Refused x) {
                throw attributed(x);
            }
        }

        private TreeResult treeInputs(String oursHex, String theirsHex, @Nullable String baseHex) throws IOException {
            init();
            int a = resolve(oursHex);
            int c = resolve(theirsHex);
            List<Integer> bases;
            if (baseHex == null) {
                try {
                    bases = MergeSettings.selectBases(st, repo.config(), a, c);
                } catch (io.github.search5.hg4j.errors.HgRepositoryException e) {
                    throw new IOException(e);
                }
            } else if (baseHex.equals(ZERO)) {
                bases = List.of();
            } else {
                bases = List.of(resolve(baseHex));
            }
            heapProbe("plan");
            involved.addAll(bases);
            return new TreeResult(tm.merge(a, c, bases), tm);
        }

        void init() throws IOException {
            st = RepoState.of(repo);
            cl = st.revlog();
            changelog = st.changelog();
            files = new Files(st, q.lfs != null ? q.lfs : LfsObjectAccess.local(repo.lfsObjectsDir()));
            opt = new TreeMerge.Options();
            try {
                opt.followCopies = MergeSettings.followCopies(repo.config());
            } catch (io.github.search5.hg4j.errors.HgRepositoryException e) {
                throw new IOException(e);
            }
            opt.unionHgsigs = q.unionHgsigs;
            opt.mergeFileMaxBytes = q.mergeFileMaxBytes;
            opt.mergeFileMaxLines = q.mergeFileMaxLines;
            opt.labelOurs = q.labelOurs;
            opt.labelTheirs = q.labelTheirs;
            opt.cancelled = q.cancelled;
            tm = new TreeMerge(files, opt);
            res.tree = tm;
        }

        // -------------------------------------------------------------- input resolution

        int resolve(String hex) throws IOException {
            byte[] node;
            try {
                node = hex.length() == 40 ? HEX.parseHex(hex) : null;
            } catch (IllegalArgumentException e) {
                node = null;
            }
            int r = node == null ? -1 : cl.find(node);
            if (r < 0) {
                throw refuse(HgErrorKind.UNKNOWN, "unknown revision");
            }
            if (st.isHidden(r)) {
                throw refuse(HgErrorKind.HIDDEN, io.github.search5.hg4j.internal.query.HiddenText.message(st, r, hex, incl));
            }
            if (!st.isVisibleSecretAxis(r, incl)) {
                throw refuse(HgErrorKind.UNKNOWN, "unknown revision");
            }
            involved.add(r);
            return r;
        }

        Bookmarks.@Nullable Entry bookmark(byte[] name) {
            for (Bookmarks.Entry e : st.bookmarks()) {
                if (Arrays.equals(e.name(), name)) {
                    return e;
                }
            }
            return null;
        }

        /**
         * Checks the bookmark expectation before anything is computed. A mismatch is {@code CONCURRENT}; a bookmark that does not
         * exist is accepted only when the request expects it to be absent, and then its name is validated.
         */
        void checkBookmarkExpectation() throws IOException {
            if (q.bookmark == null) {
                return;
            }
            q.bookmark = Whitespace.trim(q.bookmark);
            Bookmarks.Entry cur = bookmark(q.bookmark);
            CommitRequests.BookmarkExpectation x = q.expected;
            if (x instanceof CommitRequests.BookmarkExpectation.Absent && cur != null
                    || x instanceof CommitRequests.BookmarkExpectation.At at && (cur == null || !hex(cur.node()).equals(at.hex()))) {
                throw refuse(HgErrorKind.CONCURRENT, "the bookmark was moved by another request");
            }
            if (cur != null) {
                return;
            }
            if (!(x instanceof CommitRequests.BookmarkExpectation.Absent)) {
                throw refuse(HgErrorKind.BOOKMARK, "the bookmark does not exist");
            }
            try {
                BookmarkWriter.checkName(q.bookmark, branchNames());
            } catch (io.github.search5.hg4j.internal.txn.TxnException e) {
                throw refuse(HgErrorKind.BOOKMARK, e.getMessage());
            }
        }

        /** Named branches of all visible changesets. */
        private Set<String> branchNames() throws IOException {
            Set<String> out = new java.util.HashSet<>();
            for (int r : st.visibleRevsSecretAxis(incl)) {
                out.add(Changelog.branchOf(changelog.read(r)));
            }
            return out;
        }

        // -------------------------------------------------------------- merge and squash

        /**
         * Plans a merge or squash of {@code p1Hex} and {@code p2Hex}.
         *
         * @implNote Refuses merging a changeset with itself or with its own ancestor ({@code ANCESTOR}) and, on the same branch,
         *     a descendant ({@code NOTHING}) unless {@code allowAncestor} is set. A branch name other than the parents' branches
         *     that already exists is refused; there is no force input. Conflicts end the run with {@link Status#CONFLICT}
         *     and no changeset; a squash that changes nothing ends with {@link Status#NOCHANGE}.
         */
        List<Built> parentsMerge() throws IOException {
            int p1 = resolve(q.p1Hex);
            int p2 = resolve(q.p2Hex);
            if (p1 == p2) {
                throw refuse(HgErrorKind.ANCESTOR, "cannot merge with itself");
            }
            BitSet anc1 = io.github.search5.hg4j.internal.query.Query.ancestors(cl, p1);
            BitSet anc2 = io.github.search5.hg4j.internal.query.Query.ancestors(cl, p2);
            if (!q.allowAncestor) {
                if (anc1.get(p2)) {
                    throw refuse(HgErrorKind.ANCESTOR, "merging with an ancestor has no effect");
                }
                if (anc2.get(p1) && Changelog.branchOf(changelog.read(p1)).equals(Changelog.branchOf(changelog.read(p2)))) {
                    throw refuse(HgErrorKind.NOTHING, "nothing to merge");
                }
            }
            if (q.branch != null) {
                // an existing branch name that is not one of the parents' branches is refused (there is no force input)
                String name = checkBranchName(q.branch);
                if (!name.equals(Changelog.branchOf(changelog.read(p1))) && !name.equals(Changelog.branchOf(changelog.read(p2)))
                        && branchNames().contains(name)) {
                    throw refuse(HgErrorKind.BRANCH, "a branch of the same name already exists");
                }
            }
            List<Integer> bases;
            if (q.baseHex != null) {
                bases = List.of(resolve(q.baseHex));
            } else {
                try {
                    bases = MergeSettings.selectBases(st, repo.config(), p1, p2);
                } catch (io.github.search5.hg4j.errors.HgRepositoryException e) {
                    throw new IOException(e);
                }
            }
            heapProbe("plan");
            involved.addAll(bases);
            Plan plan = tm.merge(p1, p2, bases);
            res.plan = plan;
            if (!plan.conflicts.isEmpty()) {
                res.status = Status.CONFLICT;
                res.conflicts = plan.conflicts;
                return List.of();
            }
            Built b = build(plan, p1, p2, -1, null, null);
            if (q.mode == Mode.SQUASH && b.noChange) {
                res.noChange = true;
                res.status = Status.NOCHANGE;
                return List.of();
            }
            return List.of(b);
        }

        // -------------------------------------------------------------- graft

        /**
         * Plans a graft of the sources onto the destination, one changeset per source.
         *
         * @implNote Each source is merged against its first parent (or the explicit base) into the tree produced by the
         *     previous source, so the chain is computed sequentially; the manifest tree and phase of the previous result are
         *     carried over in {@code GraftCtx}. The first conflict stops the run: the blocked source and the sources after it are
         *     recorded in the result. When the first source is an ancestor of the destination, deletions become
         *     add-instead-of-delete conflicts. In a dry run the manifest text and file revisions of each step are dropped at once
         *     so the memory use does not grow with the number of sources.
         */
        List<Built> graft() throws IOException {
            if (q.sourceHexes.isEmpty()) {
                throw refuse(HgErrorKind.EMPTY, "no source changesets");
            }
            int dest = resolve(q.destHex);
            List<Integer> sources = new ArrayList<>();
            Set<Integer> seen = new LinkedHashSet<>();
            for (String h : q.sourceHexes) {
                int r = resolve(h);
                if (seen.add(r)) {
                    sources.add(r);
                }
            }
            Integer baseRev = null;
            if (q.baseHex != null) {
                if (sources.size() != 1) {
                    throw refuse(HgErrorKind.CONFIG, "a base needs exactly one source");
                }
                baseRev = resolve(q.baseHex);
                if (baseRev.equals(sources.get(0))) {
                    // Mercurial 7.2 refuses an explicit base equal to the source ("merging with a working directory ancestor has no effect")
                    throw refuse(HgErrorKind.ANCESTOR, "merging with an ancestor has no effect: the base is the source");
                }
            } else {
                filterSkipped(dest, sources);
            }
            if (sources.isEmpty()) {
                res.status = Status.NOCHANGE;
                return List.of();
            }
            List<Built> out = new ArrayList<>();
            TreeMap<String, Ent> cur = files.manifest(dest);
            String curNode = hex(cl.node(dest));
            String curManifest = changelog.read(dest).manifest();
            int curPhase = st.phases()[dest];
            String curBranch = Changelog.branchOf(changelog.read(dest));
            for (int i = 0; i < sources.size(); i++) {
                cancelCheck();
                int s = sources.get(i);
                int base = baseRev != null ? baseRev : cl.p1(s);
                TreeMap<String, Ent> theirs = files.manifest(s);
                if (base >= 0) {
                    involved.add(base);
                }
                Plan plan;
                heapProbe("plan");
                try {
                    plan = tm.merge(cur, theirs, base < 0 ? List.of() : List.of(base), dest, s);
                } catch (MergeModel.Refused x) {
                    throw blocked(x, sources, i);
                }
                if (i == 0 && io.github.search5.hg4j.internal.query.Query.ancestors(cl, s).get(dest)) {
                    plan.addInsteadOfDeleteConflicts();
                }
                res.plan = plan;
                if (!plan.conflicts.isEmpty()) {
                    res.status = Status.CONFLICT;
                    res.conflicts = plan.conflicts;
                    res.blockedHex = hex(cl.node(s));
                    for (int j = i + 1; j < sources.size(); j++) {
                        res.unprocessed.add(hex(cl.node(sources.get(j))));
                    }
                    return List.of();
                }
                GraftCtx g = new GraftCtx(curNode, curManifest, curPhase, curBranch, cur);
                Built b;
                try {
                    b = build(plan, -1, -1, s, g, theirs);
                } catch (MergeModel.Refused x) {
                    throw blocked(x, sources, i);
                }
                if (b.empty && q.skipEmpty) {
                    res.emptySources.add(hex(cl.node(s)));
                    continue;
                }
                if (b.empty) {
                    res.emptySources.add(hex(cl.node(s)));
                }
                if (q.dryRun) {
                    // a dry run writes nothing, so do not accumulate per processed source
                    b.manifestText = null;
                    b.fileRevs.clear();
                }
                out.add(b);
                cur = b.tree;
                b.tree = null;
                curNode = b.nodeHex;
                curManifest = b.manifestHex;
                curPhase = b.phase;
            }
            if (out.isEmpty()) {
                res.status = Status.NOCHANGE;
            }
            return out;
        }

        /** Attaches the blocked source and the unprocessed sources to a missing-LFS-object refusal; other refusals pass through unchanged. */
        private MergeModel.Refused blocked(MergeModel.Refused x, List<Integer> sources, int i) {
            if (x.kind() == HgErrorKind.LFS_MISSING) {
                x.blockedSourceHex = hex(cl.node(sources.get(i)));
                for (int j = i + 1; j < sources.size(); j++) {
                    x.unprocessedHex.add(hex(cl.node(sources.get(j))));
                }
            }
            return x;
        }

        record GraftCtx(String parentHex, String manifestHex, int phase, String branch, TreeMap<String, Ent> tree) {}

        /**
         * Removes sources that must not be grafted and records why: merge changesets ({@code merge}), ancestors of the
         * destination ({@code ancestor}) and sources already grafted into the destination's history ({@code grafted}, found through the
         * {@code source} extra of its ancestors).
         */
        void filterSkipped(int dest, List<Integer> sources) throws IOException {
            BitSet anc = io.github.search5.hg4j.internal.query.Query.ancestors(cl, dest);
            Set<String> grafted = new java.util.HashSet<>();
            Set<String> srcNodes = new java.util.HashSet<>();
            for (int r = anc.nextSetBit(0); r >= 0; r = anc.nextSetBit(r + 1)) {
                srcNodes.add(hex(cl.node(r)));
                for (ExtraEntry e : changelog.read(r).extra()) {
                    if (Arrays.equals(e.key(), "source".getBytes(StandardCharsets.US_ASCII))) {
                        grafted.add(new String(e.value(), StandardCharsets.ISO_8859_1));
                    }
                }
            }
            List<Integer> keep = new ArrayList<>();
            for (int s : sources) {
                String sh = hex(cl.node(s));
                if (cl.p2(s) >= 0) {
                    res.skipped.add(new Skipped(sh, "merge"));
                } else if (anc.get(s)) {
                    res.skipped.add(new Skipped(sh, "ancestor"));
                } else {
                    String src = null;
                    for (ExtraEntry e : changelog.read(s).extra()) {
                        if (Arrays.equals(e.key(), "source".getBytes(StandardCharsets.US_ASCII))) {
                            src = new String(e.value(), StandardCharsets.ISO_8859_1);
                        }
                    }
                    if (grafted.contains(sh) || src != null && (srcNodes.contains(src) || grafted.contains(src))) {
                        res.skipped.add(new Skipped(sh, "grafted"));
                    } else {
                        keep.add(s);
                    }
                }
            }
            sources.clear();
            sources.addAll(keep);
        }

        // -------------------------------------------------------------- building a changeset (computation)

        /** Collects a missing-LFS-object refusal of {@code newRevision}, together with the missing objects of all given inputs; any other refusal is rethrown. */
        private void noteMissing(MergeModel.Refused thrown, java.util.Map<String, MergeModel.Refused.Missing> into, @Nullable Ent... ents)
                throws IOException {
            if (thrown.kind() != HgErrorKind.LFS_MISSING) {
                throw thrown;
            }
            for (MergeModel.Refused.Missing m : thrown.missing()) {
                into.put(m.path() + "\0" + m.oid(), m);
            }
            for (Ent e : ents) {
                MergeModel.Refused.Missing m = files.missingOf(e);
                if (m != null) {
                    into.put(m.path() + "\0" + m.oid(), m);
                }
            }
        }

        /**
         * Builds the manifest, file list, changeset text and node of one new changeset from a conflict-free plan.
         *
         * @param p1 first parent revision of a merge or squash, {@code -1} for a graft
         * @param p2 second parent of a merge; {@code -1} for a graft; a squash uses it only for the computation
         * @param src graft source revision, otherwise {@code -1}
         * @implNote The changed-file list differs by mode. A merge lists files with a new revision, files that exist on neither
         *     side, flag changes, and deleted files unless the deletion equals every lowest common ancestor and the other side
         *     did not have the file. A squash or graft lists every file that differs from the first parent. The manifest
         *     node is reused when nothing is listed and the manifest is unchanged. The node is left {@code null} in a dry run
         *     that lacks a user or message. Extras are sorted by key and file names by bytes. A graft adds {@code source} (or
         *     {@code source} plus {@code intermediate-source} when the source was itself grafted) and a non-default branch.
         */
        Built build(Plan plan, int p1, int p2, int src, @Nullable GraftCtx g, @Nullable TreeMap<String, Ent> theirsTree)
                throws IOException {
            Built b = new Built();
            java.util.Map<String, MergeModel.Refused.Missing> lfsAll = new java.util.TreeMap<>();
            trackPlan = plan;
            lfsTrack = null;
            Mode mode = q.mode;
            java.util.SortedMap<String, Ent> ours = plan.ours;
            squashAnc = null;
            if (mode == Mode.SQUASH && p1 >= 0 && p2 >= 0 && io.github.search5.hg4j.internal.query.Query.ancestors(cl, p2).get(p1)
                    && Changelog.branchOf(changelog.read(p1)).equals(Changelog.branchOf(changelog.read(p2)))) {
                // squash of an ancestor: the copy record of a new name is found by walking p2's history back to a name present in p1
                squashAnc = io.github.search5.hg4j.internal.query.Query.ancestors(cl, p1);
            }
            TreeMap<String, Ent> result = new TreeMap<>(ours);
            TreeMap<String, Ent> theirs = theirsTree != null ? theirsTree : files.manifest(p2);
            Set<String> newRevPaths = b.createdPaths;
            String firstParent = g != null ? g.parentHex() : hex(cl.node(p1));
            b.p1Hex = firstParent;
            b.p2Hex = mode == Mode.MERGE ? hex(cl.node(p2)) : ZERO;
            for (Map.Entry<String, Res> e : plan.changes.entrySet()) {
                cancelCheck();
                String path = e.getKey();
                Res r = e.getValue();
                switch (r.type) {
                    case ABSENT -> result.remove(path);
                    case ENTRY -> {
                        Ent o = ours.get(path);
                        if (mode != Mode.MERGE && (o == null || !o.node().equals(r.entry.node()))) {
                            Res take = Res.takeOf(r.entry, r.flag);
                            try {
                                result.put(path, newRevision(mode, path, take, o, g, b));
                            } catch (MergeModel.Refused x) {
                                noteMissing(x, lfsAll, r.entry, o);
                            }
                        } else {
                            result.put(path, new Ent(path, r.entry.node(), r.flag));
                        }
                    }
                    case NEWREV -> {
                        try {
                            Ent ne = newRevision(mode, path, r, ours.get(path), g, b);
                            result.put(path, ne);
                        } catch (MergeModel.Refused x) {
                            noteMissing(x, lfsAll, r.base, r.ours, r.theirs);
                        }
                    }
                    default -> {
                        if (r.kind == MergeModel.Kind.DELETE && r.kept == null) {
                            result.remove(path);
                        } else {
                            throw new IllegalStateException("conflict reached the writer");
                        }
                    }
                }
            }
            if (!lfsAll.isEmpty()) {
                MergeModel.Refused all = MergeModel.Refused.lfsMissing(lfsAll.values());
                throw all;
            }
            // changed-file list
            TreeSet<String> listed = new TreeSet<>();
            if (mode == Mode.MERGE) {
                // whether a deleted file is listed depends on all lowest common ancestors, not on the chosen base (observed in Mercurial 7.2)
                List<Integer> lcas = TreeMerge.lowestCommonAncestors(cl, p1, p2);
                for (Map.Entry<String, Ent> e : result.entrySet()) {
                    String path = e.getKey();
                    Ent r = e.getValue();
                    Ent o = ours.get(path);
                    Ent t = theirs.get(path);
                    if (newRevPaths.contains(path) || o == null && t == null) {
                        listed.add(path);
                    } else if (o != null && !o.flag().equals(r.flag())) {
                        listed.add(path);
                    }
                }
                for (String path : ours.keySet()) {
                    if (result.containsKey(path)) {
                        continue;
                    }
                    Ent o = ours.get(path);
                    boolean oneSided = !theirs.containsKey(path);
                    boolean sameAsBases = oneSided;
                    if (oneSided) {
                        for (int bi : lcas) {
                            Ent be = files.manifest(bi).get(path);
                            if (be == null || !be.same(o)) {
                                sameAsBases = false;
                            }
                        }
                        if (lcas.isEmpty()) {
                            sameAsBases = false;
                        }
                    }
                    if (!sameAsBases) {
                        listed.add(path);
                    }
                }
            } else {
                for (Map.Entry<String, Ent> e : result.entrySet()) {
                    Ent o = ours.get(e.getKey());
                    if (o == null || !o.same(e.getValue())) {
                        listed.add(e.getKey());
                    }
                }
                for (String path : ours.keySet()) {
                    if (!result.containsKey(path)) {
                        listed.add(path);
                    }
                }
            }
            // manifest
            // result is in path order (equal to byte order when every character is one byte), so it is serialized without an intermediate entry list
            boolean aligned = true;
            for (Map.Entry<String, Ent> e : result.entrySet()) {
                if (!e.getKey().equals(e.getValue().path())) {
                    aligned = false;
                    break;
                }
            }
            if (aligned) {
                b.manifestText = ManifestCodec.serializeOrdered(result.size(), sink -> {
                    for (Ent e : result.values()) {
                        sink.line(e.path(), e.node(), e.flag());
                    }
                });
            } else {
                List<ManifestEntry> entries = new ArrayList<>();
                for (Ent e : result.values()) {
                    entries.add(new ManifestEntry(Files.bytes(e.path()), e.node(), e.flag()));
                }
                b.manifestText = ManifestCodec.serialize(entries);
            }
            String p1Manifest = g != null ? g.manifestHex() : changelog.read(p1).manifest();
            String p2Manifest = mode == Mode.MERGE ? changelog.read(p2).manifest() : ZERO;
            b.manifestP1 = p1Manifest;
            b.manifestP2 = p2Manifest;
            if (listed.isEmpty() && sameManifest(result, ours)) {
                b.manifestHex = p1Manifest;
                b.reuseManifest = true;
            } else {
                b.manifestHex = hex(NodeHash.of(HEX.parseHex(p1Manifest), HEX.parseHex(p2Manifest), b.manifestText));
            }
            b.empty = listed.isEmpty();
            b.tree = result;
            b.noChange = b.empty && mode == Mode.SQUASH;
            // changeset text
            byte[] user;
            long time;
            int tz;
            byte[] message;
            List<ExtraEntry> extra = new ArrayList<>();
            if (mode == Mode.GRAFT) {
                ChangesetData sd = changelog.read(src);
                user = q.user != null ? q.user : sd.user();
                time = q.time != null ? q.time : sd.time();
                tz = q.time != null ? q.tz : sd.tz();
                message = sd.description();
                if (q.logNote) {
                    ByteArrayOutputStream mo = new ByteArrayOutputStream();
                    mo.writeBytes(message);
                    mo.writeBytes(("\n(grafted from " + hex(cl.node(src)) + ")").getBytes(StandardCharsets.US_ASCII));
                    message = mo.toByteArray();
                }
                byte[] srcExtra = null;
                for (ExtraEntry e : sd.extra()) {
                    if (Arrays.equals(e.key(), "source".getBytes(StandardCharsets.US_ASCII))) {
                        srcExtra = e.value();
                    }
                }
                if (srcExtra != null) {
                    extra.add(new ExtraEntry("source".getBytes(StandardCharsets.US_ASCII), srcExtra));
                    extra.add(new ExtraEntry("intermediate-source".getBytes(StandardCharsets.US_ASCII), hex(cl.node(src)).getBytes(StandardCharsets.US_ASCII)));
                } else {
                    extra.add(new ExtraEntry("source".getBytes(StandardCharsets.US_ASCII), hex(cl.node(src)).getBytes(StandardCharsets.US_ASCII)));
                }
                if (!g.branch().equals("default")) {
                    extra.add(new ExtraEntry("branch".getBytes(StandardCharsets.US_ASCII), g.branch().getBytes(StandardCharsets.UTF_8)));
                }
                for (CommitRequests.ExtraItem x : q.extra) {
                    extra.add(new ExtraEntry(x.key(), x.value()));
                }
                b.sourceHex = hex(cl.node(src));
            } else {
                user = q.user;
                time = q.time == null ? System.currentTimeMillis() / 1000 : q.time;
                tz = q.tz;
                message = q.message;
                if (user == null || message == null) {
                    // dry run without user or message: no node is computed
                    user = new byte[0];
                    message = new byte[0];
                }
                String branch = q.branch != null ? new String(Whitespace.trim(q.branch), StandardCharsets.UTF_8)
                        : Changelog.branchOf(changelog.read(p1));
                if (!branch.equals("default")) {
                    extra.add(new ExtraEntry("branch".getBytes(StandardCharsets.US_ASCII), branch.getBytes(StandardCharsets.UTF_8)));
                }
                for (CommitRequests.ExtraItem x : q.extra) {
                    extra.add(new ExtraEntry(x.key(), x.value()));
                }
            }
            extra.sort((a, c) -> BYTES.compare(a.key(), c.key()));
            List<byte[]> fl = new ArrayList<>();
            for (String p : listed) {
                fl.add(Files.bytes(p));
            }
            fl.sort(BYTES);
            ChangesetData cd = new ChangesetData(b.manifestHex, user, time, tz, extra, fl, message);
            try {
                b.changesetText = ChangesetCodec.serialize(cd);
            } catch (RepoFormatException ex) {
                throw refuse(ex.kind(), ex.getMessage());
            }
            if (q.user != null && q.message != null || mode == Mode.GRAFT) {
                b.nodeHex = hex(NodeHash.of(HEX.parseHex(b.p1Hex), HEX.parseHex(b.p2Hex), b.changesetText));
            }
            b.phase = phaseOf(mode, p1, p2, g);
            b.target = lastTarget;
            return b;
        }

        private static boolean sameManifest(Map<String, Ent> a, Map<String, Ent> b) {
            if (a.size() != b.size()) {
                return false;
            }
            for (Map.Entry<String, Ent> e : a.entrySet()) {
                Ent o = b.get(e.getKey());
                if (o == null || !o.same(e.getValue())) {
                    return false;
                }
            }
            return true;
        }

        private int lastTarget;

        /**
         * Phase of a new changeset: the requested phase ({@code phases.new-commit}, default draft) raised to the maximum phase of
         * its parents. The requested phase alone is remembered in {@code lastTarget}. An unknown name is refused as {@code CONFIG}.
         */
        int phaseOf(Mode mode, int p1, int p2, @Nullable GraftCtx g) throws IOException {
            String want = q.phase != null ? q.phase : repo.config().get("phases", "new-commit");
            int base;
            if (want == null) {
                base = 1;
            } else {
                base = switch (want) {
                    case "public", "0" -> 0;
                    case "draft", "1" -> 1;
                    case "secret", "2" -> 2;
                    default -> throw refuse(HgErrorKind.CONFIG, "phases.new-commit: not a valid phase name ('" + want + "')");
                };
            }
            lastTarget = base;
            int parent = g != null ? g.phase() : st.phases()[p1];
            if (mode == Mode.MERGE) {
                parent = Math.max(parent, st.phases()[p2]);
            }
            return Math.max(base, parent);
        }

        private @Nullable BitSet squashAnc;

        /**
         * Finds the origin of a new name in a squash of an ancestor: follows copy records and file history back until a name
         * that exists in the first parent's tree is reached.
         *
         * @return that name and its node in the first parent, or {@code null} if none is reached
         */
        private String @Nullable [] squashOrigin(Ent theirs, java.util.Map<String, Ent> p1Tree) throws IOException {
            Ent cur = theirs;
            Set<String> seen = new java.util.HashSet<>();
            while (seen.add(cur.path() + "\0" + cur.node())) {
                String[] cp = files.introCopy(cur, squashAnc);
                if (cp == null) {
                    return null;
                }
                Ent here = p1Tree.get(cp[0]);
                if (here != null) {
                    return new String[] {cp[0], here.node()};
                }
                cur = new Ent(cp[0], cp[1], "");
            }
            return null;
        }

        /**
         * Decides the new file revision for a path, adds it to the pending list of the changeset and returns the manifest entry.
         * No revision is created when an existing revision can be reused.
         *
         * @implNote A result that equals an existing revision's content and is large is not loaded into memory: its node is
         *     computed by streaming that revision, and it is streamed again when written (see {@code newStreamedRevision}). For
         *     a merge the parents of the file revision follow the file history: when one side's revision is an ancestor of the
         *     other and the content equals that side, the existing revision is reused. A copy record moves the first parent into the
         *     second slot. Small contents are hashed as header plus content without concatenating them, and are recomputed
         *     when written rather than kept on the heap. For a graft the new revision is registered as pending so later sources
         *     see it as history. A copy record is not kept when a folder move put the file at a different path than in the source.
         */
        Ent newRevision(Mode mode, String path, Res r, @Nullable Ent oursEnt, @Nullable GraftCtx g, Built b) throws IOException {
            // content identical to an existing revision and large: hash and write it by streaming that revision instead of loading it
            Ent verbatim = tm.verbatim(r);
            boolean streamed = verbatim != null && files.size(verbatim) > Files.streamNewMin;
            byte[] content = streamed ? null : tm.content(r, path);
            String copyPath = null;
            String copyNode = null;
            String pa = null;
            String pb = null;
            if (mode == Mode.MERGE) {
                if (r.copyPath != null) {
                    copyPath = r.copyPath;
                    copyNode = r.copyNode;
                    Ent here = r.ours != null && r.ours.path().equals(path) ? r.ours : r.theirs != null && r.theirs.path().equals(path) ? r.theirs : null;
                    pb = here == null ? null : here.node();
                } else if (r.content == MergeModel.Content.TAKE) {
                    pa = null;
                } else {
                    Ent a = r.ours;
                    Ent c = r.theirs;
                    if (files.filelogAncestor(path, a.node(), c.node())) {
                        pa = c.node();
                        if (streamed ? files.sameContent(c, verbatim) : files.sameContent(c, content)) {
                            return new Ent(path, c.node(), r.flag);
                        }
                    } else if (files.filelogAncestor(path, c.node(), a.node())) {
                        pa = a.node();
                        if (streamed ? files.sameContent(a, verbatim) : files.sameContent(a, content)) {
                            return new Ent(path, a.node(), r.flag);
                        }
                    } else {
                        pa = a.node();
                        pb = c.node();
                    }
                }
            } else {
                pa = oursEnt == null ? null : oursEnt.node();
                if (mode == Mode.GRAFT && r.theirs != null) {
                    String[] cp = files.copy(r.theirs);
                    // a file placed at another path by a folder move (source path differs from result path) gets no copy record
                    if (cp != null && g != null && oursEnt == null && r.theirs.path().equals(path) && g.tree().containsKey(cp[0])) {
                        copyPath = cp[0];
                        copyNode = g.tree().get(cp[0]).node();
                    }
                } else if (mode == Mode.SQUASH && r.copyPath != null && oursEnt == null && (r.content != MergeModel.Content.TAKE || r.ours != null)) {
                    copyPath = r.copyPath;
                    copyNode = r.copyNode;
                } else if (mode == Mode.SQUASH && squashAnc != null && oursEnt == null && r.content == MergeModel.Content.TAKE && r.theirs != null) {
                    String[] origin = squashOrigin(r.theirs, trackPlan.ours);
                    if (origin != null) {
                        copyPath = origin[0];
                        copyNode = origin[1];
                    }
                }
            }
            if (mode != Mode.MERGE && copyPath == null && oursEnt != null
                    && (streamed ? files.sameContent(oursEnt, verbatim) : files.sameContent(oursEnt, content))) {
                // content equal to the parent (first parent or destination): reuse that revision (only the flag may differ)
                return new Ent(path, oursEnt.node(), r.flag);
            }
            if (copyPath != null) {
                pb = pa != null ? pa : pb;
                pa = null;
            }
            List<ExtraEntry> meta = copyPath == null ? List.of()
                    : List.of(new ExtraEntry("copy".getBytes(StandardCharsets.US_ASCII), Files.bytes(copyPath)),
                            new ExtraEntry("copyrev".getBytes(StandardCharsets.US_ASCII), copyNode.getBytes(StandardCharsets.US_ASCII)));
            byte[] n1 = pa == null ? new byte[20] : HEX.parseHex(pa);
            byte[] n2 = pb == null ? new byte[20] : HEX.parseHex(pb);
            if (streamed) {
                return newStreamedRevision(mode, path, r, b, verbatim, meta, copyPath, copyNode, pa, pb, n1, n2);
            }
            // hash header and content without building their concatenation (saves one copy of a large text)
            byte[] header = FilelogText.header(meta, content);
            java.security.MessageDigest md = NodeHash.start(n1, n2);
            md.update(header);
            md.update(content);
            String node = hex(md.digest());
            Ent ne = new Ent(path, node, r.flag);
            b.createdPaths.add(path);
            if (!nodeStored(path, node)) {
                // the new content is not kept on the heap; it is recomputed when written (and when a later source reads it), in every mode
                List<ExtraEntry> metaCopy = meta;
                Files.Recipe again = () -> tm.content(r, path);
                java.util.function.Supplier<byte[]> content2 = () -> {
                    try {
                        return again.get();
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                };
                LfsStore lfs = lfsStore(path, content.length, copyPath, copyNode, content2, null);
                b.fileRevs.add(new NewRev(path, node, () -> FilelogText.buildShared(metaCopy, content2.get()), pa, pb, lfs, null));
                if (mode == Mode.GRAFT) {
                    // the next source's decisions see this revision as history
                    files.addPending(new Files.Pending(path, node, pa, pb, content.length,
                            copyPath == null ? null : new String[] {copyPath, copyNode}, again, lfs != null));
                    files.remember(path, node, content);
                }
            }
            return ne;
        }

        /**
         * New file revision for a large text that equals the content of an existing revision {@code verbatim}.
         *
         * @implNote The content is streamed once from {@code verbatim} to compute the node and the length; when written it is
         *     streamed again and stored as a delta or compressed text. No temporary file is used and the heap use does not depend
         *     on the text size. The metadata header depends on whether the content starts with {@code \x01\n}, so the first two
         *     bytes are held back until the header can be hashed.
         */
        private Ent newStreamedRevision(Mode mode, String path, Res r, Built b, Ent verbatim, List<ExtraEntry> meta,
                @Nullable String copyPath, @Nullable String copyNode, @Nullable String pa, @Nullable String pb, byte[] n1, byte[] n2)
                throws IOException {
            java.security.MessageDigest md = NodeHash.start(n1, n2);
            long[] len = {0};
            byte[][] header = {null};
            byte[] first = new byte[2];
            int[] held = {0};
            Runnable start = () -> {
                header[0] = FilelogText.header(meta, held[0] == 2 && first[0] == 1 && first[1] == '\n');
                md.update(header[0]);
                md.update(first, 0, held[0]);
            };
            java.io.OutputStream sink = new java.io.OutputStream() {
                @Override
                public void write(int x) {
                    write(new byte[] {(byte) x}, 0, 1);
                }

                @Override
                public void write(byte[] buf, int off, int n) {
                    len[0] += n;
                    if (header[0] == null) {
                        int take = Math.min(2 - held[0], n);
                        System.arraycopy(buf, off, first, held[0], take);
                        held[0] += take;
                        off += take;
                        n -= take;
                        if (held[0] < 2) {
                            return;
                        }
                        start.run();
                    }
                    md.update(buf, off, n);
                    cancelCheck();
                }
            };
            files.copyTo(verbatim, sink);
            if (header[0] == null) {
                start.run();
            }
            String node = hex(md.digest());
            byte[] head = header[0];
            long contentLen = len[0];
            Ent ne = new Ent(path, node, r.flag);
            b.createdPaths.add(path);
            if (!nodeStored(path, node)) {
                Files.Streamer body = out -> files.copyTo(verbatim, out);
                io.github.search5.hg4j.internal.write.TextSource open = () -> new java.io.SequenceInputStream(
                        new java.io.ByteArrayInputStream(head),
                        new io.github.search5.hg4j.internal.sig.ProducedStream(out -> body.copyTo(out)));
                LfsStore lfs = lfsStore(path, contentLen, copyPath, copyNode, () -> {
                    try {
                        return files.read(verbatim);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }, () -> new io.github.search5.hg4j.internal.sig.ProducedStream(out -> body.copyTo(out)));
                b.fileRevs.add(new NewRev(path, node, () -> {
                    throw new IllegalStateException("a streamed revision has no in-memory text");
                }, pa, pb, lfs, new StreamedText(open, head.length + contentLen)));
                if (mode == Mode.GRAFT) {
                    files.addPending(new Files.Pending(path, node, pa, pb, contentLen,
                            copyPath == null ? null : new String[] {copyPath, copyNode}, () -> files.read(verbatim), lfs != null, body));
                }
            }
            return ne;
        }

        private static final int HGLFS_MAX = 8 << 20;
        private @Nullable LfsTrack lfsTrack;
        private @Nullable Plan trackPlan;

        /**
         * Decides whether a new file revision is stored through LFS, from the {@code .hglfs} file of the result tree and the
         * {@code lfs.track} and {@code lfs.threshold} settings.
         *
         * @return the storage information, or {@code null} for an ordinary revision or when the lfs extension is off
         * @implNote The tracking rules are compiled once per changeset. A {@code .hglfs} file over 8 MiB is refused as {@code CONFIG}.
         */
        @Nullable LfsStore lfsStore(String path, long length, @Nullable String copyPath, @Nullable String copyNode,
                java.util.function.Supplier<byte[]> again, io.github.search5.hg4j.internal.write.@Nullable TextSource opener)
                throws IOException {
            if (!lfsEnabled()) {
                return null;
            }
            if (lfsTrack == null) {
                byte[] hglfs = null;
                Res r = trackPlan == null ? null : trackPlan.changes.get(".hglfs");
                if (r != null) {
                    hglfs = switch (r.type) {
                        case ENTRY -> files.read(r.entry);
                        case NEWREV -> tm.content(r, ".hglfs");
                        default -> null;
                    };
                } else if (trackPlan != null && trackPlan.ours.get(".hglfs") != null) {
                    hglfs = files.read(trackPlan.ours.get(".hglfs"));
                }
                if (hglfs != null && hglfs.length > HGLFS_MAX) {
                    throw refuse(io.github.search5.hg4j.errors.HgErrorKind.CONFIG, ".hglfs is too large");
                }
                try {
                    lfsTrack = LfsTrack.compile(hglfs, repo.config().get("lfs", "track"), repo.config().get("lfs", "threshold"));
                } catch (io.github.search5.hg4j.internal.error.RepoFormatException e) {
                    throw refuse(e.kind(), e.getMessage());
                }
            }
            if (!lfsTrack.isLfs(Files.bytes(path), length)) {
                return null;
            }
            return new LfsStore(again, opener, copyPath == null ? null : Files.bytes(copyPath), copyNode);
        }

        private Boolean lfsOnCache;

        private boolean lfsEnabled() {
            if (lfsOnCache == null) {
                lfsOnCache = Extensions.isOn("lfs", repo.requirements(), repo.config().toConfigSet());
            }
            return lfsOnCache;
        }

        /** Whether the file revision already exists, as a pending revision of this request or in the file's revlog. A missing or unreadable revlog counts as not stored. */
        boolean nodeStored(String path, String node) throws IOException {
            if (files.pendingOf(path, node) != null) {
                return true;
            }
            try {
                return files.log(path).revlog().find(HEX.parseHex(node)) >= 0;
            } catch (IOException e) {
                return false;
            }
        }

        // -------------------------------------------------------------- writing

        private record BookmarkChange(byte[] name, @Nullable String oldHex, @Nullable String newHex) {}

        /**
         * Writes the computed changesets in one transaction.
         *
         * @implNote Order inside the transaction: for each changeset the new file revisions (LFS ones first store the object
         *     and write the pointer as an external revision), then the manifest unless it is reused, then the changelog entry; the
         *     written node of each is compared with the computed one. Then the phases are recomputed: a new changeset gets its
         *     phase, and phase roots are published only when some phase is higher than that of its parents or an existing
         *     changeset is raised. With {@code publish}, all ancestors of the last changeset become public. Phase roots, then the
         *     bookmark file ({@code Transaction.ORDER_BOOKMARKS}) are registered as publications. When hooks are present the
         *     pending files are written first so that {@code pretxncommit} sees the new state; a rejection there is refused as
         *     {@code HOOK} and the transaction closes with a rollback. The {@code pretxnclose} and {@code txnclose} hooks
         *     for bookmark and phase changes are attached as callbacks. {@code requires} gets {@code lfs} when any LFS revision
         *     was written. The transaction is committed even when no new changeset exists, so the hooks run; the
         *     branch cache refresh runs only after the commit point and only when the transaction tracked a change; the
         *     repository's written mark is set only when the merge wrote something. Bookmark moves also delete diverged bookmarks ({@code name@suffix}) whose changeset is an
         *     ancestor of the new one. Phase hook events are not emitted for a requested public phase.
         */
        void write(List<Built> built) throws IOException {
            boolean anyNew = false;
            for (Built b : built) {
                if (cl.find(HEX.parseHex(b.nodeHex)) < 0) {
                    anyNew = true;
                }
            }
            if (hooks == null) {
                throw new IllegalStateException("write without hooks");
            }
            boolean anyLfs = false;
            String txnName = q.mode == Mode.GRAFT ? "graft" : "commit";
            try (Transaction tx = Transaction.open(repo.layout(), txnName, List.of(), q.lockWaitMillis, hooks)) {
                tx.onCommittedLocked(t -> io.github.search5.hg4j.internal.query.BranchCache.refresh(repo));
                StoreWriter sw = new StoreWriter(tx, repo.environment().strictNodemap());
                sw.setLevels(io.github.search5.hg4j.internal.write.CompressionLevels.read(repo.config()::get));
                // a file revision written for an earlier source is read back from the writer instead of being recomputed, so a graft that edits one file repeatedly does not become quadratic
                files.setWritten((p, n) -> {
                    byte[] t = sw.addedText("data/" + p + ".i", HEX.parseHex(n));
                    return t == null ? null : stripHeader(t);
                });
                List<String> nodes = new ArrayList<>();
                List<Boolean> existed = new ArrayList<>();
                var th = tx.hooks();
                Map<String, Integer> phaseOf = new LinkedHashMap<>();
                for (Built b : built) {
                    cancelCheck();
                    int link = sw.count("00changelog.i");
                    for (NewRev nr : b.fileRevs) {
                        String idx = "data/" + nr.path() + ".i";
                        int r1 = nr.p1() == null ? -1 : sw.find(idx, HEX.parseHex(nr.p1()));
                        int r2 = nr.p2() == null ? -1 : sw.find(idx, HEX.parseHex(nr.p2()));
                        byte[] node;
                        if (nr.lfs() != null) {
                            ObjectDir.Stored o;
                            if (nr.lfs().opener() != null) {
                                try (java.io.InputStream in = nr.lfs().opener().open()) {
                                    o = LfsObjectDir.of(repo.layout()).store(in, -1);
                                }
                            } else {
                                o = LfsObjectDir.of(repo.layout()).store(new java.io.ByteArrayInputStream(nr.lfs().content().get()), -1);
                            }
                            LfsPointer ptr = LfsPointer.forContent(o.name(), o.size(), o.containsNul(), nr.lfs().copyPath(), nr.lfs().copyRev());
                            node = sw.addExternalRevision(idx, HEX.parseHex(nr.node()), ptr.toBytes(), r1, r2, link);
                            anyLfs = true;
                        } else {
                            node = nr.streamed() != null
                                    ? sw.addRevisionStream(idx, nr.streamed().source(), nr.streamed().length(), r1, r2, link, HEX.parseHex(nr.node()))
                                    : sw.addRevision(idx, nr.text().get(), r1, r2, link);
                        }
                        if (!hex(node).equals(nr.node())) {
                            throw new IllegalStateException("file revision node mismatch");
                        }
                        heapProbe("write");
                    }
                    int m1 = sw.find("00manifest.i", HEX.parseHex(b.manifestP1));
                    int m2 = b.manifestP2 == null || b.manifestP2.equals(ZERO) ? -1 : sw.find("00manifest.i", HEX.parseHex(b.manifestP2));
                    if (!b.reuseManifest) {
                        byte[] mn = sw.addRevision("00manifest.i", b.manifestText, m1 < 0 && b.manifestP1.equals(ZERO) ? -1 : m1, m2, link);
                        if (!hex(mn).equals(b.manifestHex)) {
                            throw new IllegalStateException("manifest node mismatch");
                        }
                        heapProbe("manifest");
                    }
                    int c1 = sw.find("00changelog.i", HEX.parseHex(b.p1Hex));
                    int c2 = b.p2Hex.equals(ZERO) ? -1 : sw.find("00changelog.i", HEX.parseHex(b.p2Hex));
                    int before = sw.count("00changelog.i");
                    byte[] node = sw.addRevision("00changelog.i", b.changesetText, c1, c2, link);
                    heapProbe("changelog");
                    existed.add(sw.count("00changelog.i") == before);
                    nodes.add(hex(node));
                    phaseOf.put(hex(node), b.phase);
                }
                // phases: a new changeset whose phase is higher than its parents' becomes a root
                int total = sw.count("00changelog.i");
                byte[] phases = Arrays.copyOf(st.phases(), total);
                int[] p1s = new int[total];
                int[] p2s = new int[total];
                for (int i = 0; i < cl.count(); i++) {
                    p1s[i] = cl.p1(i);
                    p2s[i] = cl.p2(i);
                }
                boolean roots = false;
                List<String[]> phaseEvents = new ArrayList<>();
                for (int i = 0; i < nodes.size(); i++) {
                    int rev = sw.find("00changelog.i", HEX.parseHex(nodes.get(i)));
                    Built b = built.get(i);
                    p1s[rev] = sw.find("00changelog.i", HEX.parseHex(b.p1Hex));
                    p2s[rev] = b.p2Hex.equals(ZERO) ? -1 : sw.find("00changelog.i", HEX.parseHex(b.p2Hex));
                    if (!existed.get(i)) {
                        phases[rev] = (byte) b.phase;
                        // Mercurial: no phase hook for a new changeset when the requested phase is public, even if its parents raise the result
                        if (b.phase > 0 && b.target > 0) {
                            phaseEvents.add(new String[] {nodes.get(i), "", PhaseWriter.phaseName(b.phase)});
                        }
                        int parentMax = Math.max(phases[p1s[rev]], p2s[rev] >= 0 ? phases[p2s[rev]] : 0);
                        if (b.phase > parentMax) {
                            roots = true;
                        }
                    } else if (b.phase > phases[rev]) {
                        phaseEvents.add(new String[] {nodes.get(i), PhaseWriter.phaseName(phases[rev]), PhaseWriter.phaseName(b.phase)});
                        phases[rev] = (byte) b.phase;
                        roots = true;
                    }
                }
                int lastRev = sw.find("00changelog.i", HEX.parseHex(nodes.get(nodes.size() - 1)));
                boolean published = false;
                if (q.publish) {
                    BitSet anc = new BitSet();
                    anc.set(lastRev);
                    for (int r = lastRev; r >= 0; r--) {
                        if (anc.get(r)) {
                            if (p1s[r] >= 0) {
                                anc.set(p1s[r]);
                            }
                            if (p2s[r] >= 0) {
                                anc.set(p2s[r]);
                            }
                        }
                    }
                    for (int r = anc.nextSetBit(0); r >= 0; r = anc.nextSetBit(r + 1)) {
                        if (phases[r] != 0) {
                            String nodeHex = hex(sw.node("00changelog.i", r));
                            // a changeset created by this request that ends public fires no phase hook; an existing one moves from its old phase to public
                            boolean created = nodes.contains(nodeHex) && !existed.get(nodes.indexOf(nodeHex));
                            String oldName = PhaseWriter.phaseName(phases[r]);
                            for (String[] ev : phaseEvents) {
                                if (ev[0].equals(nodeHex)) {
                                    oldName = ev[1];
                                }
                            }
                            phaseEvents.removeIf(ev -> ev[0].equals(nodeHex));
                            if (!created) {
                                phaseEvents.add(new String[] {nodeHex, oldName, "public"});
                            }
                            phases[r] = 0;
                            roots = true;
                        }
                    }
                    published = true;
                }
                Map<String, Integer> eventRev = new java.util.HashMap<>();
                for (String[] ev : phaseEvents) {
                    eventRev.put(ev[0], sw.find("00changelog.i", HEX.parseHex(ev[0])));
                }
                phaseEvents.sort(java.util.Comparator.comparingInt(ev -> eventRev.get(ev[0])));
                if (roots) {
                    PhaseWriter.publish(tx, PhaseWriter.<IOException>rootsFile(total, phases, r -> p1s[r], r -> p2s[r],
                            r -> sw.node("00changelog.i", r)));
                }
                // bookmarks
                List<BookmarkChange> moves = bookmarkChanges(nodes.get(nodes.size() - 1), lastRev, p1s, p2s);
                if (!moves.isEmpty()) {
                    tx.publishReplace(Transaction.ORDER_BOOKMARKS, repo.layout().has("bookmarksinstore") ? "" : "plain", "bookmarks",
                            bookmarkFile(moves), "bookmarks.pending");
                }
                if (th != null) {
                    sw.preparePublications();
                    tx.writePendingFiles();
                    if (!moves.isEmpty()) {
                        th.bookmarkMoved();
                    }
                    if (roots) {
                        th.phasesMoved();
                    }
                    heapProbe("hook");
                    for (int i = 0; i < built.size(); i++) {
                        Built b = built.get(i);
                        Map<String, String> env = new LinkedHashMap<>();
                        env.put("HG_NODE", nodes.get(i));
                        env.put("HG_PARENT1", b.p1Hex);
                        env.put("HG_PARENT2", b.p2Hex.equals(ZERO) ? "" : b.p2Hex);
                        HookResult hr;
                        try (var view = hooks.runner().view(true)) {
                            hr = th.fire("pretxncommit", env, hookContext(view::hg, env, b, moves));
                        }
                        if (hr.rejected()) {
                            throw refuse(HgErrorKind.HOOK, hr.message() == null ? "pretxncommit hook failed" : hr.message());
                        }
                    }
                    tx.beforePretxnclose(t -> {
                        for (BookmarkChange m : moves) {
                            fireRej(th, "pretxnclose-bookmark", Map.of("HG_BOOKMARK", new String(m.name(), StandardCharsets.UTF_8),
                                    "HG_OLDNODE", m.oldHex() == null ? "" : m.oldHex(), "HG_NODE", m.newHex() == null ? "" : m.newHex()));
                        }
                        for (String[] ev : phaseEvents) {
                            fireRej(th, "pretxnclose-phase", Map.of("HG_NODE", ev[0], "HG_OLDPHASE", ev[1], "HG_PHASE", ev[2]));
                        }
                    });
                    tx.beforeTxnclose(t -> {
                        for (BookmarkChange m : moves) {
                            th.fire("txnclose-bookmark", Map.of("HG_BOOKMARK", new String(m.name(), StandardCharsets.UTF_8)), null);
                        }
                        for (String[] ev : phaseEvents) {
                            th.fire("txnclose-phase", Map.of("HG_NODE", ev[0], "HG_OLDPHASE", ev[1], "HG_PHASE", ev[2]), null);
                        }
                    });
                }
                cancelCheck();
                if (anyLfs) {
                    RequirementsFile.add(repo.layout(), "lfs");
                }
                res.written = anyNew || roots || !moves.isEmpty();
                res.published = published;
                for (int i = 0; i < nodes.size(); i++) {
                    Built b = built.get(i);
                    res.steps.add(new Step(b.sourceHex, nodes.get(i), existed.get(i), b.empty, PhaseWriter.phaseName(phases[sw.find("00changelog.i", HEX.parseHex(nodes.get(i)))])));
                }
                for (BookmarkChange m : moves) {
                    res.bookmarkMoves.add(new CommitRequests.BookmarkMove(m.name(), m.oldHex(), m.newHex()));
                }
                // the transaction and pretxncommit run even without a new changeset; a transaction that tracked no change deletes its lists in commit() and leaves an earlier undo alone
                tx.commit(); // the result was fully built before this point
                if (!res.written) {
                    return;
                }
                io.github.search5.hg4j.internal.txn.Transaction.committedStep(() -> {
                    io.github.search5.hg4j.internal.query.HeapInjection.point("write.committed");
                    repo.markWritten(switch (q.mode) {
                        case MERGE -> io.github.search5.hg4j.OperationKind.MERGE;
                        case SQUASH -> io.github.search5.hg4j.OperationKind.SQUASH;
                        case GRAFT -> io.github.search5.hg4j.OperationKind.GRAFT;
                    });
                });
            }
        }

        /** Returns the stored text without its metadata header (copy records), or the text itself when it has none. */
        private static byte[] stripHeader(byte[] t) {
            if (t.length >= 4 && t[0] == 1 && t[1] == '\n') {
                for (int i = 2; i + 1 < t.length; i++) {
                    if (t[i] == 1 && t[i + 1] == '\n') {
                        return Arrays.copyOfRange(t, i + 2, t.length);
                    }
                }
            }
            return t;
        }

        private void fireRej(io.github.search5.hg4j.internal.hooks.TransactionHooks th, String type, Map<String, String> env) throws IOException {
            HookResult r = th.fire(type, env, null);
            if (r.rejected()) {
                throw refuse(HgErrorKind.HOOK, r.message() == null ? type + " hook failed" : r.message());
            }
        }

        /**
         * Bookmark moves of a write: the requested bookmark to the new changeset, plus removal of diverged bookmarks of the same
         * base name whose changeset is an ancestor of the new one. Sorted by name bytes.
         */
        private List<BookmarkChange> bookmarkChanges(String nodeHex, int newRev, int[] p1s, int[] p2s) {
            if (q.bookmark == null) {
                return List.of();
            }
            List<BookmarkChange> out = new ArrayList<>();
            byte[] name = q.bookmark;
            Bookmarks.Entry cur = bookmark(name);
            out.add(new BookmarkChange(name, cur == null ? null : hex(cur.node()), nodeHex));
            BitSet anc = new BitSet();
            anc.set(newRev);
            for (int r = newRev; r >= 0; r--) {
                if (anc.get(r)) {
                    if (p1s[r] >= 0) {
                        anc.set(p1s[r]);
                    }
                    if (p2s[r] >= 0) {
                        anc.set(p2s[r]);
                    }
                }
            }
            String body = body(new String(name, StandardCharsets.UTF_8));
            for (Bookmarks.Entry e : st.bookmarks()) {
                String n = new String(e.name(), StandardCharsets.UTF_8);
                if (!Arrays.equals(e.name(), name) && diverged(n) && body(n).equals(body)) {
                    int r = cl.find(e.node());
                    if (r >= 0 && anc.get(r)) {
                        out.add(new BookmarkChange(e.name(), hex(e.node()), null));
                    }
                }
            }
            out.sort((a, c) -> BYTES.compare(a.name(), c.name()));
            return out;
        }

        private static boolean diverged(String n) {
            return n.contains("@") && !n.endsWith("@");
        }

        private static String body(String n) {
            if (!diverged(n)) {
                return n;
            }
            return n.startsWith("@") ? "@" : n.substring(0, n.indexOf('@'));
        }

        /** Serializes the whole bookmarks file ({@code <hex> <name>\n} sorted by name bytes) with the moves applied. */
        private byte[] bookmarkFile(List<BookmarkChange> moves) {
            TreeMap<byte[], String> all = new TreeMap<>(BYTES);
            for (Bookmarks.Entry e : st.bookmarks()) {
                all.put(e.name(), hex(e.node()));
            }
            for (BookmarkChange m : moves) {
                if (m.newHex() == null) {
                    all.remove(m.name());
                } else {
                    all.put(m.name(), m.newHex());
                }
            }
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            all.forEach((n, h) -> {
                o.writeBytes(h.getBytes(StandardCharsets.US_ASCII));
                o.write(' ');
                o.writeBytes(n);
                o.write('\n');
            });
            return o.toByteArray();
        }
    }
}
