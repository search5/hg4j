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
package io.github.search5.hg4j.api;

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.Changeset;
import java.util.Collection;
import java.util.Map;

/**
 * Fetches changeset information for many nodes at once. Obtained with {@code hg.changesets()}.
 *
 * <p>Use it for nodes you already know (for example {@code ChangegroupContext.nodes()} in a push hook, or the parents on a
 * commit screen); list-shaped commands ({@code log}, {@code range}) return the same {@link Changeset}.
 *
 * @apiNote The result {@code Map} keeps request order (first insertion, duplicates removed). Unknown nodes, nodes not visible in
 * the handle's range (secret, hidden) and the null node are omitted without an exception. Memory grows with the number of nodes,
 * so callers should request in chunks.
 */
public interface ChangesetsCommand extends HgCommand<Map<NodeId, Changeset>> {

    /**
     * Adds one node.
     *
     * @param node node to look up
     * @return this command
     */
    ChangesetsCommand addNode(NodeId node);

    /**
     * Sets the nodes, replacing any added earlier.
     *
     * @param nodes nodes to look up
     * @return this command
     */
    ChangesetsCommand setNodes(Collection<NodeId> nodes);

    /**
     * Chooses whether {@code Changeset.raw()} is filled.
     *
     * @param includeRaw {@code true} to fill it; default {@code false}
     * @return this command
     */
    ChangesetsCommand setIncludeRaw(boolean includeRaw);

    @Override
    Map<NodeId, Changeset> call() throws HgRepositoryException;
}
