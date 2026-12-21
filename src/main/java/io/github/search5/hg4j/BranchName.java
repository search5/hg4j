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
package io.github.search5.hg4j;

/**
 * Name of a named branch. The default branch is {@code default}.
 *
 * @apiNote The constructor does not validate; the writing command's {@code call()} does. It trims leading
 *     and trailing whitespace and rejects the name with {@code HgRejectedException} of kind {@code BRANCH}
 *     if it is empty, or is {@code tip}, {@code null} or {@code .}, is a decimal integer, or contains
 *     {@code :}, a line break or NUL.
 * @apiNote If the branch already exists and differs from the parent's branch, the command refuses unless
 *     force-branch is given.
 * @param value the branch name text
 */
public record BranchName(String value) {}
