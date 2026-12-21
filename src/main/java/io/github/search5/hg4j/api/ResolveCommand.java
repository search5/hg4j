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

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;

/**
 * Resolves a name typed by a user to a node. Obtained with {@code hg.resolve()}.
 *
 * <p>Resolution happens in the scope of the handle (whether secret changesets are included). Give exactly one input: a
 * {@link #setSelector selector}, user text with {@link #setName}, or {@link #setHexPrefixOnly} for resolution by hexadecimal
 * prefix only (for example commit links in text).
 *
 * @apiNote Order: {@code tip}, {@code null} and {@code .} come first, then an integer revision number (negative numbers count
 * from the end), a 40-digit node, a name (bookmark, then tag, then branch), and finally a hexadecimal prefix; a leading
 * {@code x} before a prefix is accepted as in Mercurial, and a name of the same text wins over the prefix.
 * @apiNote Differences from Mercurial: revset expressions are not accepted; the text is treated as a name instead.
 * {@code x~2}, {@code 0:3}, an empty string and forty {@code f} characters are looked up as names and give {@code UNKNOWN} if
 * not found, and a name that contains revset characters is still a name.
 * @apiNote Secret scope: with the default scope, a secret changeset is not counted at all in prefix and 40-digit node
 * resolution and gives {@code UNKNOWN}.
 * @apiNote Hidden scope: a hidden changeset is found by number, node or unique prefix only through a handle made by
 * {@code hg.includingSecretAndHidden()}; any other scope gives {@code HIDDEN}. A prefix always counts hidden changesets as
 * candidates, so a prefix shared by a hidden and a visible changeset is {@code AMBIGUOUS} in every scope. A negative number counts
 * back from the last revision of the repository whether or not that revision is visible, so with the hidden scope
 * {@code -1} can be a hidden changeset. The null node resolves in every scope.
 * @apiNote Errors: {@code HgLookupException(UNKNOWN | HIDDEN | AMBIGUOUS)}, {@code HgRepositoryException(CORRUPT | IO)}. There
 * is no {@code USAGE} error for rejected input. The result can be the null node (for {@code null}, {@code .} and {@code tip} of an
 * empty repository).
 */
public interface ResolveCommand extends HgCommand<NodeId> {

    /**
     * Sets the input as a selector (one of the three inputs).
     *
     * @param selector selector describing what to resolve
     * @return this command
     */
    ResolveCommand setSelector(RevisionSelector selector);

    /**
     * Sets the input as user text, resolved with the full rule order ({@code RevisionSelector.Any}).
     *
     * @param text text typed by the user
     * @return this command
     */
    ResolveCommand setName(String text);

    /**
     * Sets the input to be resolved by hexadecimal prefix only; names and numbers are not looked at
     * ({@code RevisionSelector.HexPrefix}).
     *
     * @param hex hexadecimal prefix
     * @return this command
     */
    ResolveCommand setHexPrefixOnly(String hex);

    /**
     * Resolves the input.
     *
     * @return the node, possibly the null node
     * @throws HgLookupException if nothing matches, the match is hidden or the prefix is ambiguous
     * @throws HgRepositoryException on corruption or I/O failure
     */
    @Override
    NodeId call() throws HgLookupException, HgRepositoryException;
}
