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

import io.github.search5.hg4j.NodeId;
import java.util.List;

/**
 * Context of {@link HookPoint#PRE_CHANGEGROUP} and {@link HookPoint#POST_CHANGEGROUP}.
 */
public interface ChangegroupContext extends HookContext {

    /**
     * Returns all changesets that came in with this request.
     *
     * @apiNote Filled only for the post hook ({@code POST_CHANGEGROUP}); for the pre hook the list is empty.
     * @return the nodes in the order they were applied (revision order)
     */
    List<NodeId> nodes();

    /**
     * Returns the existing changesets that this request released from secret to public (or to draft).
     *
     * <p>This notifies a request that only releases changesets and brings none, for example when an author
     * pushes a changeset referenced by a pull request.
     *
     * @apiNote Filled only for the post hook; empty for the pre hook and for a cancelled request. A Java hook
     *     at {@code POST_CHANGEGROUP} is called when there are new changesets or this list is not empty; a
     *     shell hook and the {@code incoming} hook are called only when there are new changesets.
     * @return the nodes in the order applied
     */
    List<NodeId> revealedNodes();
}
