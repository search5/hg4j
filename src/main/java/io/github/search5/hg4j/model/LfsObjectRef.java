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

/**
 * Reference to one LFS object, as read from a pointer.
 *
 * <p>It is shared by every list of missing or unfetched objects: the {@code LFS_MISSING} error of a query, the
 * "object missing" entry of a diff, and the result of an import. It is a name, not content, so it can be created
 * even when the object is missing. A largefile is reported the same way, and the rules for {@code oid} and
 * {@code size} are the same as for {@link UnfetchedObject}.
 *
 * @param path path of one file that points to the object (one representative if several files share it)
 * @param oid object name: for LFS the 64 lower-case hex digits of the SHA-256 of the content, for a largefile the
 *     40-digit SHA-1, or {@code null} for a malformed standin that has no object name
 * @param size size written in the pointer, in bytes; -1 if unknown, as for a largefile
 * @param kind kind of object
 * @param changeset one changeset that points to the object, or {@code null} if unknown
 */
public record LfsObjectRef(String path, @Nullable String oid, long size, ObjectKind kind, @Nullable NodeId changeset) {}
