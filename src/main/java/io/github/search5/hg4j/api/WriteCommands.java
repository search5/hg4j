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
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgInternalException;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.admin.Configure;
import io.github.search5.hg4j.internal.admin.HgrcEditor;
import io.github.search5.hg4j.internal.admin.RebuildFncache;
import io.github.search5.hg4j.internal.admin.RepoInit;
import io.github.search5.hg4j.internal.commit.CommitEngine;
import io.github.search5.hg4j.internal.commit.CommitException;
import io.github.search5.hg4j.internal.commit.CommitRequests;
import io.github.search5.hg4j.internal.config.EffectiveConfig;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.hooks.HookRunner;
import io.github.search5.hg4j.internal.hooks.HookRuntime;
import io.github.search5.hg4j.internal.txn.TxnException;
import io.github.search5.hg4j.internal.write.BookmarkWriter;
import io.github.search5.hg4j.internal.write.PhaseWriter;
import io.github.search5.hg4j.internal.write.WriteSupport;
import io.github.search5.hg4j.model.BookmarkResult;
import io.github.search5.hg4j.model.PhaseResult;
import io.github.search5.hg4j.internal.txn.TxnHooks;
import io.github.search5.hg4j.model.CommitResult;
import io.github.search5.hg4j.model.ConfigureResult;
import io.github.search5.hg4j.model.RebuildFncacheResult;
import io.github.search5.hg4j.model.TagResult;
import io.github.search5.hg4j.repo.NodemapMode;
import io.github.search5.hg4j.repo.RepositoryFormat;
import io.github.search5.hg4j.repo.RevlogCompression;
import io.github.search5.hg4j.repo.ServerFeatures;
import io.github.search5.hg4j.spi.ContentFilters;
import io.github.search5.hg4j.write.BookmarkExpectation;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.FileMode;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;

/**
 * Implementations of the public write commands (init, commit, tag, rebuildFncache, configure and the commands that share their
 * inputs).
 *
 * @implNote The rules live in {@code internal.commit} and {@code internal.admin}; this class maps inputs to requests and internal
 * errors to public exceptions.
 */
final class WriteCommands {
    private WriteCommands() {}

    /** Converts an internal write-side exception into a public one; messages carry no server path. */
    static HgException map(Throwable thrown) {
        Throwable t = thrown instanceof java.io.UncheckedIOException u ? u.getCause() : thrown;
        if (t instanceof io.github.search5.hg4j.internal.query.QueryException || t instanceof HgInternalException
                || t instanceof io.github.search5.hg4j.errors.HgCursorException
                || t instanceof io.github.search5.hg4j.internal.common.HgInputException) {
            return ApiSupport.map(t);
        }
        HgErrorKind kind;
        String msg = t.getMessage() == null ? "request failed" : t.getMessage();
        if (t instanceof HgException h) {
            return h;
        } else if (t instanceof CommitException e) {
            kind = e.kind();
        } else if (t instanceof TxnException e) {
            if (LockStates.isLockedWithOwner(e)) {
                return LockStates.locked(e);
            }
            kind = e.kind();
        } else if (t instanceof RepoFormatException e) {
            kind = e.kind();
        } else if (t instanceof IOException) {
            return new HgRepositoryException("I/O error while writing the repository", HgErrorKind.IO, t);
        } else {
            throw new HgInternalException("unexpected error while writing the repository", t);
        }
        return switch (kind) {
            case UNKNOWN, HIDDEN, AMBIGUOUS, NOT_A_FILE, NOT_A_FOLDER, LFS_MISSING, CENSORED, TAGMISSING -> new HgLookupException(msg, kind);
            case NOT_A_REPOSITORY, UNSUPPORTED_REQUIREMENT, ALREADY_EXISTS, LOCKED, ABANDONED, ROLLBACK_INCOMPLETE, CORRUPT, CONFIG, IO ->
                new HgRepositoryException(msg, kind);
            case TOO_LARGE, TOO_BIG, RESOURCE, LIMIT_EXCEEDED, BUSY -> new HgLimitException(msg, kind);
            case CANCELLED, TIMEOUT -> new HgCancelledException(msg, kind);
            default -> new HgRejectedException(msg, kind);
        };
    }

