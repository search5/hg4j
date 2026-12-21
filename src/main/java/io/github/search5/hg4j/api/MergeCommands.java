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
package io.github.search5.hg4j.api;

import io.github.search5.hg4j.BookmarkMove;
import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.commit.CommitRequests;
import io.github.search5.hg4j.internal.merge.MergeLander;
import io.github.search5.hg4j.internal.merge.MergeModel;
import io.github.search5.hg4j.internal.merge.TreeMerge;
import io.github.search5.hg4j.model.ConflictedFile;
import io.github.search5.hg4j.model.ConflictedFileImpl;
import io.github.search5.hg4j.model.GraftOutcome;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.model.MergedFile;
import io.github.search5.hg4j.model.MergedFileImpl;
import io.github.search5.hg4j.model.SkippedSource;
import io.github.search5.hg4j.model.TreeMergeResult;
import io.github.search5.hg4j.write.BookmarkExpectation;
import io.github.search5.hg4j.write.FileMode;
import io.github.search5.hg4j.write.Landing;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Implementations of the merge-family commands (tree merge test, merge, squash and graft).
 *
 * @implNote This class connects the public API to {@code internal.merge}.
 */
final class MergeCommands {
    private MergeCommands() {}

    private static RuntimeException narrow(Throwable e, @Nullable RunGuard guard) throws HgRepositoryException, HgLookupException,
            HgRejectedException, HgLimitException, HgCancelledException {
        if (e instanceof MergeModel.Refused r && r.kind() == HgErrorKind.LFS_MISSING && !r.missing().isEmpty()) {
            List<io.github.search5.hg4j.model.LfsObjectRef> refs = new ArrayList<>();
            for (MergeModel.Refused.Missing m : r.missing()) {
                refs.add(new io.github.search5.hg4j.model.LfsObjectRef(io.github.search5.hg4j.internal.merge.Fs.display(m.path()), m.oid(), m.size(),
                        io.github.search5.hg4j.model.ObjectKind.LFS, m.changesetHex() == null ? null : NodeId.fromHex(m.changesetHex())));
            }
            List<NodeId> unprocessed = new ArrayList<>();
            for (String h : r.unprocessedHex) {
                unprocessed.add(NodeId.fromHex(h));
            }
            throw new HgLookupException(r.getMessage(), refs, r.blockedSourceHex == null ? null : NodeId.fromHex(r.blockedSourceHex), unprocessed);
        }
        HgException h = e instanceof MergeModel.Refused r ? WriteCommands.map(new io.github.search5.hg4j.internal.commit.CommitException(r.kind(), r.getMessage())) : WriteCommands.map(e);
        if (guard != null) {
            h = guard.adapt(h); // a cancellation after the deadline is TIMEOUT (the contract of CancellableCommand)
        }
        if (h instanceof HgRepositoryException x) {
            throw x;
        }
        if (h instanceof HgLookupException x) {
            throw x;
        }
        if (h instanceof HgRejectedException x) {
            throw x;
        }
        if (h instanceof HgLimitException x) {
            throw x;
        }
        if (h instanceof HgCancelledException x) {
            throw x;
        }
        throw new io.github.search5.hg4j.errors.HgInternalException("unexpected error while merging", h);
    }

    abstract static class Base<C> {
        final HgImpl hg;
        @Nullable Duration timeout;
        @Nullable HgProgressMonitor monitor;
        @Nullable HgHooks hooks;
        boolean union;
        @Nullable String labelOurs;
        @Nullable String labelTheirs;

        Base(HgImpl hg) {
            this.hg = hg;
        }

        abstract C self();

        public C setTimeout(Duration timeout) {
            this.timeout = timeout;
            return self();
        }

        public C setProgressMonitor(@Nullable HgProgressMonitor monitor) {
            this.monitor = monitor;
            return self();
        }

        public C setHooks(@Nullable HgHooks hooks) {
            this.hooks = hooks;
            return self();
        }

        public C setUnionHgsigs(boolean union) {
            this.union = union;
            return self();
        }

        public C setMarkerLabels(@Nullable String ours, @Nullable String theirs) {
            this.labelOurs = ours;
            this.labelTheirs = theirs;
            return self();
        }

