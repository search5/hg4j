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

import io.github.search5.hg4j.HgConfig;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgScope;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.hooks.RepositoryViews;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.Query;
import io.github.search5.hg4j.model.RepositoryInfo;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;

/**
 * Implementation of {@link Hg}.
 *
 * @implNote The open resource ({@link OpenRepo}) is shared by sibling handles and only the handle opened first releases it
 * ({@code owner}). The scope is per handle and handles do not affect each other. A hook view is a handle with a {@code live}
 * flag; once the hook ends, every use throws {@link IllegalStateException}, and write-command factories always do while the
 * flag is set.
 */
final class HgImpl extends Hg {
    private final OpenRepo repo;
    private final HgScope scope;
    private final HgEnvironment environment;
    private volatile RepositoryInfo info;
    private final boolean owner;
    private final HgImpl base;
    private volatile @Nullable HgImpl sibling;
    private volatile @Nullable HgImpl hiddenSibling;
    /** Lifetime flag when this is a read-only hook view (unusable once false); {@code null} otherwise. */
    private final @Nullable AtomicBoolean live;

    static {
        RepositoryViews.install(HgImpl::view);
    }

    /** Read-only handle usable only while a hook runs; write commands throw {@link IllegalStateException}. */
    private static Hg view(OpenRepo repo, AtomicBoolean live) {
        return new HgImpl(repo, HgScope.INCLUDING_SECRET, repo.environment(), describe(repo.layout(), RepositoryInfo.Status.VALID), false,
                null, live);
    }

    private HgImpl(OpenRepo repo, HgScope scope, HgEnvironment environment, RepositoryInfo info, boolean owner,
            @Nullable HgImpl base) {
        this(repo, scope, environment, info, owner, base, base == null ? null : base.live);
    }

    private HgImpl(OpenRepo repo, HgScope scope, HgEnvironment environment, RepositoryInfo info, boolean owner,
            @Nullable HgImpl base, @Nullable AtomicBoolean live) {
        this.live = live;
        this.repo = repo;
        this.scope = scope;
        this.environment = environment;
        this.info = info;
        this.owner = owner;
        this.base = base == null ? this : base;
    }

    static Hg openHandle(Path directory, OpenOptions options) throws HgRepositoryException {
        HgEnvironment env = options.environment() != null ? options.environment() : HgEnvironment.builder().build();
        try {
            OpenRepo repo = OpenRepo.open(directory, env);
            repo.setWriteListener(io.github.search5.hg4j.internal.clonebundle.CloneBundleCheck::schedule);
            repo.setDisplayName(options.displayName());
            repo.setEvolutionExchange(options.evolutionExchange());
            for (String file : repo.config().untrustedFiles()) {
                // A config file from an untrusted owner was ignored as a whole; the event carries no path or owner
                repo.notifyEvent(io.github.search5.hg4j.spi.HgEvent.Kind.WARNING, null, "ignored a repository config file from an untrusted owner",
                        java.util.Map.of("kind", "untrusted-config", "file", file));
            }
            io.github.search5.hg4j.internal.query.OpenNotices.announce(repo);
            return new HgImpl(repo, options.scope(), env, infoOf(repo), true, null);
        } catch (RepoFormatException e) {
            if (e.kind() == HgErrorKind.CONFIG) {
                // Public error text carries only the file name, never the server path; the full path goes to the debug log only
                System.getLogger(HgImpl.class.getName()).log(System.Logger.Level.DEBUG, e.getMessage());
                throw new HgRepositoryException(io.github.search5.hg4j.internal.config.ConfigErrorText.forApplication(e.getMessage()),
                        e.kind());
            }
            throw new HgRepositoryException(e.getMessage(), e.kind());
        } catch (IOException e) {
            throw new HgRepositoryException("cannot open repository", HgErrorKind.IO);
        }
    }

