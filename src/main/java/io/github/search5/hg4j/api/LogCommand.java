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

import io.github.search5.hg4j.RepoPath;
import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.Changeset;

/**
 * Returns the ancestors of one changeset (itself included) lazily, in descending revision number order. Obtained with
 * {@code hg.log()}. Equivalent to Mercurial's {@code reverse(::R)}.
 *
 * <p>Inputs: the start changeset (required; callers resolve it with {@link ResolveCommand}), {@link #setPath} (changesets that
 * changed file {@code p} or anything under folder {@code p/}), {@link #setFollow} (history across recorded copies and renames; for a
 * folder, each file under it in the start changeset), skip and a maximum count. Example: {@code hg.log().setStart(node).setMaxCount(10).call()}.
 *
 * @apiNote Efficiency: without a path condition changeset bodies are not read and only numbers are determined, so the first ten
 * entries do not require parsing the whole history, and {@code skip} passes entries without parsing bodies.
 * @apiNote Errors: an unknown or out-of-range start gives {@code HgLookupException(UNKNOWN | HIDDEN)};
 * {@code HgRepositoryException(CORRUPT | IO)}. A failure of the library's own kinds (for example {@code CORRUPT}, {@code TIMEOUT}) is reported as {@code HgCursorException}; an unexpected programming error ({@code RuntimeException}) is not wrapped and leaves as {@code HgInternalException}.
 * @apiNote Path input: {@code .} components and repeated or trailing {@code /} are removed first (as Mercurial's command line does); a path
 * with a {@code ..} component, an absolute path or a path with NUL is rejected with
 * {@code HgLookupException(UNKNOWN)} and a message that does not reveal path structure. A well-formed path that matches nothing is
 * not an error; the cursor is empty.
 */
public interface LogCommand extends HgCommand<HgCursor<Changeset>> {

    /**
     * Sets the start changeset (required).
     *
     * @param start start node; it is part of the result
     * @return this command
     */
    LogCommand setStart(NodeId start);

    /**
     * Restricts the log to a path.
     *
     * @param path repository path with {@code /} separators, not a pattern; a folder includes everything below it; when unset, all changesets
     * @return this command
     */
    LogCommand setPath(String path);

    /**
     * Restricts the log to a path given as raw bytes.
     *
     * @param path repository path
     * @return this command
     */
    LogCommand setPath(RepoPath path);

    /**
     * Chooses whether {@code Changeset.raw()} is filled.
     *
     * @param includeRaw {@code true} to fill it; default {@code false}
     * @return this command
     */
    LogCommand setIncludeRaw(boolean includeRaw);

    /**
     * Follows copies and renames of the file (or of each file under a folder).
     *
     * @param follow {@code true} to follow; default {@code false}
     * @return this command
     */
    LogCommand setFollow(boolean follow);

    /**
     * Sets the number of leading entries to skip (paging).
     *
     * @param skip 0 or more; default 0
     * @return this command
     */
    LogCommand setSkip(long skip);

    /**
     * Sets the maximum number of entries.
     *
     * @param maxCount 1 or more; 0 or a negative value throws {@code IllegalArgumentException} (Mercurial's {@code --limit} aborts too); when unset, all entries
     * @return this command
     */
    LogCommand setMaxCount(int maxCount);

    @Override
    HgCursor<Changeset> call() throws HgLookupException, HgRepositoryException;

    /**
     * Sets a deadline for the call.
     *
     * @param timeout positive duration
     * @return this command
     * @apiNote Counted from {@code call()}. The cursor is lazy, so the deadline is re-checked on every {@code hasNext} and
     * {@code next}; once it has passed, that call throws {@code HgCursorException} (entries already delivered stay valid). Without a
     * deadline only interrupts are observed ({@code CANCELLED}). Checked roughly every 1024 steps, as in
     * {@link StatusCommand#setTimeout}.
     */
    LogCommand setTimeout(java.time.Duration timeout);
}
