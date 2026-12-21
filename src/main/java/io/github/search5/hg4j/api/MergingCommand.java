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
import io.github.search5.hg4j.write.Landing;

/**
 * Common input and rules of the merge-family write commands (merge, squash, graft). The result type {@code R} is
 * {@code MergeOutcome} or {@code GraftOutcome}.
 *
 * <p>All input changesets are 40-digit nodes ({@code NodeId}); the application resolves names first with {@code resolve()}.
 * Cancellation and deadline ({@link CancellableCommand}; observed during line merging too) and request hooks
 * ({@link HookedCommand}) are supported. A Java hook registered at {@code PRE_COMMIT_CHANGESET} sees each new changeset.
 *
 * @apiNote Secret changesets: by default none is accepted as input (p1, p2, destination, source, explicit base, tree-merge
 * inputs). A secret node gives {@code HgLookupException(UNKNOWN or HIDDEN)}, the repository is unchanged, and the message does
 * not reveal the changeset's description, paths or user. To accept them, use a command made from the handle returned by
 * {@code hg.includingSecret()}; naming a node explicitly does not count. Even then, the phase of the result follows the
 * normal phase rules, so a secret changeset is not published by itself (the result phase is the requested phase, default draft, raised to the maximum of the parents' phases; observed in Mercurial 7.2: the merge has the higher phase of its two parents).
 * @apiNote Dry run ({@link #setDryRun}): the same {@code call()}, result type and exceptions are used, and the decision code is
 * the same; only {@code written} in the result differs (and {@code node} may be {@code null}, see {@code ParentsMergeCommand#setDate}). Nothing is written, and no lock or hook is taken. Rejections, bookmark
 * expectations and the secret scope behave as in a real run. {@code TOO_LARGE} for a file is decided from its size before its
 * content is read, so a dry run reports it cheaply. A call sees one consistent snapshot of the repository from its start; a change
 * between a dry run and the real run is caught by the expectations of the landing.
 * @apiNote Transaction: one transaction covers the resulting changesets, bookmark moves and phase publication; signatures are
 * excluded. Hook order: lock hooks ({@code prewlock}, {@code prelock}), {@code pretxnopen}, {@code pretxncommit} per changeset
 * (once for a squash), {@code pretxnclose}, close, {@code txnclose*}. Like Mercurial's in-memory merge, {@code precommit} and
 * {@code commit} hooks are not run. A conflict, {@code nochange} or an all-skipped graft runs no hooks.
 * @apiNote Content: files are merged as stored bytes; no content filters are applied, merge tool settings are not read, and no
 * external program is run.
 * @apiNote Errors (the repository is unchanged on all of them): {@code HgLookupException} ({@code UNKNOWN}, {@code HIDDEN},
 * {@code LFS_MISSING} with path and oid, {@code CENSORED} when {@code censor.policy} is the default {@code abort});
 * {@code HgRepositoryException} with {@code CONFIG} (an unreadable {@code .hglfs} shape, condition or syntax error, an ambiguous
 * {@code merge.preferancestor} entry when there are several lowest common ancestors, which rejects the whole merge as Mercurial
 * does, or an unknown {@code phases.new-commit} value; these come from repository configuration, unlike the user-input errors of
 * {@code HgRejectedException}), {@code LOCKED}, {@code ABANDONED}, {@code ROLLBACK_INCOMPLETE} and {@code IO};
 * {@code HgRejectedException} ({@code USER}, {@code MESSAGE}, {@code DATE}, {@code EXTRA}, {@code BRANCH}, {@code CONCURRENT},
 * {@code BOOKMARK}, {@code HOOK}, {@code PATH}, {@code SYMLINK} and command-specific kinds); {@code HgLimitException}
 * ({@code TOO_LARGE} when the largest of the three line-merge inputs exceeds {@code HgLimits.mergeFileMaxBytes} (default 128 MiB)
 * or the one with most lines exceeds {@code HgLimits.mergeFileMaxLines} (default 8 Mi lines), {@code RESOURCE} when concurrent
 * merges exhaust the heap even within the guaranteed size); {@code HgCancelledException}. An unexpected internal failure (a programming
 * error, not an {@code IOException}) leaves the repository unwritten and no lock or temporary file behind and is reported as the
 * unchecked {@code HgInternalException}, which is not a {@code HgException}; a real input/output error is
 * {@code HgRepositoryException(IO)}.
 *
 * @param <C> the concrete command type
 * @param <R> the result type of {@code call()}
 */
public interface MergingCommand<C extends MergingCommand<C, R>, R> extends HgCommand<R>, CancellableCommand<C>, HookedCommand<C> {

    /**
     * Sets the landing: bookmark move, expected target, publication and result phase.
     *
     * @apiNote The default is {@code null}: no bookmark is moved, nothing is published, and the phase is the maximum of
     * {@code phases.new-commit} and the parents' phases.
     *
     * @param landing landing options, or {@code null} for the defaults
     * @return this command
     */
    C setLanding(@Nullable Landing landing);

    /**
     * Selects a preview.
     *
     * @param dryRun {@code true} to write nothing and return the result a real run would give; default {@code false}
     * @return this command
     */
    C setDryRun(boolean dryRun);

    /**
     * Merges {@code .hgsigs} at the root like Mercurial's {@code [merge-patterns] .hgsigs = :union}.
     *
     * @apiNote When both sides changed the file, all chunks of this side are written followed by all chunks of the other side,
     * without conflict markers (a {@code \n} is inserted between chunks that lack a final newline). {@code binary},
     * {@code symlink} and {@code delete} conflicts remain conflicts. The repository's {@code [merge-patterns]} is not read.
     * Without this option, both sides appending gives a {@code content} conflict.
     *
     * @param union {@code true} to merge as a union; default {@code false}
     * @return this command
     */
    C setUnionHgsigs(boolean union);

    /**
     * Sets the labels of the conflict marker text.
     *
     * @apiNote The label follows {@code <<<<<<<} and its counterparts; marker form and settings such as
     * {@code ui.mergemarkers} are not read. A label that is given is used as it is; an empty one leaves the marker without a
     * trailing space and label. A label that is {@code null}, or every label when this method is not called, is the default of
     * the command, which is what Mercurial 7.2 writes for the corresponding command: {@code working copy} and {@code merge rev}
     * for merge, squash and tree merge (as {@code hg merge}), {@code local} and {@code graft} for graft (as
     * {@code hg graft}). Mercurial's {@code rebase} ({@code dest} and {@code source}) and {@code update -m} have no command
     * here. A label with an unpaired surrogate is rejected with {@code CONFIG}.
     *
     * @param ours label of this side (the receiving side: p1 or the destination)
     * @param theirs label of the other side
     * @return this command
     */
    C setMarkerLabels(@Nullable String ours, @Nullable String theirs);
}
