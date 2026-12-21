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
package io.github.search5.hg4j.write;

import io.github.search5.hg4j.NodeId;

/**
 * The <b>expected target</b> of a bookmark that a write request moves or creates.
 *
 * @apiNote Immutable and thread safe.
 * @apiNote The expectation is checked inside the lock. If it differs, the request fails with
 *     {@code HgRejectedException} of kind {@code CONCURRENT} and nothing is written. When two requests with
 *     the same expected target overlap, exactly one succeeds.
 * @apiNote With no expectation (a {@code null} on the command), the bookmark is moved only if the name exists
 *     and points to the parent; a name that does not exist is rejected with kind {@code BOOKMARK}.
 */
public sealed interface BookmarkExpectation permits BookmarkExpectation.At, BookmarkExpectation.Absent {

    /**
     * The bookmark must point to this node (the state the caller saw).
     *
     * @param node the expected target
     */
    record At(NodeId node) implements BookmarkExpectation {}

    /**
     * The name must not exist yet. A new bookmark is created only when this is given. The name is checked
     * against the bookmark naming rules and a violation is rejected with kind {@code BOOKMARK}.
     */
    record Absent() implements BookmarkExpectation {}
}