    static RepositoryInfo inspectHandle(Path directory, HgEnvironment environment) {
        if (!OpenRepo.hasHgDir(directory)) {
            return empty(RepositoryInfo.Status.ABSENT);
        }
        try {
            OpenRepo repo = OpenRepo.open(directory, environment);
            return infoOf(repo);
        } catch (RepoFormatException e) {
            return switch (e.kind()) {
                case NOT_A_REPOSITORY -> empty(RepositoryInfo.Status.EMPTY_OR_PARTIAL);
                case UNSUPPORTED_REQUIREMENT -> empty(RepositoryInfo.Status.UNSUPPORTED);
                case CONFIG -> validNoConfig(directory);
                default -> empty(RepositoryInfo.Status.CORRUPT);
            };
        } catch (IOException e) {
            return empty(RepositoryInfo.Status.CORRUPT);
        }
    }

    /** A settings syntax error does not affect the state, which is decided by {@code requires} only. */
    private static RepositoryInfo validNoConfig(Path directory) {
        try {
            return infoOf(directory);
        } catch (IOException e) {
            return empty(RepositoryInfo.Status.CORRUPT);
        }
    }

    private static RepositoryInfo infoOf(Path directory) throws IOException {
        io.github.search5.hg4j.internal.store.RepoLayout l = io.github.search5.hg4j.internal.store.RepoLayout.open(directory);
        return describe(l, RepositoryInfo.Status.VALID);
    }

    private static RepositoryInfo infoOf(OpenRepo repo) {
        return describe(repo.layout(), RepositoryInfo.Status.VALID);
    }

    private static RepositoryInfo describe(io.github.search5.hg4j.internal.store.RepoLayout l, RepositoryInfo.Status status) {
        Path lfs = l.has("lfs") ? l.storeDir().resolve("lfs").resolve("objects") : null;
        Path large = l.has("largefiles") ? l.storeOwnerHgDir().resolve("largefiles") : null;
        Path shareSource = l.isShared() ? l.storeOwnerHgDir() : null;
        return new RepositoryInfo(status, l.hgDir(), l.storeDir(), lfs, large, Set.copyOf(l.requirements()), shareSource);
    }

    private static RepositoryInfo empty(RepositoryInfo.Status status) {
        return new RepositoryInfo(status, null, null, null, null, Set.of(), null);
    }

    OpenRepo repo() {
        alive();
        return repo;
    }

    private void alive() {
        AtomicBoolean l = live;
        if (l != null && !l.get()) {
            throw new IllegalStateException("the hook has finished: its repository view is no longer usable");
        }
    }

    /** Gate before creating a write command: a hook view is read-only. */
    private void writable() {
        alive();
        if (live != null) {
            throw new IllegalStateException("this repository view is read-only");
        }
    }

    private @Nullable Query query;
    private long queryGeneration;

    /** The {@link Query} for this handle's scope, created on first use; sibling handles use different objects. */
    synchronized Query query() throws HgRepositoryException {
        alive();
        if (repo.closed()) {
            throw new IllegalStateException("the repository handle is closed");
        }
        if (query != null && queryGeneration != repo.generation()) {
            query = null; // A write happened: rebuild derived data
        }
        if (query == null) {
            try {
                queryGeneration = repo.generation();
                query = Query.of(repo.state(), scope);
            } catch (RepoFormatException e) {
                throw new HgRepositoryException(e.getMessage(), e.kind());
            } catch (IOException e) {
                throw new HgRepositoryException("cannot read the repository", HgErrorKind.IO);
            }
        }
        return query;
    }

    @Override
    public Hg includingSecret() {
        if (scope.includesSecret()) {
            return this;
        }
        HgImpl s = base.sibling;
        if (s == null) {
            synchronized (base) {
                s = base.sibling;
                if (s == null) {
                    s = new HgImpl(repo, HgScope.INCLUDING_SECRET, environment, info, false, base);
                    base.sibling = s;
                }
            }
        }
        return s;
    }

    @Override
    public Hg includingSecretAndHidden() {
        if (scope.includesHidden()) {
            return this;
        }
        HgImpl s = base.hiddenSibling;
        if (s == null) {
            synchronized (base) {
                s = base.hiddenSibling;
                if (s == null) {
                    s = new HgImpl(repo, HgScope.INCLUDING_SECRET_AND_HIDDEN, environment, info, false, base);
                    base.hiddenSibling = s;
                }
            }
        }
        return s;
    }

    @Override
    public HgScope scope() {
        return scope;
    }

    @Override
    public @Nullable String displayName() {
        return repo.displayName();
    }