        /** Deadline and cancellation of this run: a passed deadline is {@code TIMEOUT}, a monitor or interrupt is {@code CANCELLED} (see {@link #narrow}). */
        @Nullable RunGuard guard;

        java.util.function.BooleanSupplier cancelled() {
            RunGuard g = new RunGuard(timeout, monitor);
            guard = g;
            return g.supplier();
        }
    }

    // ------------------------------------------------------------------ tree merge test
    static final class Tree extends Base<TreeMergeCommand> implements TreeMergeCommand {
        private @Nullable NodeId ours;
        private @Nullable NodeId theirs;
        private @Nullable NodeId base;

        Tree(HgImpl hg) {
            super(hg);
        }

        @Override
        TreeMergeCommand self() {
            return this;
        }

        @Override
        public TreeMergeCommand setOurs(NodeId ours) {
            this.ours = ours;
            return this;
        }

        @Override
        public TreeMergeCommand setTheirs(NodeId theirs) {
            this.theirs = theirs;
            return this;
        }

        @Override
        public TreeMergeCommand setBase(@Nullable NodeId base) {
            this.base = base;
            return this;
        }

        @Override
        public TreeMergeResult call() throws HgRepositoryException, HgLookupException, HgRejectedException, HgLimitException,
                HgCancelledException {
            if (ours == null || theirs == null) {
                throw new IllegalArgumentException("ours and theirs are required");
            }
            try {
                MergeLander.TreeResult tr = MergeLander.tree(hg.repo(), ours.toHex(), theirs.toHex(), base == null ? null : base.toHex(),
                        hg.scope().includesSecret(), union, labelBytes(labelOurs, MERGE_OURS), labelBytes(labelTheirs, MERGE_THEIRS), cancelled(), null,
                        hg.environment().limits().mergeFileMaxBytes(), hg.environment().limits().mergeFileMaxLines());
                return toResult(tr);
            } catch (IOException | RuntimeException e) {
                throw narrow(e, guard);
            }
        }

        private static TreeMergeResult toResult(MergeLander.TreeResult tr) throws IOException {
            TreeMerge tm = tr.tree();
            MergeModel.Plan plan = tr.plan();
            List<ConflictedFile> conflicts = new ArrayList<>();
            List<MergedFile> additions = new ArrayList<>();
            List<String> deletions = new ArrayList<>();
            for (Map.Entry<String, MergeModel.Res> e : plan.changes.entrySet()) {
                String path = e.getKey();
                MergeModel.Res r = e.getValue();
                String shown = io.github.search5.hg4j.internal.merge.Fs.display(path);
                if (r.type == MergeModel.Res.Type.CONFLICT) {
                    conflicts.add(conflicted(tm, path, shown, r));
                    if (r.kind == MergeModel.Kind.CONTENT || differsFromOurs(plan.ours.get(path), r)) {
                        additions.add(added(tm, path, shown, r, r.flag));
                    }
                    continue;
                }
                MergeModel.Ent before = plan.ours.get(path);
                if (r.type == MergeModel.Res.Type.ABSENT) {
                    deletions.add(shown);
                } else if (before == null || !before.flag().equals(r.flag) || !tm.sameContentAsOurs(before, r)) {
                    additions.add(added(tm, path, shown, r, r.flag));
                }
            }
            List<io.github.search5.hg4j.model.MergeWarning> warns = new ArrayList<>();
            for (MergeModel.Warning w : plan.warnings) {
                warns.add(new io.github.search5.hg4j.model.MergeWarning(io.github.search5.hg4j.internal.merge.Fs.display(w.path()), io.github.search5.hg4j.model.MergeWarning.Kind.valueOf(w.kind().name())));
            }
            return new TreeMergeResult(conflicts, additions, deletions, warns);
        }
    }

    /** Tells whether the entry that remains for a conflicted file differs from ours in content or flag; path and large-file conflicts are not put in the list. */
    private static boolean differsFromOurs(MergeModel.@Nullable Ent ours, MergeModel.Res r) {
        if (r.kind == MergeModel.Kind.PATH || r.kind == MergeModel.Kind.LARGE || r.kept == null || r.kept.entry == null) {
            return false;
        }
        return ours == null || !ours.flag().equals(r.flag) || !ours.node().equals(r.kept.entry.node());
    }

