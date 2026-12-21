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
import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.RepositoryInfo;
import java.nio.file.Path;

/**
 * Entry point and repository handle (comparable to JGit's {@code Git}). It opens ({@link #open}) and creates ({@link #init})
 * repositories and creates the command objects for one repository. Release it with {@code close()} ({@code AutoCloseable};
 * Kotlin {@code use { }}).
 *
 * <p>Kotlin example: {@code Hg.open(dir, OpenOptions.defaults().environment(env).displayName("a/b")).use { hg -> ... }}.
 *
 * @apiNote Cost: opening is cheap; only {@code requires} and the settings are read.
 * @apiNote Threads: one request, one job. A handle is confined to one thread at a time and must not be used concurrently; to read
 * the same repository concurrently each thread calls {@code Hg.open}. After opening, reads are consistent with the files at that
 * moment; reopening shows what other processes wrote. Reads never write anything into the repository directory.
 * @apiNote Scope: a handle from {@code Hg.open} has the scope {@link HgScope#VISIBLE} (secret changesets excluded) unless
 * {@code OpenOptions.scope} says otherwise. {@link #includingSecret()} returns a <em>sibling handle sharing the same open
 * resources</em>; all its commands include secret changesets. The two handles do not affect each other and are used on the same
 * thread. Closing a sibling releases nothing; the handle opened first releases the resources. {@link #includingSecretAndHidden()}
 * is the third scope (like {@code hg --hidden}); it shows hidden and secret changesets, so what it reads is not put into
 * responses without a decision, and a server caller sets a timeout. The library never derives this scope from user input, and
 * commands have no per-command {@code setIncludeSecret}.
 * @apiNote Hook views: a handle given to a hook is a read-only view that works only while the hook runs; command factories of
 * write commands on it throw {@link IllegalStateException}.
 * @apiNote {@code upgrade()} is intentionally not provided. Signature text parsing ({@code Signatures.parse}) does not open a
 * repository and is a static method of {@link Signatures}.
 */
public abstract class Hg implements AutoCloseable {

    Hg() {}

    /**
     * Opens a repository with default options.
     *
     * @param directory the repository working directory (containing {@code .hg})
     * @return an open handle that the caller must close
     * @throws HgRepositoryException {@code NOT_A_REPOSITORY}, {@code UNSUPPORTED_REQUIREMENT} (pending formats included),
     *         {@code CONFIG} or {@code CORRUPT}
     * @apiNote Settings files owned by an untrusted user are ignored as a whole and a {@code WARNING} event without paths is
     * emitted (unless {@code ui.report_untrusted} is false). Error text for {@code CONFIG} names only the file, never the full server path.
     */
    public static Hg open(Path directory) throws HgRepositoryException {
        return HgImpl.openHandle(directory, OpenOptions.defaults());
    }

    /**
     * Opens a repository with options.
     *
     * @param directory the repository working directory (containing {@code .hg})
     * @param options environment, display name and scope
     * @return an open handle that the caller must close
     * @throws HgRepositoryException the same errors as {@link #open(Path)}
     */
    public static Hg open(Path directory, OpenOptions options) throws HgRepositoryException {
        return HgImpl.openHandle(directory, options);
    }

    /**
     * Reports the state of a directory without failing when it cannot be opened.
     *
     * @param directory directory to inspect
     * @param environment environment used to read settings
     * @return the state, never an exception for a bad repository: {@code ABSENT} (no {@code .hg}), {@code EMPTY_OR_PARTIAL},
     *         {@code VALID}, {@code UNSUPPORTED} or {@code CORRUPT}
     * @apiNote Nothing is written to the repository. A settings syntax error does not change the state, which depends on
     * {@code requires} only.
     */
    public static RepositoryInfo inspect(Path directory, HgEnvironment environment) {
        return HgImpl.inspectHandle(directory, environment);
    }

    /**
     * Creates the command that makes an empty repository.
     *
     * @return a new {@link InitCommand}
     */
    public static InitCommand init() {
        return OnceOnly.wrap(InitCommand.class, new WriteCommands.Init());
    }

    /**
     * Returns the sibling handle whose scope includes secret changesets.
     *
     * @return the sibling; this handle itself if it already includes secret changesets
     */
    public abstract Hg includingSecret();

    /**
     * Returns the sibling handle whose scope includes secret and hidden changesets (every changeset, like
     * {@code hg --hidden}).
     *
     * @apiNote Hidden changesets can be drafts their author deliberately threw away, and this scope also shows every
     *     secret changeset; handing what is read through it to other users is the application's responsibility.
     *     Write commands never accept a hidden changeset as a target, whatever the scope. The returned handle shares
     *     the open repository with this one; closing it does not release the repository, and it cannot be narrowed
     *     again.
     * @return the sibling; this handle itself if it already has the scope
     */
    public abstract Hg includingSecretAndHidden();

