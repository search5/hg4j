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

import io.github.search5.hg4j.RepoPath;
import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.FileStatus;
import java.time.Duration;
import java.util.Collection;

/**
 * Lists the files that changed between two changesets (added, modified, removed) with their copy sources. Obtained with
 * {@code hg.status()}.
 *
 * <p>File contents are not read, only the manifest and copy records, so LFS and largefiles objects are not needed. Results are in
 * path byte order. The result is a <b>candidate list</b>: a file counts as modified when its filelog node differs even if the
 * content is equal. For real content comparison and line diffs use {@link DiffCommand}. The copy source is the path on the A side
 * reached by following the copy records of intermediate commits, and it can also be attached to a modified entry.
 *
 * @apiNote Other repository: with {@link #setOtherRepository}, B is a changeset of <b>another repository</b> (a fork). Each side
 * is resolved in the scope of its own handle, so including secret changesets on one side does not spread to the other. Copy
 * tracing works over the changesets of both repositories gathered into one history. If both revisions are the same, the cursor is
 * empty.
 * @apiNote Deadline: following copy sources has no step limit (each file revision is visited at most once), so a very long chain of renames
 * can take long. With {@link #setTimeout} the call ends with {@code HgLookupException(kind = TIMEOUT)} when the deadline passes
 * (no partial result); interrupting the calling thread gives {@code kind = CANCELLED}. Without a deadline (the default) there is
 * none.
 * @apiNote Errors: {@code HgLookupException(UNKNOWN | HIDDEN | AMBIGUOUS | TIMEOUT | CANCELLED)} and
 * {@code HgRepositoryException(CORRUPT | IO)}. A failure of the library's own kinds (for example {@code CORRUPT}, {@code TIMEOUT}) is reported as {@code HgCursorException}; an unexpected programming error ({@code RuntimeException}) is not wrapped and leaves as {@code HgInternalException}.
 */
public interface StatusCommand extends HgCommand<HgCursor<FileStatus>> {

    /**
     * Sets side A (required).
     *
     * @param from revision selector; the {@code null} revision is the empty tree
     * @return this command
     */
    StatusCommand setFrom(RevisionSelector from);

    /**
     * Sets side A (required).
     *
     * @param from resolved node
     * @return this command
     */
    StatusCommand setFrom(NodeId from);

    /**
     * Sets side B (required).
     *
     * @param to revision selector
     * @return this command
     */
    StatusCommand setTo(RevisionSelector to);

    /**
     * Sets side B (required).
     *
     * @param to resolved node
     * @return this command
     */
    StatusCommand setTo(NodeId to);

    /**
     * Restricts the result to paths.
     *
     * @param paths repository paths, not patterns: a file selects that file, a folder selects everything below it; the result is
     *        the union; if unset, everything is returned
     * @return this command
     */
    StatusCommand setPaths(Collection<String> paths);

    /**
     * Restricts the result to paths given as raw bytes. Use either this or {@link #setPaths}.
     *
     * @param paths repository paths
     * @return this command
     */
    StatusCommand setRepoPaths(Collection<RepoPath> paths);

    /**
     * Resolves B in {@code other} instead of this repository.
     *
     * @param other an open handle of the other repository
     * @return this command
     * @throws IllegalArgumentException if {@code other} was not opened by {@code Hg.open}
     */
    StatusCommand setOtherRepository(Hg other);

    /**
     * Sets the deadline of one call.
     *
     * @param timeout positive duration, counted from the start of the call; when it passes, the call fails with
     *        {@code HgLookupException(TIMEOUT)}; the default is no deadline
     * @return this command
     */
    StatusCommand setTimeout(Duration timeout);

    /**
     * Computes the status.
     *
     * @return the changed files in path byte order
     * @throws HgLookupException if a revision cannot be resolved, or on timeout or cancellation
     * @throws HgRepositoryException on corruption or I/O failure
     */
    @Override
    HgCursor<FileStatus> call() throws HgLookupException, HgRepositoryException;
}
