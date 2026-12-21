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
package io.github.search5.hg4j.query;

import java.util.List;

/**
 * One hunk of a unified diff.
 *
 * <p>Start lines are 1-based; when a count is 0 the start is the number of the line before (0 at the very
 * beginning). A count of 1 is not omitted (the text form is {@code @@ -1,1 +1,1 @@}). The number of each line is
 * found by counting from the start (both sides for context, A for removed, B for added).
 *
 * @param oldStart start line on side A
 * @param oldCount number of lines on side A
 * @param newStart start line on side B
 * @param newCount number of lines on side B
 * @param lines the lines; within one changed region all removed lines come first and added lines follow
 */
public record Hunk(int oldStart, int oldCount, int newStart, int newCount, List<DiffLine> lines) {}
