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

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.query.TagVisibility;

/**
 * One tag. The list is ordered by (revision number pointed to, name), descending. The virtual tag {@code tip} is
 * always present.
 *
 * @param name the name; a tag with an empty name can exist
 * @param node the node it points to
 * @param local {@code true} if the value comes from {@code .hg/localtags}
 * @param visibility public or private marker. It is set <b>only for queries by a handle whose scope is wider than the default</b>
 *     (secret, or secret and hidden); for a handle in the default scope it is {@code null} (all are public). {@code PRIVATE}
 *     does not tell a tag that is private because of a secret changeset from one that is only hidden
 */
public record TagInfo(String name, NodeId node, boolean local, @Nullable TagVisibility visibility) {}
