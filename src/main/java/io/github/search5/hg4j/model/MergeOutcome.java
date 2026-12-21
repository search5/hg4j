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
 * Result of {@code MergeCommand} and {@code SquashCommand}.
 *
 * <p>{@code setDryRun(true)} uses <b>the same {@code call()}, the same result type and the same
 * exceptions</b>; only {@code Created.written} differs. The decision code is a single path, so a dry-run and a
 * real run cannot disagree. In Kotlin, branch with
 * {@code when (outcome) { is Created -> ...; is Conflicted -> ...; is NoChange -> ... }}.
 *
 * @apiNote Conflicts and "no change" are results, not exceptions. A too-large file raises
 *     {@code HgLimitException} with kind {@code TOO_LARGE}, which is distinguished from a conflict by its type.
 * @apiNote {@code MergeCommand} never returns {@link NoChange}; an ancestor relation is rejected with
 *     {@code ANCESTOR} or {@code NOTHING}.
 */
public sealed interface MergeOutcome permits MergeOutcome.Created, MergeOutcome.Conflicted, MergeOutcome.NoChange {

    /**
     * The merge (or squash) changeset was created (or, in a dry-run, would be created).
     *
     * @apiNote A dry-run changes nothing in the repository, takes no lock and runs no hooks.
     * @param node node of the result changeset; in a dry-run the node that would be created, or {@code null}
     *     if the dry-run was not given both a user and a message (the time is optional; without it the current time is used)
     * @param written {@code true} if the repository was written; {@code false} for a dry-run
     * @param alreadyExisted the node to create already existed, so no revision was added. Bookmarks and
     *     publication are still applied, and a later {@code rollback} does not undo the earlier request's
     *     changeset. The application can use this to know whether a changeset was newly written
     * @param bookmarkMoves bookmarks moved, created or deleted by landing (in a dry-run, those that would be);
     *     empty if none
     * @param published {@code true} if the result and its ancestors were made public (in a dry-run, would be)
     */
    record Created(@Nullable NodeId node, boolean written, boolean alreadyExisted, List<BookmarkMove> bookmarkMoves,
                   boolean published) implements MergeOutcome {}

    /**
     * Conflict. The repository is unchanged, with no bookmark move and no publication.
     *
     * @param files <b>all</b> conflicted files, in byte order of the path
     */
    record Conflicted(List<ConflictedFile> files) implements MergeOutcome {}

    /** The result tree of a squash equals that of p1. The repository is unchanged. */
    record NoChange() implements MergeOutcome {}
}
