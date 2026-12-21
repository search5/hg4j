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

import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.BranchHead;
import java.util.List;

/**
 * Lists branches (with their tips) or the heads of one branch. Obtained with {@code hg.branches()}.
 *
 * @apiNote Default: one {@code BranchHead} (name and branch tip) per branch, closed branches omitted, active branches first and
 * each group by tip number descending, like {@code hg branches}. Obsolete changesets count neither as heads nor as descendants, in every scope: a branch whose heads are all obsolete is not
 * listed even by a handle that includes hidden changesets.
 * With the default scope, secret changesets are excluded from head computation; hidden archived or internal changesets that are not
 * obsolete become heads only in the scope that includes hidden changesets.
 * @apiNote {@link #setIncludeClosed} adds closed branches ({@code hg branches -c}; the {@code state} of an entry is
 * {@code OPEN}, {@code INACTIVE} or {@code CLOSED}). {@link #setBranch} lists all heads of that branch by number descending
 * (state {@code OPEN} or {@code CLOSED}; closed heads are dropped if {@code setIncludeClosed(false)}). An unknown branch raises
 * {@code HgLookupException(UNKNOWN)}.
 */
public interface BranchesCommand extends HgCommand<List<BranchHead>> {

    /**
     * Includes closed branches (all heads closed).
     *
     * @param includeClosed {@code true} to include; default {@code false}
     * @return this command
     */
    BranchesCommand setIncludeClosed(boolean includeClosed);

    /**
     * Restricts the result to the heads of one branch.
     *
     * @param branch branch name; when unset the branch list is returned
     * @return this command
     */
    BranchesCommand setBranch(BranchName branch);

    @Override
    List<BranchHead> call() throws HgLookupException, HgRepositoryException;

    /**
     * Sets a deadline for one call, measured from the start of {@code call()}.
     *
     * @param timeout positive duration
     * @return this command
     * @apiNote When the deadline passes, {@code call()} throws {@code HgLookupException(TIMEOUT)} and returns no partial result;
     * an interrupted thread yields {@code CANCELLED}. The default is no deadline (only interrupts are honored). The check runs
     * inside long loops, roughly every 1024 steps, as in {@link StatusCommand#setTimeout}.
     */
    BranchesCommand setTimeout(java.time.Duration timeout);
}
