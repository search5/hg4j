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

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.write.BookmarkExpectation;
import io.github.search5.hg4j.write.ParentSpec;
import java.time.OffsetDateTime;

/**
 * Common input of write commands that add <b>one changeset on top of one parent</b> without a working copy (commit, tag and
 * signing commit). {@code CommitCommand}, {@code TagCommand} and {@code SignCommand} extend this interface. Cancellation and
 * deadline ({@link CancellableCommand}) and request hooks ({@link HookedCommand}) are supported.
 *
 * @apiNote Transaction: every write is one transaction; on failure nothing remains, and an undo record is kept. With the same
 * input (parent, file changes, user, time, message, branch) the node equals what {@code hg commit} or {@code hg tag} produces in a
 * working copy that has that parent checked out.
 * @apiNote Hooks: {@code prewlock} and {@code prelock} run first and {@code precommit} after them. These commands do not run
 * {@code prepushkey} or {@code prechangegroup}. A Java hook registered at {@code PRE_COMMIT_CHANGESET} can read the new
 * changeset.
 * @apiNote Secret scope: it is decided by the handle ({@code hg.includingSecret()}), not by the command. With the default
 * handle, a secret parent, a secret head and a name that resolves to nothing visible are {@code UNKNOWN}. The phase of the new
 * commit ({@link #setPhase}) is a separate input.
 *
 * @param <C> the concrete command type
 */
public interface ParentedWriteCommand<C extends ParentedWriteCommand<C>>
        extends CancellableCommand<C>, HookedCommand<C> {

    /**
     * Sets the parent.
     *
     * @apiNote The first commit of an empty repository needs {@code ParentSpec.Root} or {@code Branch(default)}. If this is not
     * set, the target of the bookmark given to {@link #setBookmark} is the parent; if neither is set, the call fails with
     * {@code HgLookupException(UNKNOWN)} and the repository is unchanged. A local signature does not use the parent.
     *
     * @param parent parent specification
     * @return this command
     */
    C setParent(ParentSpec parent);

    /**
     * Sets the expected parent.
     *
     * @apiNote If the resolved parent differs, the call fails with {@code HgRejectedException(CONCURRENT)}. The null node
     * ({@code NodeId.zero()}) expects "no parent". A secret node is accepted here because it is only compared. Parent resolution
     * ({@code UNKNOWN}, {@code HIDDEN}) is checked first, then this expectation.
     *
     * @param expected expected parent, or {@code null} for no check (default)
     * @return this command
     */
    C setExpectedParent(@Nullable NodeId expected);

    /**
     * Sets the bookmark to move or create for the new commit, and its expected target.
     *
     * @apiNote If {@code name} is {@code null}, no bookmark is touched; the server never reads or writes
     * {@code .hg/bookmarks.current}. Outcomes: the name exists and points to the parent, it moves; exists and points elsewhere,
     * {@code CONCURRENT}; does not exist and the expectation is {@code Absent}, it is created; does not exist and the expectation
     * is {@code At}, {@code CONCURRENT}; does not exist and no expectation is given, {@code BOOKMARK}. When moving, a divergent
     * bookmark with the same base name that points to an ancestor of the new commit is deleted.
     *
     * @param name bookmark name; a new name is checked like {@code hg bookmark} does, including a clash with a named branch
     * @param expectation expected target, or {@code null} for no expectation
     * @return this command
     */
    C setBookmark(@Nullable String name, @Nullable BookmarkExpectation expectation);

    /**
     * Sets the author.
     *
     * @apiNote Required for commit and tag. After trimming, an empty value or one with a line break is rejected with
     * {@code HgRejectedException(USER)}.
     *
     * @param user author
     * @return this command
     */
    C setUser(HgUser user);

    /**
     * Sets the commit message.
     *
     * @apiNote The message is trimmed; {@code HG:} lines are not removed. An empty result is rejected with {@code MESSAGE}. For a
     * tag or signing commit, {@code null} selects the default message.
     *
     * @param message message, or {@code null} for the default (tag and signing commit only)
     * @return this command
     */
    C setMessage(@Nullable String message);

    /**
     * Sets the commit time and time zone.
     *
     * @apiNote The default is the environment clock. A value out of range is rejected with {@code HgRejectedException(DATE)}.
     *
     * @param date commit time with offset
     * @return this command
     */
    C setDate(OffsetDateTime date);

    /**
     * Sets the phase of the new commit.
     *
     * @apiNote This replaces {@code phases.new-commit}, but the rule that the phase is at least the maximum of the parents'
     * phases still holds: asking for public on top of a draft parent gives draft. If {@code null} (default), the setting is
     * followed, and an unknown value is rejected with {@code CONFIG}.
     *
     * @param phase requested phase, or {@code null} to follow the configuration
     * @return this command
     */
    C setPhase(@Nullable Phase phase);
}
