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

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.BookmarkResult;

/**
 * Sets (creates or moves), deletes or renames one bookmark. Obtained with {@code hg.bookmark()}.
 *
 * <p>Exactly one operation per call (mixing them throws {@code IllegalArgumentException}): set = {@link #setName} +
 * {@link #setTarget}; delete = {@link #setName} + {@link #setDelete}{@code (true)}; rename = {@link #setName} (old) +
 * {@link #setRename} (new). Example: {@code hg.bookmark().setName("yona/pr-1").setTarget(node).call()}.
 *
 * @apiNote Write command: takes the repository lock and one transaction (name {@code bookmark}, file {@code bookmarks}).
 * Phases and changesets are not changed. One command handles one name only. The command reads the active bookmark file
 * ({@code .hg/bookmarks.current}) but never sets it: after a rename the file follows the new name, and deleting the active
 * bookmark, or placing it on a target that is not the working directory parent, removes the file. The file lives outside
 * the transaction, so a rollback does not restore it, and a failure of that last step does not fail the finished operation. Names excluded from exchange are still accepted by this local operation.
 * @apiNote {@link #setForce}: when setting, moves an existing name (divergent names are not deleted); when renaming, overwrites an
 * existing new name; also allows a name equal to a branch name. Without force, setting follows the divergent-name rule: it moves
 * forward and removes divergent names of the same head ({@link BookmarkResult#removedDivergent()}).
 * @apiNote Optimistic concurrency: {@link #setExpectedTarget} (only if the old target is this node) or {@link #setExpectedAbsent}
 * (only if the name is absent) is compared with the current value inside the lock; a mismatch raises {@code CONCURRENT}. Giving
 * both throws {@code IllegalArgumentException}.
 * @apiNote The target is resolved in the range of the handle (a bookmark pointing at a secret changeset needs
 * {@code hg.includingSecret().bookmark()}). A hidden target is always rejected. Name checks reject {@code :}, NUL, line breaks,
 * {@code tip}, {@code .}, {@code null}, whitespace-only names and integers.
 * @apiNote Errors: {@code HgLookupException(UNKNOWN | HIDDEN)} for the target; {@code HgRejectedException} with {@code BOOKMARK}
 * (bad name, name exists, name to delete missing, new name exists), {@code CONCURRENT} or {@code HOOK} (pretxnclose-bookmark);
 * {@code HgRepositoryException(LOCKED | ABANDONED | ROLLBACK_INCOMPLETE | IO)}; {@code HgCancelledException}. After any rejection
 * the {@code bookmarks} file is byte-identical to before.
 */
public interface BookmarkCommand
        extends HgCommand<BookmarkResult>, CancellableCommand<BookmarkCommand>, HookedCommand<BookmarkCommand> {

    /**
     * Sets the bookmark name (required).
     *
     * @param name bookmark name; surrounding whitespace is trimmed
     * @return this command
     */
    BookmarkCommand setName(String name);

    /**
     * Sets the node to point at (required when setting).
     *
     * @param target target node
     * @return this command
     */
    BookmarkCommand setTarget(NodeId target);

    /**
     * Widens what is allowed (see the type description).
     *
     * @param force {@code true} to force; default {@code false}
     * @return this command
     */
    BookmarkCommand setForce(boolean force);

    /**
     * Selects deletion.
     *
     * @param delete {@code true} to delete the named bookmark
     * @return this command
     */
    BookmarkCommand setDelete(boolean delete);

    /**
     * Selects renaming (required for rename).
     *
     * @param newName the new name
     * @return this command
     */
    BookmarkCommand setRename(String newName);

    /**
     * Requires the current target to equal the given node.
     *
     * @param expected expected old target
     * @return this command
     */
    BookmarkCommand setExpectedTarget(NodeId expected);

    /**
     * Requires the name to be absent.
     *
     * @param expectedAbsent {@code true} to require absence
     * @return this command
     */
    BookmarkCommand setExpectedAbsent(boolean expectedAbsent);

    @Override
    BookmarkResult call() throws HgLookupException, HgRejectedException, HgRepositoryException, HgCancelledException;
}
