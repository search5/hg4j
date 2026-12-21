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

import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.NodeId;

/**
 * How a write command (commit, tag, signature commit) names the <b>parent</b> of the new changeset. Choose
 * exactly one.
 *
 * <p><b>Preventing concurrent edits.</b> With {@link Node} or {@link Rev} the resolved parent is always that
 * value, so an expected parent prevents nothing: two commits on the same node both succeed and leave two heads,
 * which is normal behavior. To get "only if unchanged since the user saw it", use (1) a {@link Bookmark} or
 * {@link Node} parent with the command's {@code setBookmark(name, expected target)}, (2) a {@link Branch}
 * parent with {@code setExpectedParent}, or (3) for the first commit of an empty repository,
 * {@code Branch(default)} with the zero node as the expected parent.
 *
 * @apiNote Immutable and thread safe.
 * @apiNote The specification is resolved again inside the lock, from the state re-read there.
 * @apiNote In the default scope a secret parent counts as absent: naming it by node or number is not an
 *     explicit "include secret", so the result is {@code UNKNOWN}. To include it, use a handle from
 *     {@code hg.includingSecret()}. A hidden parent always gives {@code HIDDEN} and there is no input that
 *     lifts this. A visible obsolete parent is allowed.
 */
public sealed interface ParentSpec
        permits ParentSpec.Rev, ParentSpec.Node, ParentSpec.Bookmark, ParentSpec.Branch, ParentSpec.Root {

    /**
     * A revision number of this repository. A missing or secret revision gives {@code UNKNOWN}.
     *
     * @param value the revision number
     */
    record Rev(long value) implements ParentSpec {}

    /**
     * A full node.
     *
     * @param node the node
     */
    record Node(NodeId node) implements ParentSpec {}

    /**
     * The target of a bookmark. A missing bookmark, or a target outside the default scope, gives
     * {@code UNKNOWN}, except in the case of a bookmark expected to be absent.
     *
     * @param name the bookmark name
     */
    record Bookmark(String name) implements ParentSpec {}

    /**
     * A named branch: the open head with the highest revision number among the branch's heads in the default
     * scope, or, if all are closed, the highest closed head. If the name is {@code default} and there is no
     * changeset at all, there is no parent.
     *
     * @param name the branch name
     */
    record Branch(BranchName name) implements ParentSpec {}

    /**
     * No parent (the first commit). Use it when a bookmark is also given as "must not exist".
     */
    record Root() implements ParentSpec {}
}
