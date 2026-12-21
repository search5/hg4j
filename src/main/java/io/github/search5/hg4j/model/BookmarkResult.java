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
import java.util.List;

/**
 * Result of {@code BookmarkCommand}.
 *
 * @param moves every bookmark that changed: a creation has a {@code null} old node, a deletion a {@code null}
 *     new node, and a rename is two entries (deletion of the old name and creation of the new). Empty if
 *     nothing changed
 * @param removedDivergent diverged names that were deleted along with it; force does not delete them
 */
public record BookmarkResult(List<BookmarkMove> moves, List<String> removedDivergent) {}