    @Override
    public RepositoryInfo info() {
        RepositoryInfo i = info;
        if (i.requirements().size() != repo.layout().requirements().size()) {
            // A write added the lfs or largefiles requirement for the first time: re-read the requirement set and object folders
            i = describe(repo.layout(), RepositoryInfo.Status.VALID);
            info = i;
        }
        return i;
    }

    @Override
    public HgConfig config() {
        return repo.config();
    }

    @Override
    public HgEnvironment environment() {
        return environment;
    }

    @Override
    public void close() {
        if (owner) {
            repo.close();
        }
    }

    private static UnsupportedOperationException notYet(String command, String unit) {
        return new UnsupportedOperationException(command + " is not connected yet (" + unit + ")");
    }

    @Override
    public ConfigureCommand configure() {
        writable();
        return OnceOnly.wrap(ConfigureCommand.class, new WriteCommands.Configurer(this));
    }

    @Override
    public HealthCommand health() {
        return OnceOnly.wrap(HealthCommand.class, new AdminCommands.Health(this));
    }

    @Override
    public RecoverCommand recover() {
        writable();
        return OnceOnly.wrap(RecoverCommand.class, new AdminCommands.Recover(this));
    }

    @Override
    public RollbackCommand rollback() {
        writable();
        return OnceOnly.wrap(RollbackCommand.class, new AdminCommands.RollbackCmd(this));
    }

    @Override
    public BreakLockCommand breakLock() {
        writable();
        return OnceOnly.wrap(BreakLockCommand.class, new AdminCommands.BreakLock(this));
    }

    @Override
    public ClearRollbackMarkerCommand clearRollbackMarker() {
        writable();
        return OnceOnly.wrap(ClearRollbackMarkerCommand.class, new AdminCommands.ClearMarker(this));
    }

    @Override
    public RebuildFncacheCommand rebuildFncache() {
        writable();
        return OnceOnly.wrap(RebuildFncacheCommand.class, new WriteCommands.Rebuild(this));
    }

    @Override
    public WarmBranchCacheCommand warmBranchCache() {
        writable();
        return OnceOnly.wrap(WarmBranchCacheCommand.class, new WriteCommands.WarmCache(this));
    }

    @Override
    public VerifyCommand verify() {
        return OnceOnly.wrap(VerifyCommand.class, new AdminCommands.Verify(this));
    }

    @Override
    public ResolveCommand resolve() {
        return OnceOnly.wrap(ResolveCommand.class, new ReadCommands.Resolve(this));
    }

    @Override
    public SuccessorsCommand successors() {
        return OnceOnly.wrap(SuccessorsCommand.class, new ObsCommands.Successors(this));
    }

    @Override
    public PredecessorsCommand predecessors() {
        return OnceOnly.wrap(PredecessorsCommand.class, new ObsCommands.Predecessors(this));
    }

    @Override
    public TipCommand tip() {
        return OnceOnly.wrap(TipCommand.class, new ReadCommands.Tip(this));
    }

    @Override
    public ChangesetsCommand changesets() {
        return OnceOnly.wrap(ChangesetsCommand.class, new ReadCommands.Changesets(this));
    }

    @Override
    public LogCommand log() {
        return OnceOnly.wrap(LogCommand.class, new ReadCommands.Log(this));
    }

    @Override
    public RangeCommand range() {
        return OnceOnly.wrap(RangeCommand.class, new ReadCommands.Range(this));
    }

    @Override
    public AncestryCommand ancestry() {
        return OnceOnly.wrap(AncestryCommand.class, new ReadCommands.Ancestry(this));
    }

    @Override
    public TreeCommand tree() {
        return OnceOnly.wrap(TreeCommand.class, new ReadCommands.Tree(this));
    }

    @Override
    public ManifestCommand manifest() {
        return OnceOnly.wrap(ManifestCommand.class, new ReadCommands.Manifest(this));
    }

    @Override
    public CatCommand cat() {
        return OnceOnly.wrap(CatCommand.class, new ReadCommands.Cat(this));
    }

    @Override
    public TagsCommand tags() {
        return OnceOnly.wrap(TagsCommand.class, new ReadCommands.Tags(this));
    }

