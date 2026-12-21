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
package io.github.search5.hg4j.write;

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.Phase;

/**
 * The <b>landing choice</b> of a merge-style request (merge, squash, graft).
 *
 * <p>One transaction of a request covers the <b>result changeset, the bookmark move and the phase
 * publication</b>; a signature is not part of it. At no moment does a changeset that will not be published
 * appear public, or one that should be secret appear as draft.
 *
 * @apiNote Immutable and thread safe.
 * @apiNote When no changeset results (a conflict, a rejection, no change, everything skipped), the choice is
 *     not applied and the repository is unchanged. When the answer is a node that already existed, the
 *     bookmark and publication are still applied.
 * @apiNote The expected target is checked once <b>before</b> the merge is computed (if it already differs, the
 *     request fails with {@code CONCURRENT} even when it would have conflicts, and also in dry-run) and again
 *     inside the lock. When moving, diverged names of the same body (such as {@code main@x}) that point to an
 *     ancestor of the result are deleted. The bookmark moves even if the new result is not a descendant of
 *     the old target.
 * @param bookmark name of the bookmark to move or create; {@code null} moves no bookmark
 * @param expectation the expected target of the bookmark ({@code At}) or "must not exist" ({@code Absent});
 *     required when {@code bookmark} is set. If the target is a named branch without a bookmark there is no
 *     such protection, so the application should pass a bookmark
 * @param publish {@code true} makes the result and all its ancestors public
 * @param phase the phase of the result; the rule that it is at least the maximum of the parents' phases still
 *     holds. {@code null} uses {@code phases.new-commit}
 */
public record Landing(@Nullable String bookmark, @Nullable BookmarkExpectation expectation, boolean publish,
                      @Nullable Phase phase) {}
