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
package io.github.search5.hg4j.server;

import io.github.search5.hg4j.NodeId;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * One obsolescence marker that a request wants to add to the repository.
 *
 * @param precursor the node that is marked obsolete; the changeset need not exist in the repository
 * @param successors the nodes that replace it; empty means the changeset was pruned
 * @param flags the marker flags
 * @param time the time the marker was made, in seconds since the epoch
 * @param tzSeconds the time zone offset in seconds
 * @param parents the parents of the precursor, or {@code null} if the marker does not record them
 * @param metadata the key/value pairs of the marker in order; keys and values are raw bytes shown as ISO-8859-1 text, and a
 *     key may occur more than once, so this is a list
 */
public record ObsMarker(NodeId precursor, List<NodeId> successors, int flags, double time, int tzSeconds,
        @Nullable List<NodeId> parents, List<Map.Entry<String, String>> metadata) {}