    /** Reads the content of a merge result file; a seam so that the error mapping of the lazy reads can be tested. */
    @FunctionalInterface
    interface ContentRead {
        byte[] read() throws IOException;
    }

    static ConflictedFile conflicted(TreeMerge tm, String path, String shown, MergeModel.Res r) {
        ConflictedFile.Kind kind = ConflictedFile.Kind.valueOf(r.kind.name());
        return new ConflictedFileImpl(shown, kind, () -> openConflicted(() -> tm.content(r, path)));
    }

    /** Opens the marked text of a conflicted file: an {@code IOException} is {@code IO}, any other unexpected failure is internal. */
    static java.io.InputStream openConflicted(ContentRead read) throws HgRepositoryException {
        try {
            return new ByteArrayInputStream(read.read());
        } catch (MergeModel.Refused e) {
            throw new HgRepositoryException("cannot read the conflicted file", HgErrorKind.IO, e); // refused on purpose (limits, missing objects)
        } catch (IOException e) {
            throw new HgRepositoryException("cannot read the conflicted file", HgErrorKind.IO, e);
        } catch (RuntimeException e) {
            throw new io.github.search5.hg4j.errors.HgInternalException("unexpected error while reading the conflicted file", e);
        }
    }

    static MergedFile added(TreeMerge tm, String path, String shown, MergeModel.Res r, String flag) {
        FileMode mode = flag.equals("x") ? FileMode.EXECUTABLE : flag.equals("l") ? FileMode.SYMLINK : FileMode.REGULAR;
        return new MergedFileImpl(shown, mode, () -> openMerged(() -> tm.content(r, path)));
    }

    /** Opens the content of a merged file: refusals are lookup errors, an {@code IOException} is {@code IO}, any other failure is internal. */
    static java.io.InputStream openMerged(ContentRead read) throws HgRepositoryException, HgLookupException {
        try {
            return new ByteArrayInputStream(read.read());
        } catch (MergeModel.Refused e) {
            throw new HgLookupException(e.getMessage(), e.kind());
        } catch (io.github.search5.hg4j.internal.error.RepoFormatException e) {
            throw new HgRepositoryException(e.getMessage(), e.kind(), e); // censored revision
        } catch (IOException e) {
            throw new HgRepositoryException("cannot read the merged file", HgErrorKind.IO, e);
        } catch (RuntimeException e) {
            throw new io.github.search5.hg4j.errors.HgInternalException("unexpected error while reading the merged file", e);
        }
    }

    // ------------------------------------------------------------------ merge and squash
    static final class Parents<C extends ParentsMergeCommand<C>> extends Base<C> {
        final MergeLander.Mode mode;
        @Nullable NodeId p1;
        @Nullable NodeId p2;
        @Nullable HgUser user;
        @Nullable String message;
        @Nullable OffsetDateTime date;
        @Nullable BranchName branch;
        @Nullable NodeId base;
        boolean allow;
        boolean dry;
        @Nullable Landing landing;
        final Map<String, byte[]> extra = new LinkedHashMap<>();

        Parents(HgImpl hg, MergeLander.Mode mode) {
            super(hg);
            this.mode = mode;
        }

        @Override
        C self() {
            throw new UnsupportedOperationException("the adapter returns itself");
        }