    @Override
    public BranchesCommand branches() {
        return OnceOnly.wrap(BranchesCommand.class, new ReadCommands.Branches(this));
    }

    @Override
    public BookmarkListCommand bookmarks() {
        return OnceOnly.wrap(BookmarkListCommand.class, new ReadCommands.BookmarkList(this));
    }

    @Override
    public ArchiveCommand archive() {
        return OnceOnly.wrap(ArchiveCommand.class, new ArchiveCommands.Archive(this));
    }

    @Override
    public StatusCommand status() {
        return OnceOnly.wrap(StatusCommand.class, new ReadCommands.Status(this));
    }

    @Override
    public DiffCommand diff() {
        return OnceOnly.wrap(DiffCommand.class, new DiffCommands.Diff(this));
    }

    @Override
    public AnnotateCommand annotate() {
        return OnceOnly.wrap(AnnotateCommand.class, new AnnotateCommands.Annotate(this));
    }

    @Override
    public CopySourceCommand copySource() {
        return OnceOnly.wrap(CopySourceCommand.class, new ReadCommands.CopySourceCmd(this));
    }

    @Override
    public SignaturesCommand signatures() {
        return OnceOnly.wrap(SignaturesCommand.class, new SigCommands.Signatures(this));
    }

    @Override
    public SigLinesAtCommand sigLinesAt() {
        return OnceOnly.wrap(SigLinesAtCommand.class, new SigCommands.SigLinesAt(this));
    }

    @Override
    public LfsFilesCommand lfsFiles() {
        return OnceOnly.wrap(LfsFilesCommand.class, new LfsCommands.Files(this));
    }

    @Override
    public CommitCommand commit() {
        writable();
        return OnceOnly.wrap(CommitCommand.class, new WriteCommands.Commit(this));
    }

    @Override
    public TagCommand tag() {
        writable();
        return OnceOnly.wrap(TagCommand.class, new WriteCommands.Tag(this));
    }

    @Override
    public SignCommand sign() {
        writable();
        return OnceOnly.wrap(SignCommand.class, new SignCommands.SignCmd(this));
    }

    @Override
    public PhaseCommand phase() {
        writable();
        return OnceOnly.wrap(PhaseCommand.class, new WriteCommands.PhaseCmd(this));
    }

    @Override
    public BookmarkCommand bookmark() {
        writable();
        return OnceOnly.wrap(BookmarkCommand.class, new WriteCommands.BookmarkCmd(this));
    }

    @Override
    public TreeMergeCommand treeMerge() {
        writable();
        return OnceOnly.wrap(TreeMergeCommand.class, new MergeCommands.Tree(this));
    }

    @Override
    public MergeCommand merge() {
        writable();
        return OnceOnly.wrap(MergeCommand.class, new MergeCommands.Merge(this));
    }

    @Override
    public SquashCommand squash() {
        writable();
        return OnceOnly.wrap(SquashCommand.class, new MergeCommands.Squash(this));
    }

    @Override
    public GraftCommand graft() {
        writable();
        return OnceOnly.wrap(GraftCommand.class, new MergeCommands.Graft(this));
    }

    @Override
    public PullCommand pull() {
        writable();
        return OnceOnly.wrap(PullCommand.class, new ExchangeCommands.Pull(this));
    }

    @Override
    public BundleCommand bundle() {
        writable();
        return OnceOnly.wrap(BundleCommand.class, new ExchangeCommands.Bundle(this));
    }

    @Override
    public UnbundleCommand unbundle() {
        writable();
        return OnceOnly.wrap(UnbundleCommand.class, new ExchangeCommands.Unbundle(this));
    }

    @Override
    public ForkCommand fork() {
        writable();
        return OnceOnly.wrap(ForkCommand.class, new ExchangeCommands.Fork(this));
    }

    @Override
    public FetchObjectsCommand fetchObjects() {
        writable();
        return OnceOnly.wrap(FetchObjectsCommand.class, new LfsCommands.Fetch(this));
    }

    @Override
    public CloneBundlesCommand cloneBundles() {
        writable();
        return OnceOnly.wrap(CloneBundlesCommand.class, new ExchangeCommands.CloneBundles(this));
    }
}
