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
package io.github.search5.hg4j.internal.exchange.apply;

import io.github.search5.hg4j.internal.query.ObjectFetch;
import java.util.List;

/**
 * Outcome of one change application: the new changesets in revision order (20-byte nodes), bookmark moves and phase changes.
 *
 * @param newNodes nodes of the changesets that were added, in revision order
 * @param bookmarkMoves bookmarks that changed
 * @param phaseChanges changesets whose phase changed (including the new changesets)
 * @param skippedBookmarks remote bookmarks that were skipped, with the reason
 * @param ignoredBookmarkEntries number of entries ignored in the bundle's {@code bookmarks} part
 * @param lfsRequirementAdded whether this application added the {@code lfs} requirement
 * @param largefilesRequirementAdded whether this application added the {@code largefiles} requirement
 * @param objectWants LFS and largefile objects referenced by the new file revisions (with the changeset that holds the revision)
 * @param objectFailures objects that were wanted but could not be fetched (only when a fetch function was supplied)
 */
public record ApplyResult(List<byte[]> newNodes, List<BookmarkChange> bookmarkMoves, List<PhaseChange> phaseChanges,
        List<SkippedBookmark> skippedBookmarks, int ignoredBookmarkEntries, boolean lfsRequirementAdded,
        boolean largefilesRequirementAdded, List<ObjectFetch.Want> objectWants,
        List<ObjectFetch.Failure> objectFailures) {

    /**
     * Move of one bookmark.
     *
     * @param name the bookmark name
     * @param oldNode the previous node, or {@code null} when the bookmark is new
     * @param newNode the new node, or {@code null} when the bookmark was deleted
     */
    public record BookmarkChange(String name, byte @org.jspecify.annotations.Nullable [] oldNode,
            byte @org.jspecify.annotations.Nullable [] newNode) {}

    /**
     * Phase move of one changeset (0 public, 1 draft, 2 secret).
     *
     * @param node the changeset node
     * @param oldPhase the previous phase; for a new changeset, the receiver's default
     * @param newPhase the phase after the application
     */
    public record PhaseChange(byte[] node, int oldPhase, int newPhase) {}

    /**
     * A remote bookmark that was skipped.
     *
     * @param name the bookmark name
     * @param reason why it was skipped
     */
    public record SkippedBookmark(String name, Reason reason) {
        /** Why the bookmark was skipped. */
        public enum Reason {
            /** The name is excluded from the exchange. */
            EXCLUDED,
            /** The name is not a valid bookmark name. */
            INVALID_NAME,
            /** The node is not valid. */
            INVALID_NODE,
            /** Every number for a diverged name is already taken. */
            DIVERGENT_NUMBER_EXHAUSTED
        }
    }
}