    /** Lock wait in milliseconds: the smaller of the environment limit {@code lockTimeout} and the setting {@code ui.timeout} (default 600 s); the setting alone if there is no limit. */
    static long lockWait(HgImpl hg) {
        try {
            return WriteSupport.lockWait(hg.repo(), hg.environment().limits());
        } catch (IOException e) {
            return 600_000;
        }
    }

    // ------------------------------------------------------------------ init
    static final class Init implements InitCommand {
        private @Nullable Path directory;
        private @Nullable RepositoryFormat format;
        private @Nullable ServerFeatures features;
        private OpenOptions options = OpenOptions.defaults();

        @Override
        public InitCommand setDirectory(Path directory) {
            this.directory = directory;
            return this;
        }

        @Override
        public InitCommand setFormat(RepositoryFormat format) {
            this.format = format;
            return this;
        }

        @Override
        public InitCommand setInitialConfiguration(ServerFeatures features) {
            this.features = features;
            return this;
        }

        @Override
        public InitCommand setOptions(OpenOptions options) {
            this.options = options;
            return this;
        }

        private static RepoInit.Spec specOf(RepositoryFormat f) {
            return new RepoInit.Spec(f.useStore(), f.useFncache(), f.dotencode(), f.generaldelta(), f.sparseRevlog(),
                    f.revlogCompression() == RevlogCompression.ZSTD, f.nodemap() == NodemapMode.PERSISTENT, f.dirstateV2(),
                    f.dirstateTrackedHint(), f.shareSafe(), f.bookmarksInStore(), f.deltaInfoFlags(), f.internalPhase());
        }

        @Override
        public Hg call() throws HgRepositoryException, HgRejectedException {
            if (directory == null) {
                throw new IllegalArgumentException("a directory is required");
            }
            if (directory.toString().isEmpty()) {
                throw new IllegalArgumentException("the directory must not be empty");
            }
            try {
                RepoInit.Spec spec;
                if (format != null) {
                    spec = specOf(format);
                } else {
                    HgEnvironment env = options.environment() != null ? options.environment() : HgEnvironment.builder().build();
                    spec = RepoInit.specFrom(EffectiveConfig.open(env, null));
                }
                RepoInit.Created created = RepoInit.create(directory, spec);
                if (features != null) {
                    try {
                        Configure.write(directory.resolve(".hg").resolve("hgrc"), Configure.editsOf(features));
                    } catch (IOException | RuntimeException e) {
                        RepoInit.discard(created);
                        throw e;
                    }
                }
            } catch (IOException | RuntimeException e) {
                HgException h = map(e);
                if (h instanceof HgRejectedException r) {
                    throw r;
                }
                if (h instanceof HgRepositoryException r) {
                    throw r;
                }
                throw new HgRepositoryException("cannot create the repository", HgErrorKind.IO, e);
            }
            return Hg.open(directory, options);
        }
    }

    // ------------------------------------------------------------------ common input of writes with a parent
    abstract static class Parented<C> {
        final HgImpl hg;
        @Nullable ParentSpec parent;
        @Nullable NodeId expectedParent;
        @Nullable String bookmark;
        @Nullable BookmarkExpectation expectation;
        @Nullable HgUser user;
        @Nullable String message;
        @Nullable OffsetDateTime date;
        @Nullable Phase phase;
        @Nullable Duration timeout;
        @Nullable HgProgressMonitor monitor;
        @Nullable HgHooks hooks;
        /** Deadline and cancellation of this run (created by {@link #fill}); a deadline that passes while waiting for the lock is reported as {@code TIMEOUT}. */
        @Nullable RunGuard guard;

        Parented(HgImpl hg) {
            this.hg = hg;
        }

        abstract C self();

        public C setParent(ParentSpec parent) {
            this.parent = parent;
            return self();
        }

        public C setExpectedParent(@Nullable NodeId expected) {
            this.expectedParent = expected;
            return self();
        }

        public C setBookmark(@Nullable String name, @Nullable BookmarkExpectation expectation) {
            this.bookmark = name;
            this.expectation = expectation;
            return self();
        }

        public C setUser(HgUser user) {
            this.user = user;
            return self();
        }

        public C setMessage(@Nullable String message) {
            this.message = message;
            return self();
        }

