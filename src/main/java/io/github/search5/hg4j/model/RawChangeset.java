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
import java.util.List;
import java.util.Map;

/**
 * The <b>original bytes</b> of a changeset's text.
 *
 * <p>It returns unchanged bytes even if the user, description, branch, file names or extra values are not
 * UTF-8. {@code Changeset.raw()} is filled only when {@code LogCommand.setIncludeRaw} or
 * {@code ChangesetsCommand.setIncludeRaw} is on. This is the only type that turns extra values into a byte map;
 * {@code Changeset.extra()} stays a string map, and this is the way to read back a value written with
 * {@code addExtra(String, byte[])}.
 *
 * @apiNote Off by default to save memory. The arrays are copies, so do not rely on {@code equals}.
 * @param user author text bytes
 * @param description description bytes (the whole text)
 * @param branch branch name bytes
 * @param files paths of changed files, in the order recorded in the changeset
 * @param extra keys and value bytes of the extra entries (keys sorted)
 */
public record RawChangeset(byte[] user, byte[] description, byte[] branch, List<RepoPath> files,
                           Map<String, byte[]> extra) {}