        MergeOutcome run() throws HgRepositoryException, HgLookupException, HgRejectedException, HgLimitException, HgCancelledException {
            if (p1 == null || p2 == null) {
                throw new IllegalArgumentException("p1 and p2 are required");
            }
            MergeLander.Request q = new MergeLander.Request();
            q.mode = mode;
            q.p1Hex = p1.toHex();
            q.p2Hex = p2.toHex();
            q.baseHex = base == null ? null : base.toHex();
            q.allowAncestor = allow;
            q.dryRun = dry;
            q.unionHgsigs = union;
            q.labelOurs = labelBytes(labelOurs, MERGE_OURS);
            q.labelTheirs = labelBytes(labelTheirs, MERGE_THEIRS);
            q.includeSecret = hg.scope().includesSecret();
            q.hooks = hooks;
            q.mergeFileMaxBytes = hg.environment().limits().mergeFileMaxBytes();
            q.mergeFileMaxLines = hg.environment().limits().mergeFileMaxLines();
            q.cancelled = cancelled();
            q.lockWaitMillis = WriteCommands.lockWait(hg);
            q.user = user == null ? null : userBytes(user);
            q.message = message == null ? null : WriteCommands.utf8(message, HgErrorKind.MESSAGE, "the message");
            if (date != null) {
                q.time = date.toEpochSecond();
                q.tz = -date.getOffset().getTotalSeconds();
            } else if (user != null) {
                var clock = hg.environment().clock();
                q.time = clock.instant().getEpochSecond();
                q.tz = -clock.getZone().getRules().getOffset(clock.instant()).getTotalSeconds();
            }
            q.branch = branch == null ? null : WriteCommands.utf8(branch.value(), HgErrorKind.BRANCH, "the branch name");
            List<CommitRequests.ExtraItem> ex = new ArrayList<>();
            for (Map.Entry<String, byte[]> e : extra.entrySet()) {
                ex.add(new CommitRequests.ExtraItem(WriteCommands.utf8(e.getKey(), HgErrorKind.EXTRA, "an extra key"), e.getValue()));
            }
            q.extra = ex;
            applyLanding(q, landing);
            try {
                MergeLander.Result r = MergeLander.run(hg.repo(), q);
                return switch (r.status) {
                    case CONFLICT -> new MergeOutcome.Conflicted(conflicts(r));
                    case NOCHANGE -> new MergeOutcome.NoChange();
                    case CREATED -> {
                        MergeLander.Step s = r.steps.get(0);
                        yield new MergeOutcome.Created(s.nodeHex() == null ? null : NodeId.fromHex(s.nodeHex()), r.written, s.alreadyExisted(),
                                moves(r), r.published);
                    }
                };
            } catch (IOException | RuntimeException e) {
                throw narrow(e, guard);
            }
        }
    }

    /** Encodes the user text; text that cannot be encoded as UTF-8 (an unpaired surrogate) or contains NUL is rejected, as for commit and tag. */
    static byte[] userBytes(HgUser user) throws HgRejectedException {
        byte[] b = WriteCommands.utf8(user.text(), HgErrorKind.USER, "the user");
        for (byte x : b) {
            if (x == 0) {
                throw new HgRejectedException("the user contains a NUL character", HgErrorKind.USER);
            }
        }
        return b;
    }

    /** Encodes a marker label; an unpaired surrogate is rejected. */
    /** Default labels of merge, squash and tree merge: the ones {@code hg merge} writes (Mercurial 7.2). */
    static final String MERGE_OURS = "working copy";
    static final String MERGE_THEIRS = "merge rev";
    /** Default labels of graft: the ones {@code hg graft} writes (Mercurial 7.2). */
    static final String GRAFT_OURS = "local";
    static final String GRAFT_THEIRS = "graft";

    /** Encodes a label the application gave; {@code null} (not given) means the default of the command. */
    static byte[] labelBytes(@Nullable String label, String defaultLabel) throws HgRejectedException {
        return WriteCommands.utf8(label == null ? defaultLabel : label, HgErrorKind.CONFIG, "a marker label");
    }

    static void applyLanding(MergeLander.Request q, @Nullable Landing landing) throws HgRejectedException {
        if (landing == null) {
            return;
        }
        q.bookmark = landing.bookmark() == null ? null : WriteCommands.utf8(landing.bookmark(), HgErrorKind.BOOKMARK, "the bookmark name");
        BookmarkExpectation x = landing.expectation();
        q.expected = x == null ? new CommitRequests.BookmarkExpectation.Unchecked()
                : x instanceof BookmarkExpectation.At at ? new CommitRequests.BookmarkExpectation.At(at.node().toHex())
                : new CommitRequests.BookmarkExpectation.Absent();
        q.publish = landing.publish();
        q.phase = landing.phase() == null ? null : landing.phase().name().toLowerCase(java.util.Locale.ROOT);
    }

    static List<BookmarkMove> moves(MergeLander.Result r) {
        return WriteCommands.moves(r.bookmarkMoves);
    }

