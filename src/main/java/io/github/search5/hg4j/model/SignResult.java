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
 * Result of {@code SignCommand}. Immutable.
 *
 * @param node node of the signature commit; {@code null} for a local signature ({@code setLocal(true)}) since no
 *     commit is made; if a commit with the same input already exists, that node
 * @param alreadyExisted whether a commit with the same node already existed
 * @param signatureCount number of signature lines written (equal to the number of targets; duplicate targets are
 *     counted per line)
 * @param bookmarkMoves bookmarks this request moved or created; empty for a local signature
 */
public record SignResult(@Nullable NodeId node, boolean alreadyExisted, int signatureCount, List<BookmarkMove> bookmarkMoves) {}
