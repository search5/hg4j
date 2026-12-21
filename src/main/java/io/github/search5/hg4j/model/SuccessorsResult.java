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
 * The answer of {@code hg.successors()}.
 *
 * @param node the resolved 20-byte node of the target (not the text the caller gave)
 * @param fate what became of the target; see {@link SuccessorFate}
 * @param markers the markers whose precursor is the target, in obsstore order, with {@code successors} and {@code parents}
 *     reduced to the changesets visible in the scope
 * @param successorsPartial one flag per marker (same length and order): {@code true} if a successor was left out because it is
 *     not visible in the scope or not in the repository, so an empty successor list can be told from a real prune
 * @param immediate the visible successors named by those markers, by ascending revision number
 * @param finalSets the final replacement sets (only non-empty ones), in the order of the markers that made them
 * @param finalSetsOverflow {@code true} if there were too many sets to list (then {@code fate} is {@code DIVERGED} and
 *     {@code finalSets} is empty)
 * @param all every visible changeset reachable by following markers from the target, by ascending revision number; the target
 *     itself only if it lies on a cycle
 * @apiNote Naming: the {@code precursor} of a marker and the predecessors of this lookup are the same notion, as in Mercurial.
 */
public record SuccessorsResult(NodeId node, SuccessorFate fate, List<ObsMarker> markers, List<Boolean> successorsPartial,
        List<ObsNode> immediate, List<List<ObsNode>> finalSets, boolean finalSetsOverflow, List<ObsNode> all) {}
