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
 * Phase of a changeset. Only these three values are accepted as input by the public API; Mercurial's
 * internal and archived phases are not exposed.
 *
 * <p>The order is {@code PUBLIC} &lt; {@code DRAFT} &lt; {@code SECRET} (increasing degree of hiding).
 * The value is used as the phase input for a commit being created.
 *
 * @apiNote A new commit's phase follows the rule that it is at least the maximum phase of its parents.
 *     This is independent of whether a read scope includes secret changesets.
 */
public enum Phase {
    /** Published; cannot be rolled back or modified. */
    PUBLIC,
    /** Not published but visible. The default for new commits (configuration {@code phases.new-commit}). */
    DRAFT,
    /** Not visible in the default read scope. */
    SECRET
}