    /**
     * Creates the command that looks up what replaced a changeset (successors, by obsolescence markers).
     *
     * @return a new {@link SuccessorsCommand}
     * @apiNote Limit (secret changesets): in the default scope a marker that mentions a secret changeset is never listed or
     *     followed, so a changeset whose successor is secret shows as {@code PRUNED} with an empty {@code markers} list,
     *     which a real prune does not. See {@link SuccessorsCommand}.
     */
    public abstract SuccessorsCommand successors();

    /**
     * Creates the command that looks up what a changeset replaced (predecessors).
     *
     * @return a new {@link PredecessorsCommand}
     */
    public abstract PredecessorsCommand predecessors();

    /**
     * Returns the scope of this handle.
     *
     * @return the scope
     */
    public abstract HgScope scope();

    /**
     * Returns the state and location of this repository.
     *
     * @return repository information; the object and LFS paths are refreshed when a write added the {@code lfs} or {@code largefiles} requirement
     */
    public abstract RepositoryInfo info();

    /**
     * Returns the display name given in {@code OpenOptions.displayName}, which is also the {@code repositoryDisplayName} of events.
     *
     * @return the display name, or {@code null} if none was given
     */
    public abstract @Nullable String displayName();

    /**
     * Returns a read-only view of the effective configuration.
     *
     * @return the configuration
     */
    public abstract HgConfig config();

    /**
     * Returns the environment used by this handle.
     *
     * @return the environment
     */
    public abstract HgEnvironment environment();

    /**
     * Creates the command that writes settings to {@code .hg/hgrc} atomically.
     *
     * @return a new {@link ConfigureCommand}
     */
    public abstract ConfigureCommand configure();

    // ---- repository administration ----
    /**
     * Creates the command that reports locks, leftover transactions and rollback markers (read-only).
     *
     * @return a new {@link HealthCommand}
     */
    public abstract HealthCommand health();

    /**
     * Creates the command that rolls back a leftover transaction.
     *
     * @return a new {@link RecoverCommand}
     */
    public abstract RecoverCommand recover();

    /**
     * Creates the command that rolls back the last transaction.
     *
     * @return a new {@link RollbackCommand}
     */
    public abstract RollbackCommand rollback();

    /**
     * Creates the command that breaks a lock only if it matches the observed one.
     *
     * @return a new {@link BreakLockCommand}
     */
    public abstract BreakLockCommand breakLock();

    /**
     * Creates the command that clears a rollback marker only if it matches the observed one.
     *
     * @return a new {@link ClearRollbackMarkerCommand}
     */
    public abstract ClearRollbackMarkerCommand clearRollbackMarker();

    /**
     * Creates the command that rebuilds the fncache.
     *
     * @return a new {@link RebuildFncacheCommand}
     */
    public abstract RebuildFncacheCommand rebuildFncache();

    /**
     * Creates the write command that creates or refreshes the branch cache files, so that the first branchmap or heads request is fast.
     *
     * @return a new {@link WarmBranchCacheCommand}
     */
    public abstract WarmBranchCacheCommand warmBranchCache();

    /**
     * Creates the read-only verification command.
     *
     * @return a new {@link VerifyCommand}
     */
    public abstract VerifyCommand verify();

    // ---- read queries (no repository writes, no locks) ----
    /**
     * Creates the command that resolves a name to a node.
     *
     * @return a new {@link ResolveCommand}
     */
    public abstract ResolveCommand resolve();

    /**
     * Creates the command that returns the visible changeset with the highest number.
     *
     * @return a new {@link TipCommand}
     */
    public abstract TipCommand tip();

    /**
     * Creates the command that returns information for several nodes.
     *
     * @return a new {@link ChangesetsCommand}
     */
    public abstract ChangesetsCommand changesets();

    /**
     * Creates the command that lists ancestor history.
     *
     * @return a new {@link LogCommand}
     */
    public abstract LogCommand log();

    /**
     * Creates the command that lists changesets in B that are not ancestors of A.
     *
     * @return a new {@link RangeCommand}
     */
    public abstract RangeCommand range();

    /**
     * Creates the command that tests ancestry.
     *
     * @return a new {@link AncestryCommand}
     */
    public abstract AncestryCommand ancestry();

    /**
     * Creates the command that lists a folder tree.
     *
     * @return a new {@link TreeCommand}
     */
    public abstract TreeCommand tree();

    /**
     * Creates the command that lists the files of a revision.
     *
     * @return a new {@link ManifestCommand}
     */
    public abstract ManifestCommand manifest();

