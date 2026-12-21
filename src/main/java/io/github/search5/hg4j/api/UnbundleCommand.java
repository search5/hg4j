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
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgFormatException;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.UnbundleResult;
import java.io.InputStream;
import java.nio.file.Path;

/**
 * Applies one bundle file in <b>one transaction</b>. Obtained with {@code hg.unbundle()}.
 *
 * <p>One request handles one file. The transaction is named {@code unbundle}; hooks run with {@code HG_SOURCE=unbundle} and
 * {@code HG_URL=bundle:<display name>}. Required input: {@code setSource} (a file or a stream; the caller closes a stream).
 * Optional: {@code setSourceName} (a display name for error messages, so file paths are not exposed; without it messages carry
 * only the kind of failure), {@code setNewAsSecret} and {@code setBookmark}. A stream is first received into a temporary file on
 * the repository's file system.
 *
 * @apiNote Atomicity: the change is committed only after the end marker has been received and checked. A truncated file cancels
 * the whole operation ({@code BAD_BUNDLE}), and so does a base or parent missing from the repository. A {@code HG20} bundle
 * without parts succeeds with no change (same in Mercurial 7.2).
 * @apiNote Stream bundles ({@code stream=v2}): the revlog files are laid down unchanged, and only into a repository without
 * changesets (otherwise {@code USAGE}). The {@code phaseroots} entry is laid down byte for byte, independent of the receiver's
 * publishing setting, and everything is public if it is absent. Entry names, requirements, counts and lengths are checked as for
 * a stream pull; the revision verification of a normal pull does not happen, so use this only for files from a trusted source.
 * {@code setNewAsSecret(true)} takes precedence over the file's {@code phaseroots} and makes everything secret. The changegroup,
 * incoming and phase hooks do not run.
 * @apiNote Phases: new changesets from a bundle without phase information (v1, v2) are draft (secret if a parent is secret),
 * regardless of the publishing setting. The {@code phase-heads} of v3 give phases only to <b>newly arriving</b> changesets. The
 * phase of a changeset that already exists is neither raised nor lowered; a repository's secret changesets cannot be released
 * by a file. This is stricter than Mercurial. With {@code setNewAsSecret(true)}, all new changesets are secret and never appear
 * as draft.
 * @apiNote Bookmarks: the {@code bookmarks} part of the file is only checked for form; no bookmark is created, moved or
 * deleted, and the number of ignored entries is reported in the result (differs from Mercurial). Needed bookmarks are placed
 * with {@link #setBookmark} <b>in the same transaction</b>, including names excluded from exchange, because local operations
 * have no name restrictions.
 * @apiNote LFS: objects do not arrive. The {@code lfs} and {@code largefiles} requirements are added, and the result lists the
 * objects that the received changesets refer to but that are missing from the repository (the call still succeeds). The
 * application copies them or fetches them with {@code FetchObjectsCommand}.
 * @apiNote Cancellation and timeout: observed while receiving and while applying (also inside the transaction), and not after
 * the change has been committed. The LFS check afterwards only tests presence in the repository and is not a download step, so
 * it does not observe cancellation; reporting {@code CANCELLED} after committing would wrongly say that the repository was not
 * changed.
 * @apiNote Other parts: with the evolution exchange off (the default), an obsolescence-marker part cancels everything if required, and is read and dropped if advisory; with it on ({@link #setEvolutionExchange}) the markers are applied after the format checks and the {@code HgLimits} limits, and counted in {@code UnbundleResult.obsMarkers()}. Mercurial 7.2 with default settings refuses a mandatory part as
 * well, with {@code creating obsolete markers is not enabled on this repo}. Text of an {@code output} part is passed line by line, prefixed with {@code remote: }, to
 * {@code remoteOutput} of the progress monitor.
 * @apiNote Trust: the remote is not trusted; received content is verified (see {@link #setVerifyReceived}), and memory and
 * temporary-file use are bounded by the exchange limits of {@code HgLimits}.
 * @apiNote Errors (the repository is unchanged): {@code HgFormatException} ({@code BAD_BUNDLE}, {@code PROTOCOL});
 * {@code HgRejectedException} ({@code HOOK}, {@code BOOKMARK}, {@code USAGE}, {@code UNSUPPORTED_OPTION}); {@code HgLookupException} ({@code UNKNOWN} for a
 * bookmark target); {@code HgRepositoryException} ({@code LOCKED}, {@code ABANDONED}, {@code ROLLBACK_INCOMPLETE}, {@code IO});
 * {@code HgLimitException} ({@code LIMIT_EXCEEDED}, for example the read-length limit of the bundle); {@code HgCancelledException}.
 */
