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
package io.github.search5.hg4j.api;

/**
 * Creates a three-way merge changeset with two parents. Obtained with {@code hg.merge()}.
 *
 * <p>The resulting node equals the one made by {@code hg update p1; hg merge p2; hg commit} without merge tool configuration
 * (an ancestor merge corresponds to {@code debugsetparents p1 p2} followed by a commit). Inputs and rejections are described in
 * {@link ParentsMergeCommand} and {@link MergingCommand}; use {@code setLanding} for bookmark and phase handling and
 * {@code setDryRun(true)} for a preview.
 *
 * @apiNote Result: {@code MergeOutcome.Created} (node, written flag, already-existed flag, moved bookmarks, published flag) or
 * {@code MergeOutcome.Conflicted} (all conflicting files; marked text via {@code openMarkedText()}). {@code NoChange} is never
 * returned: a merge whose result equals p1 still creates a changeset.
 * @apiNote Idempotence: if the changeset to be created already exists (the same input requested again), it is not added again
 * and its node is returned. A later {@code rollback} does not undo the changeset of the earlier request. If the node exists but is
 * hidden, the call fails with {@code HIDDEN}.
 * @apiNote Differences from Mercurial: swapped names are reported as a conflict, as in Mercurial; a criss-cross shape that
 * made Mercurial 7.2 abort in the middle of the merge in an earlier observation (it depends on the node order, and a later
 * observation could not reproduce it) is reported as a conflict and leaves the repository unchanged. Whether a merge is possible (for yona) is
 * answered by {@link TreeMergeCommand} or by a dry run of this command with the ancestor option.
 */
public interface MergeCommand extends ParentsMergeCommand<MergeCommand> {
}
