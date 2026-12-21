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
package io.github.search5.hg4j.hooks;

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.BookmarkMove;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OperationKind;
import java.util.List;

/**
 * Context of {@link HookPoint#PRE_COMMIT_CHANGESET}: called once for each new changeset created by a write
 * that has no working copy.
 *
 * @apiNote If the hook returns {@code false} or throws, the whole request is cancelled and the application
 *     gets a rejection of kind {@code HOOK}. The reason of an {@code HgHookAbortException} is passed on as it
 *     is; the text of any other exception is kept only as the cause.
 * @apiNote The wire server's {@code PRE_PUSHKEY} is not called for these writes.
 */
public interface CommitContext extends HookContext {

    /**
     * Returns the node of the new changeset.
     *
     * @return the node
     */
    NodeId node();

    /**
     * Returns the parents.
     *
     * @return one or two nodes (two for a merge); the first commit has one zero node
     */
    List<NodeId> parents();

    /**
     * Returns the branch of the new changeset.
     *
     * @return the branch name
     */
    String branch();

    /**
     * Returns the author text.
     *
     * @return the author
     */
    String user();

    /**
     * Returns the kind of this write.
     *
     * @return one of {@code COMMIT}, {@code TAG}, {@code SIGN}, {@code MERGE}, {@code SQUASH}, {@code GRAFT}
     */
    OperationKind operation();

    /**
     * Returns the bookmarks this request moves.
     *
     * @return the moves; empty if none
     */
    List<BookmarkMove> bookmarkMoves();

    /**
     * Returns the tag names of a tag commit.
     *
     * @return the names; empty if this is not a tag commit
     */
    List<String> tagNames();

    /**
     * Returns the target of a tag commit.
     *
     * @return the target node, or {@code null} if this is not a tag commit
     */
    @Nullable NodeId tagTarget();
}
