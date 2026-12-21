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
import io.github.search5.hg4j.RepoPath;
import io.github.search5.hg4j.query.FileStatusKind;

/**
 * One changed file between two changesets.
 *
 * @apiNote This is a candidate list: a file can appear as modified because its filelog node differs although
 *     its content and kind are the same, in which case {@code diff} has no entry for it.
 * @param status added, modified or removed
 * @param path the path (the B-side path for an addition or modification, the A-side path for a removal)
 * @param copySource the copy source path seen from the A side (following intermediate copy records; it can also
 *     be set on a modification), or {@code null}. If the source also remains in B it is a copy, otherwise a
 *     rename, and the source of a rename also appears as a {@code REMOVED} entry
 * @param oldKind kind on the A side, or {@code null}
 * @param newKind kind on the B side, or {@code null}
 * @param rawPath the original bytes of {@code path}
 * @param rawCopySource the original bytes of {@code copySource}, or {@code null}
 */
public record FileStatus(FileStatusKind status, String path, @Nullable String copySource, @Nullable FileKind oldKind,
                         @Nullable FileKind newKind, RepoPath rawPath, @Nullable RepoPath rawCopySource) {}
