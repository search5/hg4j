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
 * Result of {@code TagCommand}. Immutable. The new tag commit and the change per name.
 *
 * @apiNote Even when a delete succeeds, the effective value can remain because of the {@code .hgtags} of another
 *     head. The application should read the result again with {@code hg.tags()}.
 * @param node node of the new tag commit; if a commit with the same input already exists, that node
 * @param alreadyExisted whether a commit with the same node already existed
 * @param changes the change per name, in input order
 * @param bookmarkMoves bookmarks this request moved or created
 */
public record TagResult(NodeId node, boolean alreadyExisted, List<TagChange> changes, List<BookmarkMove> bookmarkMoves) {

    /**
     * The change of one tag name.
     *
     * @param name the trimmed name
     * @param previous the effective value before the write; {@code null} if the name was not in the table, the
     *     zero node if it had been deleted or pointed to an unknown node
     * @param written the value written; the zero node for a delete
     */
    public record TagChange(String name, @Nullable NodeId previous, NodeId written) {}
}
