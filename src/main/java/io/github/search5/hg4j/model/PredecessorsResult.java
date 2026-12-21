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
import io.github.search5.hg4j.server.ObsMarker;
import java.util.List;

/**
 * The answer of {@code hg.predecessors()}.
 *
 * @param node the resolved 20-byte node of the target
 * @param markers the markers that list the target as a successor and whose precursor is in the repository and visible, in
 *     obsstore order
 * @param immediate the visible precursors of those markers, by ascending revision number
 * @param all every visible changeset from which the target can be reached by following markers backwards, by ascending revision
 *     number; the target itself only if it lies on a cycle
 */
public record PredecessorsResult(NodeId node, List<ObsMarker> markers, List<ObsNode> immediate, List<ObsNode> all) {}
