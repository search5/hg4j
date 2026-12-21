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

/**
 * What became of a changeset that other changesets replaced, classified like the reason text of a {@code HIDDEN} lookup error.
 *
 * @apiNote This is the fate after following the markers to the end (the final successors), not the nearest replacement that
 *     Mercurial's {@code {obsfate}} template shows. A changeset that was rewritten twice, the second one pruned, is
 *     {@link #PRUNED} here while {@code {obsfate}} says it was rewritten as the first.
 */
public enum SuccessorFate {
    /** No marker applies to the changeset, or the changeset is public (public changesets are never obsolete). */
    NONE,
    /** Nothing replaces it: pruned, or every chain ends in nothing. Also reported in the default scope when a marker that mentions a secret changeset is the changeset's own (see {@code Hg.successors()}). */
    PRUNED,
    /** Replaced by exactly one changeset. */
    REWRITTEN,
    /** Replaced by several changesets together. */
    SPLIT,
    /** Replaced differently by several markers, or too many final sets to list. */
    DIVERGED
}
