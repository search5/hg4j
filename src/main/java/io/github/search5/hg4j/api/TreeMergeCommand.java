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

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.TreeMergeResult;

/**
 * Tests whether two changesets can be merged, without writing anything. Obtained with {@code hg.treeMerge()}.
 *
 * <p>This is the usual form of the application question "can this be merged". Required input: {@code setOurs} and
 * {@code setTheirs} (40-digit nodes). Optional: {@code setBase} (the default is the lowest-common-ancestor rule; the null node
 * means the empty tree), union and labels. The result {@code TreeMergeResult} lists all conflicting files with their kind, the
 * files to add or change on top of ours (content through a handle read per file), the files to delete from ours, and warnings. A
 * conflict is not an exception.
 *
 * @apiNote Side effects: none. Nothing is written (store, caches, objects, lock files, temporary files), and no lock or hook is
 * used. A call sees one consistent snapshot of the repository from its start.
 * @apiNote Ancestors: ancestor relations are not rejected. If ours is an ancestor of theirs, the result has no conflict and holds
 * the whole difference from ours to theirs; if theirs is an ancestor of ours or equal, the result is empty with no conflict. This
 * does not depend on branch names.
 * @apiNote Secret scope: a secret changeset is {@code UNKNOWN} by default; only a command made from a handle of
 * {@code hg.includingSecret()} accepts it.
 * @apiNote Limits: if the largest input text of one file exceeds {@code HgLimits.mergeFileMaxBytes} (default 128 MiB), or the
 * one with most lines exceeds {@code HgLimits.mergeFileMaxLines} (default 8 Mi lines), the call fails with
 * {@code HgLimitException(TOO_LARGE)}; the size check happens before the content is read.
 * @apiNote Missing LFS objects: {@code call()} throws {@code LFS_MISSING} only if an object's content is needed to decide a
 * conflict or build the lists. Other files are answered as far as they can be decided without objects, and the
 * {@code LFS_MISSING} of a file without its object appears where its content is opened ({@code MergedFile.openContent}).
 * @apiNote Cancellation: observed also during line merging.
 * @apiNote Errors: {@code HgLookupException} ({@code UNKNOWN}, {@code HIDDEN}, {@code LFS_MISSING}, {@code CENSORED}),
 * {@code HgLimitException} ({@code TOO_LARGE}, {@code RESOURCE}), {@code HgRejectedException} ({@code USAGE}),
 * {@code HgRepositoryException} ({@code IO}, {@code CORRUPT}) and {@code HgCancelledException}.
 */
public interface TreeMergeCommand extends HgCommand<TreeMergeResult>, CancellableCommand<TreeMergeCommand> {

    /**
     * Sets the receiving side (required).
     *
     * @param ours receiving changeset
     * @return this command
     */
    TreeMergeCommand setOurs(NodeId ours);

    /**
     * Sets the side merged in (required).
     *
     * @param theirs changeset to merge in
     * @return this command
     */
    TreeMergeCommand setTheirs(NodeId theirs);

    /**
     * Sets the merge base.
     *
     * @param base base changeset; {@code null} (default) chooses it by the common-ancestor rule, and the null node
     *        ({@code NodeId.zero()}) means the empty tree
     * @return this command
     */
    TreeMergeCommand setBase(@Nullable NodeId base);

    /**
     * Merges {@code .hgsigs} at the root as a union; see {@link MergingCommand#setUnionHgsigs}.
     *
     * @param union {@code true} to merge as a union; default {@code false}
     * @return this command
     */
    TreeMergeCommand setUnionHgsigs(boolean union);

    /**
     * Sets the labels of the conflict marker text; see {@link MergingCommand#setMarkerLabels}.
     *
     * @param ours label of the receiving side
     * @param theirs label of the other side
     * @return this command
     */
    TreeMergeCommand setMarkerLabels(@Nullable String ours, @Nullable String theirs);

    /**
     * Runs the test.
     *
     * @return conflicts, files to add or change, files to delete and warnings
     * @throws HgRepositoryException on corruption or I/O failure
     * @throws HgLookupException if an input is unknown, hidden or lacks an LFS object, or a revision is censored
     * @throws HgRejectedException if the input is rejected
     * @throws HgLimitException if a merge limit is exceeded
     * @throws HgCancelledException on cancellation or timeout
     */
    @Override
    TreeMergeResult call() throws HgRepositoryException, HgLookupException, HgRejectedException, HgLimitException,
            HgCancelledException;
}
