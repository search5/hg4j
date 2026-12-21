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

import io.github.search5.hg4j.NodeId;
import org.jspecify.annotations.Nullable;

/**
 * Result of {@code RollbackCommand}. A preview ({@code setDryRun(true)}) has the same shape.
 *
 * @param applied whether the rollback was really done; {@code false} for a preview
 * @param transactionName name of the transaction that was (or would be) rolled back, as written by undo, for
 *     example {@code serve}, {@code pull} or {@code commit}
 * @param removedChangesets number of changesets that disappear (or would)
 * @param tipAfter node of the visible changeset with the highest revision number after the rollback (for a
 *     preview, as it would be); the zero node if there is none
 * @param bookmarksNotRolledBack whether the "bookmarks file did not exist" entry of an undo written by
 *     Mercurial through a share was skipped, so bookmarks were not rolled back (an undo written by this library
 *     never has it). Even if {@code false}, the content of the deleted {@code .hg/bookmarks} stays in
 *     {@code .hg/bookmarks.rollback.bak} (or {@code .rollback.N.bak})
 * @param bookmarksPreservedAs name of the file (inside that {@code .hg}, not a path) that keeps the content of the
 *     deleted bookmarks; {@code null} if nothing was deleted or for a preview. To restore them a person moves it
 *     back to {@code bookmarks}
 */
public record RollbackResult(boolean applied, String transactionName, long removedChangesets,
                             NodeId tipAfter, boolean bookmarksNotRolledBack,
                             @Nullable String bookmarksPreservedAs) {}