    static List<ConflictedFile> conflicts(MergeLander.Result r) {
        List<ConflictedFile> out = new ArrayList<>();
        for (MergeModel.Conflict c : r.conflicts) {
            MergeModel.Res res = r.plan.changes.get(c.path());
            out.add(conflicted(r.tree, c.path(), io.github.search5.hg4j.internal.merge.Fs.display(c.path()), res));
        }
        return out;
    }

    static final class Merge extends ParentsAdapter<MergeCommand> implements MergeCommand {
        Merge(HgImpl hg) {
            super(hg, MergeLander.Mode.MERGE);
        }

        @Override
        MergeCommand typed() {
            return this;
        }
    }

    static final class Squash extends ParentsAdapter<SquashCommand> implements SquashCommand {
        Squash(HgImpl hg) {
            super(hg, MergeLander.Mode.SQUASH);
        }

        @Override
        SquashCommand typed() {
            return this;
        }
    }

    /** Setter methods shared by merge and squash. */
    abstract static class ParentsAdapter<C extends ParentsMergeCommand<C>> implements ParentsMergeCommand<C> {
        final Parents<C> p;

        ParentsAdapter(HgImpl hg, MergeLander.Mode mode) {
            this.p = new Parents<>(hg, mode);
        }

        abstract C typed();

        @Override
        public C setP1(NodeId v) {
            p.p1 = v;
            return typed();
        }

        @Override
        public C setP2(NodeId v) {
            p.p2 = v;
            return typed();
        }

        @Override
        public C setUser(HgUser v) {
            p.user = v;
            return typed();
        }

        @Override
        public C setMessage(String v) {
            p.message = v;
            return typed();
        }

        @Override
        public C setDate(OffsetDateTime v) {
            p.date = v;
            return typed();
        }

        @Override
        public C setBranch(BranchName v) {
            p.branch = v;
            return typed();
        }

        @Override
        public C setBase(@Nullable NodeId v) {
            p.base = v;
            return typed();
        }

        @Override
        public C addExtra(String key, byte[] value) {
            p.extra.put(key, value.clone());
            return typed();
        }

        @Override
        public C setAllowAncestorMerge(boolean v) {
            p.allow = v;
            return typed();
        }

        @Override
        public C setLanding(@Nullable Landing v) {
            p.landing = v;
            return typed();
        }

        @Override
        public C setDryRun(boolean v) {
            p.dry = v;
            return typed();
        }

        @Override
        public C setUnionHgsigs(boolean v) {
            p.union = v;
            return typed();
        }

        @Override
        public C setMarkerLabels(@Nullable String ours, @Nullable String theirs) {
            p.labelOurs = ours;
            p.labelTheirs = theirs;
            return typed();
        }

        @Override
        public C setHooks(@Nullable HgHooks v) {
            p.hooks = v;
            return typed();
        }

        @Override
        public C setTimeout(Duration v) {
            p.timeout = v;
            return typed();
        }

        @Override
        public C setProgressMonitor(@Nullable HgProgressMonitor v) {
            p.monitor = v;
            return typed();
        }

        @Override
        public MergeOutcome call() throws HgRepositoryException, HgLookupException, HgRejectedException, HgLimitException,
                HgCancelledException {
            return p.run();
        }
    }

    // ------------------------------------------------------------------ graft
    static final class Graft extends Base<GraftCommand> implements GraftCommand {
        private @Nullable NodeId destination;
        private List<NodeId> sources = List.of();
        private @Nullable NodeId base;
        private boolean skipEmpty;
        private @Nullable HgUser user;
        private @Nullable OffsetDateTime date;
        private boolean log;
        private boolean dry;
        private @Nullable Landing landing;
        private final Map<String, byte[]> extra = new LinkedHashMap<>();

        Graft(HgImpl hg) {
            super(hg);
        }

        @Override
        GraftCommand self() {
            return this;
        }

        @Override
        public GraftCommand setDestination(NodeId d) {
            this.destination = d;
            return this;
        }

        @Override
        public GraftCommand setSources(List<NodeId> s) {
            this.sources = List.copyOf(s);
            return this;
        }

        @Override
        public GraftCommand setBase(NodeId b) {
            this.base = b;
            return this;
        }

        @Override
        public GraftCommand setSkipEmpty(boolean skip) {
            this.skipEmpty = skip;
            return this;
        }

