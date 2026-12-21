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
import io.github.search5.hg4j.model.TreeEntry;

/**
 * Returns a folder tree of any revision in one request, without a working copy. Obtained with {@code hg.tree()}.
 *
 * <p>The result is a flat cursor of {@link TreeEntry} values in sort-key byte order, with a folder immediately before its
 * subtree: the direct children of a folder (depth 1, the default), n levels, or everything. The file set equals
 * {@code hg files -r R path:<folder>}. Only the requested part is read; entry objects for all files are not built.
 *
 * @apiNote Paging: read the cursor as a stream, or split a large tree with {@link #setAfterKey} (the {@code sortKey()} of the
 * last entry of the previous response) and {@link #setMaxEntries}. When continuing, pass the node again, not a name, because a
 * name may move in between. Size and last-change values are not computed unless requested with {@link #setIncludeSize} and
 * {@link #setIncludeLastChange}. The size of an LFS file is the pointer's size; the object is not read.
 * @apiNote Errors (thrown before the first entry): {@code HgLookupException(UNKNOWN)} for a missing revision or folder (the
 * path is not a pattern; {@code ..} and a leading {@code /} mean "missing"; the root of the null revision is an empty cursor),
 * {@code NOT_A_FOLDER} for a file path, and {@code HgRepositoryException(CORRUPT | IO)}. A failure of the library's own kinds while reading the cursor is
 * {@code HgCursorException} (an unexpected programming error is {@code HgInternalException}). Because the tree is produced lazily, errors in the file history read for
 * {@link #setIncludeSize} and {@link #setIncludeLastChange} (corruption, I/O) also surface as {@code HgCursorException} when the
 * entry is read, not from {@code call()}.
 * @apiNote Path input: {@code .} components and repeated or trailing {@code /} are removed first (as Mercurial's command line
 * does); a path with a {@code ..} component, an absolute path or a path with NUL gives the same
 * {@code HgLookupException(UNKNOWN)} as a missing path; the message does not reveal path structure.
 */
public interface TreeCommand extends HgCommand<HgCursor<TreeEntry>> {

    /**
     * Sets the revision (required).
     *
     * @param revision revision selector; wrap user text in {@code new RevisionSelector.Any(text)}
     * @return this command
     */
    TreeCommand setRevision(RevisionSelector revision);

    /**
     * Sets the revision (required).
     *
     * @param revision resolved node
     * @return this command
     */
    TreeCommand setRevision(NodeId revision);

    /**
     * Sets the folder path.
     *
     * @param folder repository path; empty or unset means the root. {@code .} components, repeated {@code /} and a trailing
     *        {@code /} are normalized
     * @return this command
     */
    TreeCommand setFolder(String folder);

    /**
     * Sets the folder as raw bytes.
     *
     * @param folder repository path
     * @return this command
     */
    TreeCommand setFolder(RepoPath folder);

    /**
     * Sets the depth.
     *
     * @param depth at least 1; 1 (the default) returns only the direct children
     * @return this command
     * @throws IllegalArgumentException if {@code depth} is below 1
     */
    TreeCommand setDepth(int depth);

    /**
     * Removes the depth limit, so the whole subtree is returned.
     *
     * @return this command
     */
    TreeCommand setUnlimitedDepth();

    /**
     * Starts after a sort key.
     *
     * @param afterKey entries strictly after this key are returned; usually the {@code sortKey()} of the last entry of the
     *        previous response, but any value is allowed
     * @return this command
     */
    TreeCommand setAfterKey(String afterKey);

    /**
     * Limits the number of entries.
     *
     * @param maxEntries positive maximum; unset means no limit
     * @return this command
     * @throws IllegalArgumentException if {@code maxEntries} is not positive
     */
    TreeCommand setMaxEntries(int maxEntries);

    /**
     * Selects whether file sizes are filled in.
     *
     * @param includeSize {@code true} to fill sizes; default {@code false}
     * @return this command
     */
    TreeCommand setIncludeSize(boolean includeSize);

    /**
     * Selects whether the last-change changeset of each entry is filled in (for a folder, the last changeset that changed
     * anything below it).
     *
     * @param includeLastChange {@code true} to fill it; default {@code false}
     * @return this command
     */
    TreeCommand setIncludeLastChange(boolean includeLastChange);

    /**
     * Returns the tree.
     *
     * @return entries in sort-key byte order; lazy, see {@link #setTimeout}
     * @throws HgLookupException if the revision or folder is unknown, hidden or not a folder, or on timeout or cancellation
     * @throws HgRepositoryException on corruption or I/O failure
     */
    @Override
    HgCursor<TreeEntry> call() throws HgLookupException, HgRepositoryException;

    /**
     * Sets the deadline of one call.
     *
     * @apiNote The deadline is counted from the start of {@code call()}; when it passes, the call fails with
     * {@code HgLookupException(TIMEOUT)} and there is no partial result. An interrupted thread gives {@code CANCELLED}. The
     * default is no deadline (only interruption is observed). The returned cursor is lazy: every {@code hasNext} and
     * {@code next} (including the search for the last-change changeset) checks the same deadline and reports expiry as
     * {@code HgCursorException}. Inside long loops the check runs about every 1024 steps. Same contract as
     * {@link StatusCommand#setTimeout}.
     *
     * @param timeout positive duration
     * @return this command
     */
    TreeCommand setTimeout(java.time.Duration timeout);
}