        public C setDate(OffsetDateTime date) {
            this.date = date;
            return self();
        }

        public C setPhase(@Nullable Phase phase) {
            this.phase = phase;
            return self();
        }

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

        void fill(CommitRequests.Common r) throws HgRejectedException {
            if (user == null) {
                throw new IllegalArgumentException("a user is required");
            }
            ParentSpec p = parent;
            r.parent = p == null ? new CommitRequests.Parent.None() : switch (p) {
                case ParentSpec.Rev v -> new CommitRequests.Parent.Rev(v.value());
                case ParentSpec.Node v -> new CommitRequests.Parent.Node(v.node().toHex());
                case ParentSpec.Bookmark v -> new CommitRequests.Parent.Bookmark(utf8(v.name(), HgErrorKind.USAGE, "the parent bookmark name"));
                case ParentSpec.Branch v -> new CommitRequests.Parent.Branch(utf8(v.name().value(), HgErrorKind.USAGE, "the parent branch name"));
                case ParentSpec.Root v -> new CommitRequests.Parent.Null();
            };
            r.expectedParentHex = expectedParent == null ? null : expectedParent.toHex();
            r.bookmark = bookmark == null ? null : utf8(bookmark, HgErrorKind.BOOKMARK, "the bookmark name");
            BookmarkExpectation x = expectation;
            r.expectedBookmark = x == null ? new CommitRequests.BookmarkExpectation.Unchecked()
                    : x instanceof BookmarkExpectation.At at ? new CommitRequests.BookmarkExpectation.At(at.node().toHex())
                    : new CommitRequests.BookmarkExpectation.Absent();
            r.user = utf8(user.text(), HgErrorKind.USER, "the user");
            for (byte b : r.user) {
                if (b == 0) {
                    throw new HgRejectedException("the user contains a NUL character", HgErrorKind.USER);
                }
            }
            OffsetDateTime d = date;
            if (d == null) {
                d = OffsetDateTime.ofInstant(hg.environment().clock().instant(), hg.environment().clock().getZone());
            }
            r.time = d.toEpochSecond();
            r.tz = -d.getOffset().getTotalSeconds();
            r.message = message == null ? null : utf8(message, HgErrorKind.MESSAGE, "the message");
            r.phase = phase == null ? null : phase.name().toLowerCase(java.util.Locale.ROOT);
            r.includeSecret = hg.scope().includesSecret();
            r.hooks = hooks;
            r.lockWaitMillis = lockWait(hg);
            RunGuard g = new RunGuard(timeout, monitor);
            guard = g;
            r.cancelled = g.supplier();
        }
    }

