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

import java.util.List;

/**
 * Result of {@code TreeMergeCommand}. Immutable.
 *
 * <p>It is the outcome of testing whether a merge is possible; nothing was written. If the merge is clean,
 * {@code conflicts} is empty. {@code additions} and {@code deletions} are differences against ours and equal the
 * tracked files (content and mode) right after {@code hg update ours; hg merge theirs}: a file with the same
 * content and mode as ours is not listed, and for a renamed file the new path is in {@code additions} and the old
 * path in {@code deletions} (if ours has it).
 *
 * <p>A conflicted file is always in {@code conflicts}, and also in {@code additions} when the result entry
 * differs from ours: for {@code content} the marked text; for {@code delete} where ours deleted it, the content and
 * mode of theirs; for {@code delete} where theirs deleted it and for {@code binary}, ours content and mode, only
 * when the mode differs from ours. {@code symlink} keeps ours and is not listed, and conflicted files are not in
 * {@code deletions}.
 *
 * @apiNote The handles in the lists must be used on the same thread and only while the {@code Hg} is open.
 * @param conflicts all conflicted files, in byte order of the path
 * @param additions files to add to or change in ours, in byte order
 * @param deletions paths of files to delete from ours, in byte order
 * @param warnings warnings that are not conflicts
 */
public record TreeMergeResult(List<ConflictedFile> conflicts, List<MergedFile> additions, List<String> deletions,
                              List<MergeWarning> warnings) {}
