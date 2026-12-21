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
import java.util.List;

/**
 * Result of {@code UnbundleCommand}. Immutable.
 *
 * <p>If there is no new changeset the call succeeds and {@code newNodes} is empty.
 *
 * @param newNodes nodes of the changesets that came in, in the order applied; only new ones receive a phase
 * @param ignoredBookmarkEntries number of entries <b>ignored</b> in the {@code bookmarks} part of the bundle; the
 *     bookmarks of a file are only format checked and are not created, moved or deleted. 0 if there is no such
 *     part
 * @param unfetchedObjects objects the received changesets point to that are not in the repository. An unbundle has
 *     no source to fetch objects from; the application moves them or fetches them again with
 *     {@code FetchObjectsCommand}
 * @param bookmarkMoves moves of the bookmark set with {@code setBookmark} in the same transaction; empty if not
 *     requested
 * @param obsMarkers what the received obsolescence markers changed ({@link ObsMarkerEffects#NONE} when the evolution exchange is off)
 */
public record UnbundleResult(List<NodeId> newNodes, int ignoredBookmarkEntries, List<UnfetchedObject> unfetchedObjects,
                             List<BookmarkMove> bookmarkMoves, ObsMarkerEffects obsMarkers) {

    /** Creates a result without marker effects. */
    public UnbundleResult(List<NodeId> newNodes, int ignoredBookmarkEntries, List<UnfetchedObject> unfetchedObjects,
            List<BookmarkMove> bookmarkMoves) {
        this(newNodes, ignoredBookmarkEntries, unfetchedObjects, bookmarkMoves, ObsMarkerEffects.NONE);
    }
}
