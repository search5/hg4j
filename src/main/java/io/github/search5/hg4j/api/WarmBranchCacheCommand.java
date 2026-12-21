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

import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.BranchCacheWarmResult;

/**
 * Creates or refreshes the branch cache file {@code .hg/cache/hg4j-branchcache} on request. Obtained with
 * {@code hg.warmBranchCache()}.
 *
 * <p>The first branchmap or heads request on a repository that never had the cache, or after a change written directly by
 * Mercurial, computes over the whole changelog and is slow (about 0.7 s for 300,000 revisions and 1.5 s for 1,000,000, as
 * measured by the maintainers). Call this once before starting a server or right after publishing a repository.
 *
 * @apiNote Write command: it writes inside the repository write lock, atomically (temporary file, then rename), and writes
 * nothing if a file matching the current state already exists. Queries and server read requests never create this file and do
 * not warm it automatically. Nothing Mercurial reads (store, working copy, configuration) is changed. There are no hooks, events
 * or operation kind, and no {@code setHooks}.
 * @apiNote Scope: the command ignores the scope of the handle. The cache always describes the served (default) scope, so a handle
 * made by {@code hg.includingSecretAndHidden()} writes the same file and the wire branch map never shows hidden changesets.
 * @apiNote Cancellation and timeout ({@link CancellableCommand}): when the {@code setTimeout} deadline passes the call fails
 * with {@code HgCancelledException(TIMEOUT)}; when the progress monitor cancels or the calling thread is interrupted, with
 * {@code CANCELLED}. This is observed while waiting for the write lock and during the computation (about every 4096 revisions of
 * the changelog scan). If stopped, no cache or temporary file is created, so an existing file stays as it was. The progress
 * monitor receives one task named {@code "branch cache"} of unknown total size.
 * @apiNote Reading the repository state at the start follows the usual retry: if a rollback or recover by another process
 * overlaps the read, it is read again, up to 16 attempts; if the repository still keeps changing the call fails with
 * {@code HgRepositoryException(IO)}.
 * @apiNote Errors: {@code HgRepositoryException} with {@code LOCKED}, {@code ABANDONED} or {@code ROLLBACK_INCOMPLETE} (a leftover
 * transaction), or {@code IO} (the folder cannot be created, a read-only file system, a full disk). Creating the cache from the
 * read-only view inside a hook context throws {@code IllegalStateException} (already when the command is created).
 */
public interface WarmBranchCacheCommand extends HgCommand<BranchCacheWarmResult>, CancellableCommand<WarmBranchCacheCommand> {

    /**
     * Creates or refreshes the cache.
     *
     * @return the state: {@code CREATED}, {@code UPDATED}, {@code UNCHANGED} (already current, nothing written) or
     *         {@code UNAVAILABLE} (nothing written: a transaction is pending, the index is not supported, the repository
     *         changed while the cache was computed, the file could not be written, or the file would exceed 16 MiB)
     * @throws HgRepositoryException on lock failure, an abandoned transaction or I/O failure
     * @throws HgCancelledException on cancellation or timeout
     */
    @Override
    BranchCacheWarmResult call() throws HgRepositoryException, HgCancelledException;
}
