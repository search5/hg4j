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

import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.Changeset;
import java.util.Collection;

/**
 * Returns the changesets that are in B but not ancestors of A, in descending revision order, lazily. Obtained with
 * {@code hg.range()}.
 *
 * <p>This is Mercurial's {@code reverse(::B - ::A)}, used for the commit list of a pull request or for pushed commits. Both
 * inputs are required.
 *
 * @apiNote Scope: both inputs are resolved in the scope of the handle. A failure of the library's own kinds while iterating the cursor is reported as
 * {@code HgCursorException}; an unexpected programming error leaves as {@code HgInternalException}.
 */
public interface RangeCommand extends HgCommand<HgCursor<Changeset>> {

    /**
     * Sets B, the candidate set.
     *
     * @param include a changeset; it and its ancestors are candidates
     * @return this command
     */
    RangeCommand setInclude(NodeId include);

    /**
     * Sets A, the excluded side.
     *
     * @param exclude a changeset; it and its ancestors are excluded
     * @return this command
     */
    RangeCommand setExclude(NodeId exclude);

    /**
     * Sets several excluded changesets, {@code reverse(::B - ::(A1 + A2 + ...))}.
     *
     * @apiNote Useful for selecting only what a push added, by excluding the targets of all bookmarks that differ from their old
     * value at once. If combined with {@link #setExclude(NodeId)}, the later call replaces the earlier one.
     *
     * @param exclude changesets whose union with their ancestors is excluded
     * @return this command
     */
    RangeCommand setExclude(Collection<NodeId> exclude);

    /**
     * Returns the range.
     *
     * @return changesets in descending revision order
     * @throws HgLookupException if an input cannot be resolved, or on timeout or cancellation
     * @throws HgRepositoryException on corruption or I/O failure
     */
    @Override
    HgCursor<Changeset> call() throws HgLookupException, HgRepositoryException;

    /**
     * Sets the deadline of one call.
     *
     * @apiNote The deadline is counted from the start of {@code call()}; when it passes, the call fails with
     * {@code HgLookupException(TIMEOUT)} and there is no partial result. An interrupted thread gives {@code CANCELLED}. The
     * default is no deadline (only interruption is observed). The returned cursor is lazy: every {@code hasNext} and
     * {@code next} checks the same deadline and reports expiry as {@code HgCursorException}; items already returned stay valid.
     * Inside long loops the check runs about every 1024 steps. Same contract as {@link StatusCommand#setTimeout}.
     *
     * @param timeout positive duration
     * @return this command
     */
    RangeCommand setTimeout(java.time.Duration timeout);
}
