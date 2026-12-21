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

import io.github.search5.hg4j.BookmarkMove;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.Phase;
import java.util.List;

/**
 * Result of {@code PullCommand}. Immutable.
 *
 * <p>If there is nothing new, every list is empty and the call succeeds (Mercurial's {@code no changes found}). A pull that brings no
 * changeset can still move the phases of changesets that already exist ({@code phaseChanges}); against a non-publishing remote, for
 * example, a local secret changeset that is draft on the remote becomes draft.
 * The phase of new changesets is not in this object: with {@code setNewAsSecret(true)} they are all
 * {@code SECRET}, otherwise it follows whether the remote publishes. {@code newNodes} grows with the number of
 * revisions, at some tens of bytes per revision.
 *
 * @apiNote The result never contains a password.
 * @param newNodes nodes of the changesets that came in, in the order applied; the way to tell which changesets
 *     are new
 * @param bookmarkMoves bookmarks created or moved, including newly created diverged names {@code X@n}
 * @param phaseChanges phase changes of changesets that existed before this pull (for example draft becoming
 *     public against a publishing server)
 * @param skippedBookmarks remote bookmarks that were not applied
 * @param unfetchedObjects LFS and largefile objects that could not be received; the failure of one object does
 *     not cancel the pull
 * @param obsMarkers what the received obsolescence markers changed ({@link ObsMarkerEffects#NONE} when the evolution exchange is off)
 * @param usedCloneBundle whether the pull started from a clone bundle; the clone bundle and the pull that follows
 *     it are one transaction
 */
public record PullResult(List<NodeId> newNodes, List<BookmarkMove> bookmarkMoves, List<PhaseChange> phaseChanges,
                         List<SkippedBookmark> skippedBookmarks, List<UnfetchedObject> unfetchedObjects,
                         boolean usedCloneBundle, ObsMarkerEffects obsMarkers) {

    /** Creates a result without marker effects. */
    public PullResult(List<NodeId> newNodes, List<BookmarkMove> bookmarkMoves, List<PhaseChange> phaseChanges,
            List<SkippedBookmark> skippedBookmarks, List<UnfetchedObject> unfetchedObjects, boolean usedCloneBundle) {
        this(newNodes, bookmarkMoves, phaseChanges, skippedBookmarks, unfetchedObjects, usedCloneBundle, ObsMarkerEffects.NONE);
    }

    /**
     * One phase change of a changeset that already existed. Phases only move toward more public (secret to
     * draft, draft to public).
     *
     * @param node the changeset
     * @param oldPhase the phase before
     * @param newPhase the phase after
     */
    public record PhaseChange(NodeId node, Phase oldPhase, Phase newPhase) {}
}