        @Override
        public GraftCommand setUser(HgUser u) {
            this.user = u;
            return this;
        }

        @Override
        public GraftCommand setDate(OffsetDateTime d) {
            this.date = d;
            return this;
        }

        @Override
        public GraftCommand setLogSourceNote(boolean l) {
            this.log = l;
            return this;
        }

        @Override
        public GraftCommand addExtra(String key, byte[] value) {
            extra.put(java.util.Objects.requireNonNull(key, "key"), value.clone());
            return this;
        }

        @Override
        public GraftCommand setLanding(@Nullable Landing l) {
            this.landing = l;
            return this;
        }

        @Override
        public GraftCommand setDryRun(boolean d) {
            this.dry = d;
            return this;
        }

        @Override
        public GraftOutcome call() throws HgRepositoryException, HgLookupException, HgRejectedException, HgLimitException,
                HgCancelledException {
            if (destination == null) {
                throw new IllegalArgumentException("a destination is required");
            }
            MergeLander.Request q = new MergeLander.Request();
            q.mode = MergeLander.Mode.GRAFT;
            q.destHex = destination.toHex();
            List<String> hexes = new ArrayList<>();
            for (NodeId n : sources) {
                hexes.add(n.toHex());
            }
            q.sourceHexes = hexes;
            q.baseHex = base == null ? null : base.toHex();
            q.skipEmpty = skipEmpty;
            q.logNote = log;
            q.dryRun = dry;
            q.unionHgsigs = union;
            q.labelOurs = labelBytes(labelOurs, GRAFT_OURS);
            q.labelTheirs = labelBytes(labelTheirs, GRAFT_THEIRS);
            q.includeSecret = hg.scope().includesSecret();
            q.hooks = hooks;
            q.mergeFileMaxBytes = hg.environment().limits().mergeFileMaxBytes();
            q.mergeFileMaxLines = hg.environment().limits().mergeFileMaxLines();
            q.cancelled = cancelled();
            q.lockWaitMillis = WriteCommands.lockWait(hg);
            q.user = user == null ? null : userBytes(user);
            if (date != null) {
                q.time = date.toEpochSecond();
                q.tz = -date.getOffset().getTotalSeconds();
            }
            List<CommitRequests.ExtraItem> ex = new ArrayList<>();
            for (Map.Entry<String, byte[]> e : extra.entrySet()) {
                ex.add(new CommitRequests.ExtraItem(WriteCommands.utf8(e.getKey(), HgErrorKind.EXTRA, "an extra key"), e.getValue()));
            }
            q.extra = ex;
            applyLanding(q, landing);
            try {
                MergeLander.Result r = MergeLander.run(hg.repo(), q);
                List<SkippedSource> skipped = new ArrayList<>();
                for (MergeLander.Skipped s : r.skipped) {
                    skipped.add(new SkippedSource(NodeId.fromHex(s.sourceHex()), SkippedSource.Reason.valueOf(s.reason().toUpperCase(java.util.Locale.ROOT))));
                }
                return switch (r.status) {
                    case CONFLICT -> {
                        List<NodeId> un = new ArrayList<>();
                        for (String h : r.unprocessed) {
                            un.add(NodeId.fromHex(h));
                        }
                        yield new GraftOutcome.Conflicted(NodeId.fromHex(r.blockedHex), conflicts(r), un, skipped);
                    }
                    case NOCHANGE -> {
                        List<NodeId> empty = new ArrayList<>();
                        for (String h : r.emptySources) {
                            empty.add(NodeId.fromHex(h));
                        }
                        yield new GraftOutcome.NoChange(skipped, empty);
                    }
                    case CREATED -> {
                        List<GraftOutcome.Step> steps = new ArrayList<>();
                        for (MergeLander.Step s : r.steps) {
                            steps.add(new GraftOutcome.Step(NodeId.fromHex(s.sourceHex()), NodeId.fromHex(s.nodeHex()), s.alreadyExisted(),
                                    s.empty()));
                        }
                        yield new GraftOutcome.Applied(steps, skipped, r.written, moves(r), r.published);
                    }
                };
            } catch (IOException | RuntimeException e) {
                throw narrow(e, guard);
            }
        }
    }
}
