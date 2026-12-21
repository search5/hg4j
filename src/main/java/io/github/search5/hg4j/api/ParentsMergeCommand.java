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
import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.MergeOutcome;
import java.time.OffsetDateTime;

/**
 * Common input of merge and squash, which take two parents (p1 and p2). {@link MergeCommand} and {@link SquashCommand} extend
 * this interface; the result is a {@code MergeOutcome}.
 *
 * @apiNote Rejections (if several apply, which kind is reported is unspecified): a user or message that is empty after trimming,
 * or a date out of range, gives {@code USER}, {@code MESSAGE} or {@code DATE} before the repository is read; p1 equal to p2
 * gives {@code ANCESTOR}; without the ancestor option, p2 being an ancestor of p1 gives {@code ANCESTOR}, and p1 being an ancestor
 * of p2 with the same branch name on both gives {@code NOTHING} (different branch names are allowed). A squash whose resulting
 * tree equals p1 returns {@code NoChange}.
 * @apiNote Roots and closed heads: two roots without a common ancestor can be merged. Closed heads are accepted as p1 or p2, and
 * the result never carries {@code close}.
 *
 * @param <C> the concrete command type
 */
public interface ParentsMergeCommand<C extends ParentsMergeCommand<C>> extends MergingCommand<C, MergeOutcome> {

    /**
     * Sets p1, the receiving side (required).
     *
     * @param p1 first parent of the result; the only parent of a squash
     * @return this command
     */
    C setP1(NodeId p1);

    /**
     * Sets p2, the side merged in (required).
     *
     * @param p2 second parent; a secret changeset is {@code UNKNOWN} unless the handle includes secret changesets
     * @return this command
     */
    C setP2(NodeId p2);

    /**
     * Sets the user (required unless this is a dry run).
     *
     * @param user commit author
     * @return this command
     */
    C setUser(HgUser user);

    /**
     * Sets the commit message (required unless this is a dry run).
     *
     * @param message message; leading and trailing whitespace is trimmed, and an empty result is rejected with {@code MESSAGE}
     * @return this command
     */
    C setMessage(String message);

    /**
     * Sets the commit time and time zone.
     *
     * @apiNote The default is the environment clock. A dry run needs no user or message, but its {@code node} is {@code null}
     * unless both are given; the date is optional (without it the current time is used).
     *
     * @param date commit time with offset
     * @return this command
     */
    C setDate(OffsetDateTime date);

    /**
     * Sets the branch of the result.
     *
     * @apiNote The default is the branch of p1. The name of either parent's branch is accepted; any other name that already
     * exists is rejected with {@code BRANCH}. Merge has no force input, unlike {@code CommitCommand#setForceBranch}.
     *
     * @param branch branch name
     * @return this command
     */
    C setBranch(BranchName branch);

    /**
     * Sets the merge base.
     *
     * @apiNote If given, only this base is used (the null node gives {@code UNKNOWN}); if {@code null}, the bases are chosen from
     * the common ancestors. A secret base is {@code UNKNOWN} unless the handle includes secret changesets. Pass the same value to a
     * dry run. Same meaning as {@code setBase} of {@code TreeMergeCommand} and {@code GraftCommand}.
     *
     * @param base base changeset, or {@code null} to choose automatically
     * @return this command
     */
    C setBase(@Nullable NodeId base);

    /**
     * Adds an extra entry to the new changeset.
     *
     * @apiNote An empty key, the keys {@code branch} and {@code close}, a key containing {@code :}, a NUL byte or a newline, and
     * a value containing a NUL byte are rejected with {@code EXTRA} (Mercurial 7.2 accepts some of these but reads them back as
     * a different entry).
     *
     * @param key extra key
     * @param value extra value
     * @return this command
     */
    C addExtra(String key, byte[] value);

    /**
     * Allows merging with an ancestor.
     *
     * @apiNote When enabled, a p2 that is an ancestor of p1, and a p1 that is an ancestor of p2 with the same branch name (the
     * {@code --no-ff} style merge and the most common squash shape), are not rejected. p1 equal to p2 is always {@code ANCESTOR}.
     * An ancestor squash records copy information. Pass the same value to a dry run. This option has no Mercurial counterpart.
     *
     * @param allow {@code true} to allow; default {@code false}
     * @return this command
     */
    C setAllowAncestorMerge(boolean allow);

    /**
     * Runs the merge, or the preview when {@code setDryRun(true)} was set.
     *
     * @return the outcome
     * @throws HgRepositoryException on repository errors; see {@link MergingCommand} for the kinds
     * @throws HgLookupException if an input changeset is unknown, hidden or has a missing LFS object
     * @throws HgRejectedException if the input is rejected
     * @throws HgLimitException if a merge limit is exceeded
     * @throws HgCancelledException on cancellation or timeout
     */
    @Override
    MergeOutcome call() throws HgRepositoryException, HgLookupException, HgRejectedException, HgLimitException,
            HgCancelledException;
}