    /**
     * Converts an input string to UTF-8 bytes. Text with an unpaired surrogate cannot be converted: the default Java conversion
     * would silently replace it with {@code ?} and store different text, so it is rejected with {@code kind}. Mercurial 7.2 also
     * rejects a user or message that is not valid UTF-8 ({@code decoding near}).
     */
    static byte[] utf8(String text, HgErrorKind kind, String what) throws HgRejectedException {
        try {
            java.nio.ByteBuffer b = StandardCharsets.UTF_8.newEncoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(text));
            byte[] out = new byte[b.remaining()];
            b.get(out);
            return out;
        } catch (java.nio.charset.CharacterCodingException e) {
            throw new HgRejectedException(what + " is not valid text (an unpaired surrogate)", kind);
        }
    }

    static List<BookmarkMove> moves(List<CommitRequests.BookmarkMove> in) {
        List<BookmarkMove> out = new ArrayList<>();
        for (CommitRequests.BookmarkMove m : in) {
            out.add(new BookmarkMove(new String(m.name(), StandardCharsets.UTF_8),
                    m.oldHex() == null ? null : NodeId.fromHex(m.oldHex()), m.newHex() == null ? null : NodeId.fromHex(m.newHex())));
        }
        return out;
    }

    // ------------------------------------------------------------------ commit
    static final class Commit extends Parented<CommitCommand> implements CommitCommand {
        private final List<FileChange> changes = new ArrayList<>();
        private @Nullable BranchName branch;
        private boolean close;
        private boolean allowEmpty;
        private boolean forceBranch;
        private final Map<String, byte[]> extra = new LinkedHashMap<>();
        private @Nullable ContentFilters filters;

        Commit(HgImpl hg) {
            super(hg);
        }

        @Override
        CommitCommand self() {
            return this;
        }

        @Override
        public CommitCommand addChange(FileChange change) {
            changes.add(change);
            return this;
        }

        @Override
        public CommitCommand setBranch(BranchName branch) {
            this.branch = branch;
            return this;
        }

        @Override
        public CommitCommand setClose(boolean close) {
            this.close = close;
            return this;
        }

        @Override
        public CommitCommand setAllowEmpty(boolean allow) {
            this.allowEmpty = allow;
            return this;
        }

        @Override
        public CommitCommand setForceBranch(boolean force) {
            this.forceBranch = force;
            return this;
        }

        @Override
        public CommitCommand addExtra(String key, byte[] value) {
            extra.put(key, value.clone());
            return this;
        }

        @Override
        public CommitCommand setContentFilters(@Nullable ContentFilters filters) {
            this.filters = filters;
            return this;
        }

        /** The ISO-8859-1 bytes of a path made from a string; {@code null} for a path given exactly as bytes. */
        private static byte @Nullable [] alt(io.github.search5.hg4j.RepoPath p) {
            return p instanceof io.github.search5.hg4j.internal.common.TextPath t ? t.latin1Alternative() : null;
        }

        private static char mode(@Nullable FileMode m) {
            return m == null ? '-' : switch (m) {
                case REGULAR -> 'f';
                case EXECUTABLE -> 'x';
                case SYMLINK -> 'l';
                case KEEP -> '-';
            };
        }

        @Override
        public CommitResult call() throws HgRepositoryException, HgLookupException, HgRejectedException, HgLimitException,
                HgCancelledException {
            CommitRequests.Commit r = new CommitRequests.Commit();
            if (filters != null && (filters.builtinEol() || !filters.rules().isEmpty())) {
                try {
                    CommitEngine.validateFilters(filters);
                } catch (IOException e) {
                    throw narrowCommit(e, guard);
                }
                r.filters = filters;
            }
            fill(r);
            r.branch = branch == null ? null : utf8(branch.value(), HgErrorKind.BRANCH, "the branch name");
            r.close = close;
            r.allowEmpty = allowEmpty;
            r.forceBranch = forceBranch;
            List<CommitRequests.ExtraItem> ex = new ArrayList<>();
            for (Map.Entry<String, byte[]> e : extra.entrySet()) {
                ex.add(new CommitRequests.ExtraItem(utf8(e.getKey(), HgErrorKind.EXTRA, "an extra key"), e.getValue()));
            }
            r.extra = ex;
            List<CommitRequests.Change> ch = new ArrayList<>();
            for (FileChange c : changes) {
                ch.add(switch (c) {
                    case FileChange.Put p -> new CommitRequests.Change.Put(p.path().bytes(), p.content(), mode(p.mode()), alt(p.path()));
                    case FileChange.Delete d -> new CommitRequests.Change.Delete(d.path().bytes(), alt(d.path()));
                    case FileChange.Rename m -> new CommitRequests.Change.Rename(m.from().bytes(), m.to().bytes(), m.content(), mode(m.mode()),
                            alt(m.from()), alt(m.to()));
                    case FileChange.Copy m -> new CommitRequests.Change.Copy(m.from().bytes(), m.to().bytes(), m.content(), mode(m.mode()),
                            alt(m.from()), alt(m.to()));
                });
            }
            r.changes = ch;
            try {
                CommitRequests.Outcome o = CommitEngine.commit(hg.repo(), r);
                return new CommitResult(NodeId.fromHex(o.nodeHex()), o.alreadyExisted(), moves(o.bookmarkMoves()));
            } catch (IOException | RuntimeException e) {
                throw narrowCommit(e, guard);
            }
        }
    }

    /** Keeps only the public exceptions that commit and tag may throw. */
    private static RuntimeException narrowCommit(Throwable e, @Nullable RunGuard guard) throws HgRepositoryException, HgLookupException,
            HgRejectedException, HgLimitException, HgCancelledException {
        HgException h = guard == null ? map(e) : guard.adapt(map(e));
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
        throw new HgInternalException("unexpected error while writing the repository", e);
    }

    // ------------------------------------------------------------------ tag
    static final class Tag extends Parented<TagCommand> implements TagCommand {
        private List<String> names = List.of();
        private @Nullable NodeId target;
        private boolean remove;
        private boolean force;

        Tag(HgImpl hg) {
            super(hg);
        }

        @Override
        TagCommand self() {
            return this;
        }

        @Override
        public TagCommand setNames(List<String> names) {
            this.names = List.copyOf(names);
            return this;
        }

        @Override
        public TagCommand setTarget(@Nullable NodeId target) {
            this.target = target;
            return this;
        }

        @Override
        public TagCommand setRemove(boolean remove) {
            this.remove = remove;
            return this;
        }

        @Override
        public TagCommand setForce(boolean force) {
            this.force = force;
            return this;
        }

        @Override
        public TagResult call() throws HgRepositoryException, HgLookupException, HgRejectedException, HgCancelledException {
            CommitRequests.Tag r = new CommitRequests.Tag();
            fill(r);
            List<byte[]> n = new ArrayList<>();
            for (String s : names) {
                n.add(utf8(s, HgErrorKind.TAGNAME, "a tag name"));
            }
            r.names = n;
            r.targetHex = target == null ? null : target.toHex();
            r.remove = remove;
            r.force = force;
            try {
                CommitRequests.Outcome o = CommitEngine.tag(hg.repo(), r);
                List<TagResult.TagChange> ch = new ArrayList<>();
                for (CommitRequests.TagChange c : o.tagChanges()) {
                    ch.add(new TagResult.TagChange(new String(c.name(), StandardCharsets.UTF_8),
                            c.previousHex() == null ? null : NodeId.fromHex(c.previousHex()), NodeId.fromHex(c.writtenHex())));
                }
                return new TagResult(NodeId.fromHex(o.nodeHex()), o.alreadyExisted(), ch, moves(o.bookmarkMoves()));
            } catch (IOException | RuntimeException e) {
                try {
                    throw narrowCommit(e, guard);
                } catch (HgLimitException x) {
                    throw new HgRepositoryException(x.getMessage(), HgErrorKind.IO, x);
                }
            }
        }
    }

    // ------------------------------------------------------------------ rebuildFncache
    static final class Rebuild implements RebuildFncacheCommand {
        private final HgImpl hg;
        private @Nullable Duration timeout;
        private @Nullable HgProgressMonitor monitor;
        private @Nullable HgHooks hooks;

        Rebuild(HgImpl hg) {
            this.hg = hg;
        }

        @Override
        public RebuildFncacheCommand setTimeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        @Override
        public RebuildFncacheCommand setProgressMonitor(@Nullable HgProgressMonitor monitor) {
            this.monitor = monitor;
            return this;
        }

        @Override
        public RebuildFncacheCommand setHooks(@Nullable HgHooks hooks) {
            this.hooks = hooks;
            return this;
        }

        @Override
        public RebuildFncacheResult call() throws HgRepositoryException, HgRejectedException, HgCancelledException {
            RunGuard guard = new RunGuard(timeout, monitor); // a passed deadline gives TIMEOUT and a cancellation gives CANCELLED (the contract of CancellableCommand)
            try {
                RebuildFncache.Result r = RebuildFncache.run(hg.repo().layout(), lockWait(hg),
                        WriteSupport.hooks(hg.repo(), hooks).forOperation(io.github.search5.hg4j.OperationKind.REBUILD_FNCACHE),
                        guard.supplier());
                if (r.added() + r.removed() > 0) {
                    hg.repo().markWritten(io.github.search5.hg4j.OperationKind.REBUILD_FNCACHE);
                }
                return new RebuildFncacheResult(r.added(), r.removed());
            } catch (IOException | RuntimeException e) {
                HgException h = guard.adapt(map(e));
                if (h instanceof HgRepositoryException x) {
                    throw x;
                }
                if (h instanceof HgRejectedException x) {
                    throw x;
                }
                if (h instanceof HgCancelledException x) {
                    throw x;
                }
                throw new HgRepositoryException("cannot rebuild the fncache", HgErrorKind.IO, e);
            }
        }
    }

    // ------------------------------------------------------------------ warmBranchCache
    @SuppressWarnings("try")
    static final class WarmCache implements WarmBranchCacheCommand {
        private final HgImpl hg;
        private @Nullable Duration timeout;
        private @Nullable HgProgressMonitor monitor;

        WarmCache(HgImpl hg) {
            this.hg = hg;
        }

        @Override
        public WarmBranchCacheCommand setTimeout(Duration timeout) {
            if (timeout.isZero() || timeout.isNegative()) {
                throw new IllegalArgumentException("the timeout must be positive");
            }
            this.timeout = timeout;
            return this;
        }

        @Override
        public WarmBranchCacheCommand setProgressMonitor(@Nullable HgProgressMonitor monitor) {
            this.monitor = monitor;
            return this;
        }

        @Override
        public io.github.search5.hg4j.model.BranchCacheWarmResult call() throws HgRepositoryException, HgCancelledException {
            RunGuard guard = new RunGuard(timeout, monitor);
            // the check points inside the computation (StopCheck.poll) observe the same deadline and cancellation on this thread; if it passes, nothing is written
            try (var stop = io.github.search5.hg4j.internal.query.StopCheck.openAt(
                    io.github.search5.hg4j.internal.query.StopCheck.deadlineAfter(null, guard.supplier()))) {
                guard.task("branch cache", 0);
                guard.check();
                var w = io.github.search5.hg4j.internal.query.BranchCache.warm(hg.repo(), lockWait(hg), guard.supplier());
                return new io.github.search5.hg4j.model.BranchCacheWarmResult(
                        io.github.search5.hg4j.model.BranchCacheWarmResult.State.valueOf(w.name()));
            } catch (HgCancelledException e) {
                throw (HgCancelledException) guard.adapt(e);
            } catch (IOException | RuntimeException e) {
                Throwable t = e instanceof java.io.UncheckedIOException u ? u.getCause() : e;
                if (t instanceof io.github.search5.hg4j.internal.query.QueryException q
                        && (q.kind() == HgErrorKind.CANCELLED || q.kind() == HgErrorKind.TIMEOUT)) {
                    throw (HgCancelledException) guard.adapt(new HgCancelledException("cancelled", HgErrorKind.CANCELLED));
                }
                HgException h = guard.adapt(map(e));
                if (h instanceof HgRepositoryException x) {
                    throw x;
                }
                if (h instanceof HgCancelledException x) {
                    throw x;
                }
                throw new HgRepositoryException("cannot write the branch cache", HgErrorKind.IO, e);
            } finally {
                guard.finish();
            }
        }
    }

    // ------------------------------------------------------------------ configure
    static final class Configurer implements ConfigureCommand {
        private final HgImpl hg;
        private final List<HgrcEditor.Edit> edits = new ArrayList<>();

        Configurer(HgImpl hg) {
            this.hg = hg;
        }

        @Override
        public ConfigureCommand setValue(String section, String name, String value) {
            edits.add(new HgrcEditor.Edit(section, name, value));
            return this;
        }

        @Override
        public ConfigureCommand unsetValue(String section, String name) {
            edits.add(new HgrcEditor.Edit(section, name, null));
            return this;
        }

        @Override
        public ConfigureCommand setServerFeatures(ServerFeatures features) {
            edits.addAll(Configure.editsOf(features));
            return this;
        }

        @Override
        public ConfigureResult call() throws HgRepositoryException, HgRejectedException {
            try {
                Path hgrc = hg.repo().layout().hgDir().resolve("hgrc");
                ConfigureResult result = new ConfigureResult(Configure.write(hgrc, edits));
                hg.repo().reloadConfig(); // the config() of the same handle sees the value just written
                return result;
            } catch (IOException | RuntimeException e) {
                HgException h = map(e);
                if (h instanceof HgRejectedException x) {
                    throw x;
                }
                if (h instanceof HgRepositoryException x) {
                    throw x;
                }
                throw new HgRepositoryException("cannot write the configuration", HgErrorKind.IO, e);
            }
        }
    }

    // ------------------------------------------------------------------ phase, bookmark
    /** Inputs shared by the write commands: hooks, time limit and progress monitor. */
    abstract static class Base {
        final HgImpl hg;
        @Nullable HgHooks hooks;
        @Nullable Duration timeout;
        @Nullable HgProgressMonitor monitor;

        Base(HgImpl hg) {
            this.hg = hg;
        }

        long lockWait() throws IOException {
            io.github.search5.hg4j.HgLimits limits = hg.environment().limits();
            long ms = WriteSupport.lockWait(hg.repo(), limits);
            if (timeout != null) {
                long t = timeout.toMillis();
                ms = ms < 0 ? t : Math.min(ms, t);
            }
            return ms;
        }

        /** Attaches the deadline and cancellation of this run to the hooks, so they are also observed while waiting for the lock. */
        TxnHooks txnHooks(io.github.search5.hg4j.OperationKind kind, RunGuard guard) {
            return WriteSupport.hooks(hg.repo(), hooks).forOperation(kind).withCancel(guard.supplier());
        }

        void open() throws HgRepositoryException {
            if (hg.repo().closed()) {
                throw new IllegalStateException("the repository handle is closed");
            }
        }

        boolean secret() {
            return hg.scope().includesSecret();
        }
    }

    /** Converts an internal exception and throws it, narrowed to the four public kinds that phase, bookmark and sign may throw. */
    static <T> T fail(Exception e) throws HgLookupException, HgRejectedException, HgRepositoryException, HgCancelledException {
        return fail(e, null);
    }

    /** Conversion that knows the deadline: a cancellation or lock failure after the deadline passed becomes {@code TIMEOUT}. */
    static <T> T fail(Exception e, @Nullable RunGuard guard)
            throws HgLookupException, HgRejectedException, HgRepositoryException, HgCancelledException {
        HgException m = guard == null ? map(e) : guard.adapt(map(e));
        if (m instanceof HgLookupException l) {
            throw l;
        }
        if (m instanceof HgRejectedException r) {
            throw r;
        }
        if (m instanceof HgRepositoryException r) {
            throw r;
        }
        if (m instanceof HgCancelledException c) {
            throw c;
        }
        throw new HgRejectedException(m.getMessage(), HgErrorKind.LIMIT_EXCEEDED, m);
    }

    static final class PhaseCmd extends Base implements PhaseCommand {
        private @Nullable Collection<NodeId> revisions;
        private @Nullable Phase phase;
        private boolean force;

        PhaseCmd(HgImpl hg) {
            super(hg);
        }

        @Override
        public PhaseCommand setRevisions(Collection<NodeId> revisions) {
            this.revisions = List.copyOf(revisions);
            return this;
        }

        @Override
        public PhaseCommand setPhase(Phase phase) {
            this.phase = phase;
            return this;
        }

        @Override
        public PhaseCommand setForce(boolean force) {
            this.force = force;
            return this;
        }

        @Override
        public PhaseCommand setTimeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        @Override
        public PhaseCommand setProgressMonitor(@Nullable HgProgressMonitor monitor) {
            this.monitor = monitor;
            return this;
        }

        @Override
        public PhaseCommand setHooks(@Nullable HgHooks hooks) {
            this.hooks = hooks;
            return this;
        }

        @Override
        public PhaseResult call() throws HgLookupException, HgRejectedException, HgRepositoryException, HgCancelledException {
            if (revisions == null || phase == null) {
                throw new IllegalArgumentException("revisions and phase are required");
            }
            open();
            List<byte[]> nodes = new ArrayList<>();
            for (NodeId n : revisions) {
                nodes.add(n.toBytes());
            }
            int number = switch (phase) {
                case PUBLIC -> 0;
                case DRAFT -> 1;
                case SECRET -> 2;
            };
            RunGuard guard = new RunGuard(timeout, monitor);
            try {
                guard.task("phase", nodes.size());
                guard.check();
                PhaseWriter.Result r = PhaseWriter.move(hg.repo(), txnHooks(io.github.search5.hg4j.OperationKind.PHASE, guard), lockWait(), secret(), nodes, number, force);
                guard.update(nodes.size());
                return new PhaseResult(r.changed(), r.notMoved());
            } catch (IOException | java.io.UncheckedIOException e) {
                return fail(e, guard);
            } finally {
                guard.finish();
            }
        }
    }

    static final class BookmarkCmd extends Base implements BookmarkCommand {
        private @Nullable String name;
        private @Nullable NodeId target;
        private boolean force;
        private boolean delete;
        private @Nullable String rename;
        private @Nullable NodeId expectedTarget;
        private boolean expectedAbsent;

        BookmarkCmd(HgImpl hg) {
            super(hg);
        }

        @Override
        public BookmarkCommand setName(String name) {
            this.name = name;
            return this;
        }

        @Override
        public BookmarkCommand setTarget(NodeId target) {
            this.target = target;
            return this;
        }

        @Override
        public BookmarkCommand setForce(boolean force) {
            this.force = force;
            return this;
        }

        @Override
        public BookmarkCommand setDelete(boolean delete) {
            this.delete = delete;
            return this;
        }

        @Override
        public BookmarkCommand setRename(String newName) {
            this.rename = newName;
            return this;
        }

        @Override
        public BookmarkCommand setExpectedTarget(NodeId expected) {
            if (expectedAbsent) {
                throw new IllegalArgumentException("expected target and expected absent cannot be combined");
            }
            this.expectedTarget = expected;
            return this;
        }

        @Override
        public BookmarkCommand setExpectedAbsent(boolean expectedAbsent) {
            if (expectedAbsent && expectedTarget != null) {
                throw new IllegalArgumentException("expected target and expected absent cannot be combined");
            }
            this.expectedAbsent = expectedAbsent;
            return this;
        }

        @Override
        public BookmarkCommand setTimeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        @Override
        public BookmarkCommand setProgressMonitor(@Nullable HgProgressMonitor monitor) {
            this.monitor = monitor;
            return this;
        }

        @Override
        public BookmarkCommand setHooks(@Nullable HgHooks hooks) {
            this.hooks = hooks;
            return this;
        }

        @Override
        public BookmarkResult call() throws HgLookupException, HgRejectedException, HgRepositoryException, HgCancelledException {
            if (name == null) {
                throw new IllegalArgumentException("name is required");
            }
            int ops = (target != null ? 1 : 0) + (delete ? 1 : 0) + (rename != null ? 1 : 0);
            if (ops != 1) {
                throw new IllegalArgumentException("exactly one of target, delete, rename must be given");
            }
            open();
            byte[] n = utf8(name, HgErrorKind.BOOKMARK, "the bookmark name");
            byte[] renameTo = rename == null ? null : utf8(rename, HgErrorKind.BOOKMARK, "the bookmark name");
            BookmarkWriter.Expect expect = expectedTarget != null || expectedAbsent
                    ? new BookmarkWriter.Expect(expectedTarget == null ? null : expectedTarget.toBytes(), expectedAbsent) : null;
            RunGuard guard = new RunGuard(timeout, monitor);
            try {
                guard.task("bookmark", 1);
                guard.check();
                BookmarkWriter.Result r;
                if (delete) {
                    r = BookmarkWriter.delete(hg.repo(), txnHooks(io.github.search5.hg4j.OperationKind.BOOKMARK, guard), lockWait(), List.of(n), expect);
                } else if (rename != null) {
                    r = BookmarkWriter.rename(hg.repo(), txnHooks(io.github.search5.hg4j.OperationKind.BOOKMARK, guard), lockWait(), n, renameTo, force,
                            expect);
                } else {
                    r = BookmarkWriter.place(hg.repo(), txnHooks(io.github.search5.hg4j.OperationKind.BOOKMARK, guard), lockWait(), secret(), n, target.toBytes(), force, expect);
                }
                List<BookmarkMove> moves = new ArrayList<>();
                for (BookmarkWriter.Move m : r.moves()) {
                    moves.add(new BookmarkMove(new String(m.name(), StandardCharsets.UTF_8),
                            m.oldNode() == null ? null : NodeId.fromBytes(m.oldNode()),
                            m.newNode() == null ? null : NodeId.fromBytes(m.newNode())));
                }
                List<String> removed = new ArrayList<>();
                for (byte[] d : r.removedDivergent()) {
                    removed.add(new String(d, StandardCharsets.UTF_8));
                }
                guard.update(1);
                return new BookmarkResult(moves, removed);
            } catch (IOException | java.io.UncheckedIOException e) {
                return fail(e, guard);
            } finally {
                guard.finish();
            }
        }
    }
}
