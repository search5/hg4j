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
import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.Phase;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * Information about one changeset. Immutable.
 *
 * <p>Text is UTF-8, or ISO-8859-1 if the bytes are not valid UTF-8. Only changesets visible in the scope of the
 * queried handle are created.
 *
 * <p>{@code date} is an {@code OffsetDateTime} with second resolution. Mercurial stores the zone as seconds west
 * of UTC (positive west); the offset here has the opposite sign.
 *
 * @apiNote If the stored zone is outside the range an {@code OffsetDateTime} accepts (plus or minus 18 hours),
 *     the offset is set to UTC and only the instant is kept. Reading does not check the range and keeps such
 *     zones, so {@code tzSeconds} also holds the stored <b>original value</b>. Use it when the application
 *     rewrites or moves the same changeset, for example to reproduce the same time notation.
 * @param node node of this changeset
 * @param parent1 first parent (the zero node if none)
 * @param parent2 second parent (the zero node if none)
 * @param user the author text
 * @param date time and zone; for an out-of-range zone the offset is UTC
 * @param tzSeconds the stored zone value in the changelog (seconds, positive west of UTC as in Mercurial, kept
 *     even if out of range)
 * @param files paths of changed files, in the order recorded in the changeset
 * @param description the whole description
 * @param branch the branch name
 * @param extra extra entries (keys sorted, including {@code close})
 * @param phase the effective phase of this changeset
 * @param obsolete whether it is the precursor of an obsolete marker (visible but a candidate to be hidden;
 *     hidden changesets are not listed at all)
 * @param raw the original bytes, filled only for a query made with {@code setIncludeRaw(true)}; otherwise
 *     {@code null}
 */
public record Changeset(NodeId node, NodeId parent1, NodeId parent2, HgUser user, OffsetDateTime date,
                        int tzSeconds, List<String> files, String description, BranchName branch, Map<String, String> extra,
                        Phase phase, boolean obsolete, @Nullable RawChangeset raw) {}
