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
 * Creates a squash changeset: one with the single parent p1 whose tree is the merge result. Obtained with
 * {@code hg.squash()}.
 *
 * <p>Input, rejections, landing and dry run are the same as for {@link MergeCommand}.
 *
 * @apiNote Result: {@code MergeOutcome} can be {@code Created}, {@code Conflicted} or {@code NoChange} (the resulting tree equals
 * p1). A result without a new changeset ({@code NoChange}, conflict) moves no bookmark and publishes nothing.
 * @apiNote History: the filelog revisions of p2 are not made parents. Copy records are kept only when the operation in
 * Mercurial would leave them; an ancestor squash is the exception and keeps them (the same rule applies to folder moves, merge
 * history and symlinks).
 */
public interface SquashCommand extends ParentsMergeCommand<SquashCommand> {
}
