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
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.DiffStream;
import io.github.search5.hg4j.model.DiffSummary;
import io.github.search5.hg4j.query.DiffFormat;
import io.github.search5.hg4j.query.DiffLimits;
import io.github.search5.hg4j.query.DiffOptions;
import java.io.OutputStream;
import java.util.Collection;

/**
 * Streams a line-based unified diff that matches {@code hg diff} line for line. Obtained with {@code hg.diff()}.
 *
 * <p>The result is a stream of file entries; each carries structure (hunks, line numbers, statistics, binary, "too large",
 * "object missing") and text. Example: {@code hg.diff().setChangeset(node).call()}.
 *
 * <p>Input, one of two forms: (a) {@link #setFrom} and {@link #setTo}, "what changed from A to B" (order matters; no ancestry
 * needed; equal revisions give an empty result); (b) {@link #setChangeset}, a changeset against its parent (the first by
 * default; for a merge use {@link #setParentIndex}{@code (2)} for the second parent; a non-merge gives {@code NOMERGE}; a root
 * changeset is compared with the empty tree). A revision is a {@code RevisionSelector} (user text as {@code Any}, the empty tree as
 * {@code NullRevision}) or a resolved node. Comparing with a working copy (one revision only) does not exist.
 *
 * <p>Other inputs: {@link #setOtherRepository} (B comes from another repository, for fork comparison; each side uses its own
 * handle's range, so the original uses the default range and a fork's secret side needs {@code includingSecret()}; copy tracking
 * runs over the combined histories); {@link #setPaths} (path filter, not patterns, union; no matching file gives an empty result,
 * not an error); {@link #setOptions}; {@link #setLimits}; {@link #setFormat} ({@code EXPORT} only with {@code setChangeset}).
 *
 * <p>Consume the result one way only: {@link #call()} returns a {@link DiffStream} (a file is read when its entry is requested;
 * {@code summary()} after reading to the end), or {@link #copyTo} writes the text Mercurial would print and returns the final
 * summary. A candidate list without reading content is {@link StatusCommand}.
 *
 * @apiNote Resource use: only one file is held in heap at a time; no temporary file, working copy or combined repository is made.
 * @apiNote Statistics are in the entries and in {@code DiffSummary}; Mercurial's {@code --stat} text is written by {@code copyTo} with
 * {@code DiffFormat.STAT} (the entry stream behaves like {@code UNIFIED}).
 * @apiNote Errors before the first entry: {@code HgLookupException(UNKNOWN | HIDDEN | AMBIGUOUS)};
 * {@code HgRejectedException(NOMERGE | USAGE)} (negative context line count); {@code HgRepositoryException(CORRUPT | IO)};
 * a wrong input combination throws {@code IllegalArgumentException}. A per-file condition (limit exceeded, missing object, heap
 * shortage) is not an error but a {@code DiffBody}. Corruption during the stream and censored revisions
 * ({@code censor.policy=abort}) raise {@code HgCursorException} when that entry is requested.
 */
public interface DiffCommand extends HgCommand<DiffStream> {

    /**
     * Sets side A of form (a).
     *
     * @param from revision selector
     * @return this command
     */
    DiffCommand setFrom(RevisionSelector from);

    /**
     * Sets side A of form (a).
     *
     * @param from resolved node
     * @return this command
     */
    DiffCommand setFrom(NodeId from);

    /**
     * Sets side B of form (a).
     *
     * @param to revision selector
     * @return this command
     */
    DiffCommand setTo(RevisionSelector to);

    /**
     * Sets side B of form (a).
     *
     * @param to resolved node
     * @return this command
     */
    DiffCommand setTo(NodeId to);

    /**
     * Sets the changeset of form (b), compared with its parent.
     *
     * @param changeset revision selector
     * @return this command
     */
    DiffCommand setChangeset(RevisionSelector changeset);

    /**
     * Sets the changeset of form (b), compared with its parent.
     *
     * @param changeset resolved node
     * @return this command
     */
    DiffCommand setChangeset(NodeId changeset);

    /**
     * Chooses the base parent for form (b).
     *
     * @param parent 1 (default) for the first parent, 2 for the second; any other value throws {@code IllegalArgumentException}
     * @return this command
     */
    DiffCommand setParentIndex(int parent);

    /**
     * Resolves side B in another repository (fork comparison).
     *
     * @param other handle of the other repository
     * @return this command
     */
    DiffCommand setOtherRepository(Hg other);

    /**
     * Sets the path filter.
     *
     * @param paths repository paths
     * @return this command
     */
    DiffCommand setPaths(Collection<String> paths);

    /**
     * Sets the path filter as raw-byte paths. Use either this or {@link #setPaths}.
     *
     * @param paths repository paths
     * @return this command
     */
    DiffCommand setRepoPaths(Collection<RepoPath> paths);

    /**
     * Sets diff options.
     *
     * @param options options; default {@code DiffOptions.defaults()}
     * @return this command
     */
    DiffCommand setOptions(DiffOptions options);

    /**
     * Sets size limits.
     *
     * @param limits limits; default {@code DiffLimits.defaults()}
     * @return this command
     */
    DiffCommand setLimits(DiffLimits limits);

    /**
     * Sets the text format.
     *
     * @param format format; default {@code UNIFIED}; the structured stream is unaffected
     * @return this command
     */
    DiffCommand setFormat(DiffFormat format);

    @Override
    DiffStream call() throws HgLookupException, HgRejectedException, HgRepositoryException;

    /**
     * Writes the Mercurial-style text to a stream.
     *
     * @param out target stream; not closed; for {@code EXPORT} the output is header, description, blank line and body
     * @return final summary (totals, truncation, list of missing objects)
     * @throws HgLookupException see the type description
     * @throws HgRejectedException see the type description
     * @throws HgRepositoryException on corruption, I/O failure or a failing {@code out} ({@code IO})
     * @apiNote Files that are "object missing", "too large" or skipped have no text and are reported in the summary.
     */
    DiffSummary copyTo(OutputStream out) throws HgLookupException, HgRejectedException, HgRepositoryException;

    /**
     * Sets a deadline for the call.
     *
     * @param timeout positive duration
     * @return this command
     * @apiNote Counted from {@code call()}; the stream returned by {@code call()} is lazy, so the deadline is re-checked every time an
     * entry is requested (the request then throws {@code HgCursorException}). {@code copyTo} checks everything inside the call. Copy
     * tracking (rename detection for the {@code git} format) also honors it. Without a deadline only interrupts are observed
     * ({@code CANCELLED}); expiry gives {@code HgLookupException(TIMEOUT)} with no partial result. Checked roughly every 1024 steps,
     * as in {@link StatusCommand#setTimeout}.
     */
    DiffCommand setTimeout(java.time.Duration timeout);
}