    /**
     * Creates the command that reads file content.
     *
     * @return a new {@link CatCommand}
     */
    public abstract CatCommand cat();

    /**
     * Creates the command that lists tags.
     *
     * @return a new {@link TagsCommand}
     */
    public abstract TagsCommand tags();

    /**
     * Creates the command that lists branch heads.
     *
     * @return a new {@link BranchesCommand}
     */
    public abstract BranchesCommand branches();

    /**
     * Creates the command that lists bookmarks (writing is {@link #bookmark()}).
     *
     * @return a new {@link BookmarkListCommand}
     */
    public abstract BookmarkListCommand bookmarks();

    /**
     * Creates the command that streams an archive.
     *
     * @return a new {@link ArchiveCommand}
     */
    public abstract ArchiveCommand archive();

    /**
     * Creates the command that lists files changed between two changesets.
     *
     * @return a new {@link StatusCommand}
     */
    public abstract StatusCommand status();

    /**
     * Creates the line-based diff command.
     *
     * @return a new {@link DiffCommand}
     */
    public abstract DiffCommand diff();

    /**
     * Creates the command that reports the last changeset to change each line (annotate, blame).
     *
     * @return a new {@link AnnotateCommand}
     */
    public abstract AnnotateCommand annotate();

    /**
     * Creates the command that reports the recorded copy source of a file revision.
     *
     * @return a new {@link CopySourceCommand}
     */
    public abstract CopySourceCommand copySource();

    /**
     * Creates the command that reads and evaluates signatures relative to heads.
     *
     * @return a new {@link SignaturesCommand}
     */
    public abstract SignaturesCommand signatures();

    /**
     * Creates the command that lists the {@code .hgsigs} lines visible in one revision.
     *
     * @return a new {@link SigLinesAtCommand}
     */
    public abstract SigLinesAtCommand sigLinesAt();

    /**
     * Creates the command that lists LFS-tracked files.
     *
     * @return a new {@link LfsFilesCommand}
     */
    public abstract LfsFilesCommand lfsFiles();

    // ---- writes (one transaction each; nothing remains on failure) ----
    /**
     * Creates the command that makes a changeset without a working copy.
     *
     * @return a new {@link CommitCommand}
     */
    public abstract CommitCommand commit();

    /**
     * Creates the command that commits a tag.
     *
     * @return a new {@link TagCommand}
     */
    public abstract TagCommand tag();

    /**
     * Creates the command that commits a signature or records a local one.
     *
     * @return a new {@link SignCommand}
     */
    public abstract SignCommand sign();

    /**
     * Creates the command that raises or lowers phases.
     *
     * @return a new {@link PhaseCommand}
     */
    public abstract PhaseCommand phase();

    /**
     * Creates the command that sets, deletes or renames a bookmark.
     *
     * @return a new {@link BookmarkCommand}
     */
    public abstract BookmarkCommand bookmark();

    // ---- merging ----
    /**
     * Creates the merge trial command (writes nothing).
     *
     * @return a new {@link TreeMergeCommand}
     */
    public abstract TreeMergeCommand treeMerge();

    /**
     * Creates the command that makes a two-parent merge changeset.
     *
     * @return a new {@link MergeCommand}
     */
    public abstract MergeCommand merge();

    /**
     * Creates the command that makes a single-parent squash.
     *
     * @return a new {@link SquashCommand}
     */
    public abstract SquashCommand squash();

    /**
     * Creates the graft command, which replaces rebase.
     *
     * @return a new {@link GraftCommand}
     */
    public abstract GraftCommand graft();

    // ---- exchange ----
    /**
     * Creates the command that pulls from a remote.
     *
     * @return a new {@link PullCommand}
     */
    public abstract PullCommand pull();

    /**
     * Creates the command that makes a bundle.
     *
     * @return a new {@link BundleCommand}
     */
    public abstract BundleCommand bundle();

    /**
     * Creates the command that applies a bundle.
     *
     * @return a new {@link UnbundleCommand}
     */
    public abstract UnbundleCommand unbundle();

    /**
     * Creates the command that clones a repository inside the server.
     *
     * @return a new {@link ForkCommand}
     */
    public abstract ForkCommand fork();

    /**
     * Creates the command that fetches missing LFS and largefile objects.
     *
     * @return a new {@link FetchObjectsCommand}
     */
    public abstract FetchObjectsCommand fetchObjects();

    /**
     * Creates the command that runs a clone-bundle check now.
     *
     * @return a new {@link CloneBundlesCommand}
     */
    public abstract CloneBundlesCommand cloneBundles();

    /**
     * Releases the resources.
     *
     * @apiNote A sibling handle releases nothing; only the handle opened first does. It does not throw.
     */
    @Override
    public abstract void close();
}
