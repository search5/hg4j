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
 * Result of {@code CommitCommand}. Immutable.
 *
 * @apiNote When {@code alreadyExisted} is true, bookmarks are still placed as usual and hooks run as for a normal
 *     commit. A later rollback does not delete the changeset that existed before.
 * @param node node of the new changeset; if a commit with the same input already exists, that node
 * @param alreadyExisted {@code true} if a commit with the same node already existed so no revision was added;
 *     the application can use it to avoid, for example, linking an issue twice
 * @param bookmarkMoves bookmarks this request moved or created, and the diverged names of the same body that it
 *     deleted; empty if none
 */
public record CommitResult(NodeId node, boolean alreadyExisted, List<BookmarkMove> bookmarkMoves) {}
