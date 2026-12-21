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
import io.github.search5.hg4j.RepoPath;
import java.time.OffsetDateTime;

/**
 * Changeset that produced a line, and the file path at that time.
 *
 * @apiNote The author is the whole author text of the changeset (for example {@code Name <mail>}); the
 *     application shortens it for display. Text is UTF-8, or ISO-8859-1 if the bytes are not valid UTF-8.
 * @param node node of the originating changeset
 * @param rev revision number in this repository (the value of {@code hg -n}); it differs between repositories
 * @param author the author text as stored
 * @param date time and zone, with the same rules as {@code Changeset.date}
 * @param path path of the file in that changeset; it differs from the requested path when a copy or rename was
 *     followed (the value of {@code hg -f})
 */
public record AnnotateOrigin(NodeId node, int rev, String author, OffsetDateTime date, RepoPath path) {}
