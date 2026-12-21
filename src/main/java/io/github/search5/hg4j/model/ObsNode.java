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
import io.github.search5.hg4j.Phase;

/**
 * One changeset in the result of a successor or predecessor lookup.
 *
 * @param node the node
 * @param phase the stored phase (public changesets are included with {@code PUBLIC}; archived and internal ones are {@code SECRET})
 * @param hidden whether the changeset is hidden; it can only be {@code true} when the handle's scope includes hidden changesets
 */
public record ObsNode(NodeId node, Phase phase, boolean hidden) {}