public interface UnbundleCommand
        extends HgCommand<UnbundleResult>, CancellableCommand<UnbundleCommand>, HookedCommand<UnbundleCommand> {

    /**
     * Sets the bundle file. Exactly one of the two sources is required.
     *
     * @param file bundle file
     * @return this command
     */
    UnbundleCommand setSource(Path file);

    /**
     * Sets the bundle stream. Exactly one of the two sources is required.
     *
     * @param stream bundle content; the caller closes it
     * @return this command
     */
    UnbundleCommand setSource(InputStream stream);

    /**
     * Sets the display name used in error messages.
     *
     * @param displayName a name that is not a path
     * @return this command
     */
    UnbundleCommand setSourceName(String displayName);

    /**
     * Receives new changesets as secret from the start.
     *
     * @param secret {@code true} to make all new changesets secret; default {@code false}
     * @return this command
     */
    UnbundleCommand setNewAsSecret(boolean secret);

    /**
     * Overrides the repository's evolution exchange switch ({@code OpenOptions.evolutionExchange}) for this call.
     *
     * @param enabled {@code true} or {@code false} to force, {@code null} (default) to follow the repository handle
     * @return this command
     */
    UnbundleCommand setEvolutionExchange(@Nullable Boolean enabled);

    /**
     * Selects whether the content hash (node) of each received revision is recomputed and compared.
     *
     * @apiNote When {@code false}, only this recomputation is skipped; the checks of parents, link nodes, delta bases, format and
     * length limits, path rules, flags, manifest form and missing file revisions stay. Use it for <b>trusted sources</b> only
     * (your own server, a mirror in the same organization, a bundle you made). With it off, content that disagrees with its node
     * is stored as is and is reported later by {@code verify}, as with Mercurial's pull and unbundle. Recomputation takes about
     * half of the time when receiving large files. Receiving a push has no such setting and always verifies.
     *
     * @param verify {@code true} (default) to verify
     * @return this command
     */
    UnbundleCommand setVerifyReceived(boolean verify);

    /**
     * Places a bookmark in the same transaction.
     *
     * @param name bookmark name; checked like {@code hg bookmark} does
     * @param target target changeset; it must exist in this repository, including one that just arrived
     * @param force move the bookmark even if the target is not a descendant of its old target, like {@code bookmark -f}
     * @return this command
     */
    UnbundleCommand setBookmark(String name, NodeId target, boolean force);

    /**
     * Applies the bundle.
     *
     * @return the new nodes, the number of ignored bookmark entries, LFS objects that are missing and the bookmark moves
     * @throws HgRepositoryException on lock failure, an abandoned transaction or I/O failure
     * @throws HgLookupException if a bookmark target is unknown
     * @throws HgRejectedException if the input or a hook is rejected
     * @throws HgLimitException if an exchange limit is exceeded
     * @throws HgFormatException if the bundle is malformed
     * @throws HgCancelledException on cancellation or timeout
     */
    @Override
    UnbundleResult call() throws HgRepositoryException, HgLookupException, HgRejectedException, HgLimitException,
            HgFormatException, HgCancelledException;
}
