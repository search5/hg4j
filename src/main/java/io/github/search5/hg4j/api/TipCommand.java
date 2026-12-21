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

/**
 * Returns the node of the visible changeset with the highest revision number. Obtained with {@code hg.tip()}.
 *
 * @apiNote Scope: a default handle leaves out secret and hidden changesets; with {@code hg.includingSecretAndHidden()} the tip can be a hidden (obsolete) changeset. An empty repository gives the null node. The command takes no
 * input.
 */
public interface TipCommand extends HgCommand<NodeId> {

    /**
     * Returns the tip.
     *
     * @return the tip node, or the null node for an empty repository
     * @throws HgRepositoryException on corruption or I/O failure
     */
    @Override
    NodeId call() throws HgRepositoryException;
}
