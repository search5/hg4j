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

import io.github.search5.hg4j.RepoPath;
import io.github.search5.hg4j.NodeId;

/**
 * One file in a manifest.
 *
 * @apiNote The path string is built as UTF-8, or, if the path is not valid UTF-8, by reading the whole path as
 *     ISO-8859-1; passing the same string back yields the same entry. A largefiles repository shows the
 *     {@code .hglf/} standin path as it is, and LFS files are regular files.
 * @param path repository path, {@code /} separated, relative to the root
 * @param fileNode node of the filelog revision
 * @param kind file kind
 * @param rawPath the original bytes of the path; the implementation shares the same bytes as {@code path}
 */
public record ManifestEntry(String path, NodeId fileNode, FileKind kind, RepoPath rawPath) {}
