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
package io.github.search5.hg4j.model;

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.BookmarkMove;
import io.github.search5.hg4j.NodeId;
import java.util.List;

/**
 * Result of {@code GraftCommand}. It replaces rebase: each source is applied in turn on top of the destination,
 * and the outcome is <b>all or nothing</b>.
 *
 * <p>{@code setDryRun(true)} uses the same {@code call()}, the same result type and the same exceptions, and
 * performs the real merges in order (a later source is judged on top of the result of the earlier ones).
 *
 * @apiNote Conflicts and skipped sources are not exceptions; they are reported in the result.
 */
public sealed interface GraftOutcome permits GraftOutcome.Applied, GraftOutcome.Conflicted, GraftOutcome.NoChange {

    /**
     * One applied step (one source).
     *
     * @apiNote If every step has {@code alreadyExisted} true (or a {@code null} result), the call succeeded
     *     without a new changeset, so a {@code rollback} never undoes an earlier request because of it.
     * @param source the source node
     * @param result node of the new changeset; for a dry-run, the node that would be created (a graft without
     *     a given time uses the source's time, so it can always be answered). {@code null} if the "skip
     *     empty result" choice created no changeset
     * @param alreadyExisted the node to create already existed, so no revision was added (same meaning as
     *     {@code MergeOutcome.Created})
     * @param emptyResult whether the result was an empty changeset; by default an empty result still creates
     *     an empty changeset. {@code true} together with a {@code null} {@code result} means it was not
     *     created because of the "skip empty result" choice
     */
    record Step(NodeId source, @Nullable NodeId result, boolean alreadyExisted, boolean emptyResult) {}

    /**
     * Applied (or, in a dry-run, what would be applied).
     *
     * @param steps one step per applied source, in the order given; for a duplicated source only the first
     *     counts
     * @param skipped sources that were skipped, with the reasons
     * @param written {@code true} if the repository was written; {@code false} for a dry-run
     * @param bookmarkMoves bookmarks moved by landing ("the last result" is the last changeset created)
     * @param published whether the result and its ancestors were made public
     */
    record Applied(List<Step> steps, List<SkippedSource> skipped, boolean written, List<BookmarkMove> bookmarkMoves,
                   boolean published) implements GraftOutcome {}

    /**
     * Conflict. Everything created before was rolled back and later sources were not processed; the
     * repository is unchanged, with no bookmark move and no publication.
     *
     * @param blockedSource the source that was blocked
     * @param files <b>all</b> conflicted files of that source (marked text is based on the intermediate result
     *     of the earlier sources)
     * @param unprocessed sources not processed, in the order given
     * @param skipped sources skipped before this point
     */
    record Conflicted(NodeId blockedSource, List<ConflictedFile> files, List<NodeId> unprocessed,
                      List<SkippedSource> skipped) implements GraftOutcome {}

    /**
     * No new changeset was determined: all sources were skipped, or all were "skip empty result". The
     * repository is unchanged, with no bookmark move and no publication. This is not a rejection.
     *
     * @param skipped sources skipped, with the reasons
     * @param emptySources sources not created because the result was empty
     */
    record NoChange(List<SkippedSource> skipped, List<NodeId> emptySources) implements GraftOutcome {}
}
