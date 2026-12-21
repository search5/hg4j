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
 * Shape of an input that says "which changeset". Resolution is done by a resolving command inside the
 * handle's {@link HgScope}; the value itself knows no scope.
 *
 * <p>Cases and how they resolve:
 * <ul>
 *   <li>{@link Any}: user-entered text, resolved in order: {@code tip}, {@code null}, {@code .}, revision
 *       number, 40-digit node, bookmark, tag, branch, hex prefix. The usual case for a revision string taken
 *       from a URL.</li>
 *   <li>{@link Rev}: revision number only, in standard decimal form; a negative number counts from the end.</li>
 *   <li>{@link Node}: one 40-digit node. The zero node is allowed.</li>
 *   <li>{@link HexPrefix}: hex prefix only; names and numbers are not consulted. Use it to turn commit ids
 *       in text into links.</li>
 *   <li>{@link Name}: bookmark, tag or branch name only. A secret bookmark of the same name hides later
 *       candidates.</li>
 *   <li>{@link Tip}, {@link NullRevision}, {@link WorkingParent}: the reserved words {@code tip},
 *       {@code null} and {@code .}. On a server repository {@code .} is normally the zero node; if it points
 *       to a secret changeset in the default scope, the result is {@code UNKNOWN}.</li>
 * </ul>
 *
 * @apiNote Immutable and thread safe.
 * @apiNote In the default scope, a number, node or name that points to a secret changeset counts as absent.
 *     The error is {@code UNKNOWN} or {@code HIDDEN} (for numbers); a hex specification is always
 *     {@code UNKNOWN}. The node, description and paths of a secret changeset never appear in the error.
 * @apiNote Not accepted: the empty string, revset expressions ({@code .^}, {@code 0:3}, {@code max(...)})
 *     and the 40-character {@code f} node (working directory). A name is only a name, so these fail with
 *     {@code HgRejectedException} of kind {@code USAGE} or with {@code UNKNOWN}. Ranges ({@code a:b}) are
 *     revsets and are not an input shape; "in B but not an ancestor of A" is an input of the history
 *     commands.
 * @apiNote Low-level resolution against the index only (without a scope) is not exposed.
 */
public sealed interface RevisionSelector
        permits RevisionSelector.Any, RevisionSelector.Rev, RevisionSelector.Node,
                RevisionSelector.HexPrefix, RevisionSelector.Name, RevisionSelector.Tip,
                RevisionSelector.NullRevision, RevisionSelector.WorkingParent {

    /**
     * User-entered text resolved by the full rule list.
     *
     * @param text the text
     */
    record Any(String text) implements RevisionSelector {}

    /**
     * Revision number.
     *
     * @param value the number; negative counts from the end
     */
    record Rev(long value) implements RevisionSelector {}

    /**
     * One full node.
     *
     * @param node the node
     */
    record Node(NodeId node) implements RevisionSelector {}

    /**
     * Hex prefix shorter than 40 digits. Case is ignored, and in the default scope secret changesets are not
     * counted when deciding whether the prefix is ambiguous.
     *
     * @param hex the hex digits
     */
    record HexPrefix(String hex) implements RevisionSelector {}

    /**
     * Bookmark, tag or branch name.
     *
     * @param name the name
     */
    record Name(String name) implements RevisionSelector {}

    /** {@code tip}: the last visible changeset; the zero node for an empty repository. */
    record Tip() implements RevisionSelector {}

    /** {@code null}: the zero node. */
    record NullRevision() implements RevisionSelector {}

    /** {@code .}: the working copy parent p1; normally the zero node in a server repository. */
    record WorkingParent() implements RevisionSelector {}
}
