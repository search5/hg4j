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

import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.GraftOutcome;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * Re-applies source changesets one by one on top of a destination, replacing rebase. Obtained with {@code hg.graft()}.
 *
 * <p>It creates the same nodes as {@code hg graft --to T} (an in-memory graft with no working copy). Source changesets stay
 * (Mercurial {@code rebase}'s source removal, obsolescence markers and interrupted state are not done), and each result becomes the
 * destination of the next source, so later decisions treat file revisions created earlier as history.
 *
 * <p>Inputs: required {@link #setDestination} and {@link #setSources} (kept in the given order; an empty list gives
 * {@code EMPTY}; a repeated node counts once, the first). Optional {@link #setBase} (explicit base, only for a single source,
 * otherwise {@code CONFIG}; equal to the source gives {@code ANCESTOR}, matching Mercurial's "merging with a working directory
 * ancestor has no effect"; skip checks are not done and a merge changeset is allowed), {@link #setSkipEmpty}, {@link #setUser},
 * {@link #setDate} (defaults are the source's user, date and message), {@link #setLogSourceNote}, {@link #addExtra}, plus the landing, dry-run, union
 * and label inputs of {@link MergingCommand}. The base is the source's first parent.
 *
 * @apiNote Skipping (without an explicit base): a source is skipped when it is a merge changeset ({@code MERGE}), an ancestor of
 * the destination ({@code ANCESTOR}) or one of its ancestors was already grafted onto the destination ({@code GRAFTED}). Only
 * ancestors of the requested destination are considered, not what this request already created. Skipped sources are listed in the
 * result's {@code skipped}. If all are skipped the outcome is {@code GraftOutcome.NoChange} (not a rejection; the repository is
 * unchanged). An empty result still creates an empty changeset by default (as {@code hg --to}); with {@code setSkipEmpty(true)} that
 * source creates no changeset and the next one continues on the same destination.
 * @apiNote All or nothing: if one source conflicts or fails with {@code LFS_MISSING} or {@code RESOURCE}, everything created before
 * is rolled back and later sources are not processed. A conflict is {@code GraftOutcome.Conflicted} (blocked source, all its
 * conflicting files, unprocessed sources). For {@code LFS_MISSING} and {@code RESOURCE}, the exception's {@code blockedSource()}
 * and {@code unprocessedSources()} give the blocked and unprocessed sources.
 * @apiNote New changesets take the destination's branch. Their extras are {@code source} (and {@code intermediate-source} when
 * the source was itself grafted), the entries given with {@link #addExtra} and nothing else: the source's own extras are not
 * copied. Copies and renames are re-recorded only when the source file exists at the destination. A dry run performs the real merges in
 * order and returns the same result type.
 * @apiNote Errors: those of {@link MergingCommand} plus {@code EMPTY} and {@code CONFIG} (explicit base with several sources).
 */
public interface GraftCommand extends MergingCommand<GraftCommand, GraftOutcome> {

    /**
     * Sets the destination (required).
     *
     * @param destination destination node
     * @return this command
     */
    GraftCommand setDestination(NodeId destination);

    /**
     * Sets the source changesets (required).
     *
     * @param sources source nodes in application order
     * @return this command
     */
    GraftCommand setSources(List<NodeId> sources);

    /**
     * Sets an explicit base.
     *
     * @param base base node; with more than one source the call fails with {@code CONFIG}
     * @return this command
     */
    GraftCommand setBase(NodeId base);

    /**
     * Skips sources whose result would be empty instead of creating an empty changeset (as a working-copy graft).
     *
     * @param skip {@code true} to skip; default {@code false}
     * @return this command
     */
    GraftCommand setSkipEmpty(boolean skip);

    /**
     * Sets the user of new changesets.
     *
     * @param user user; default the source's user
     * @return this command
     */
    GraftCommand setUser(HgUser user);

    /**
     * Sets the date of new changesets.
     *
     * @param date date; default the source's date
     * @return this command
     */
    GraftCommand setDate(OffsetDateTime date);

    /**
     * Appends a source note to the message.
     *
     * @param log {@code true} appends {@code \n(grafted from <40-character source>)}, even if one is already present; default {@code false}
     * @return this command
     */
    GraftCommand setLogSourceNote(boolean log);

    /**
     * Adds an extra entry to every changeset this request creates.
     *
     * @apiNote The rules are those of {@link ParentsMergeCommand#addExtra}: an empty key, the keys {@code branch} and
     * {@code close}, a key containing {@code :}, a NUL byte or a newline, a key that cannot be encoded as UTF-8 and a value
     * containing a NUL byte are rejected with {@code EXTRA}. In addition the keys {@code source} and
     * {@code intermediate-source}, which a graft writes itself, are rejected with {@code EXTRA}. Giving a key again replaces
     * its value (the last one wins, and only the final entries are validated); the value is copied. The check happens before
     * the repository is read or locked, so it wins over {@code EMPTY} and over a request whose sources are all skipped. A dry
     * run computes the nodes with the entries included. A {@code null} key or value throws {@link NullPointerException}.
     *
     * @param key extra key
     * @param value extra value
     * @return this command
     */
    GraftCommand addExtra(String key, byte[] value);

    @Override
    GraftOutcome call() throws HgRepositoryException, HgLookupException, HgRejectedException, HgLimitException,
            HgCancelledException;
}
