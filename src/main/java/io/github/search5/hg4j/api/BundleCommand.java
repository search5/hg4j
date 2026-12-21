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
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.errors.HgTransportException;
import io.github.search5.hg4j.model.BundleResult;
import io.github.search5.hg4j.transport.BundleSpec;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.List;

/**
 * Creates a bundle file or stream. Obtained with {@code hg.bundle()}. The repository is not written.
 *
 * <p>A typical pull-request reference is: up to the fork's head, minus what the receiving repository has, {@code none-v3}, one
 * revision. Example: {@code hg.bundle().setOutput(Path.of("a.hg")).setRevisions(sel).setDestination(other).call()}.
 *
 * <p>Inputs: exactly one output ({@link #setOutput} or {@link #setSink}); {@link #setSpec} (default {@code bzip2-v2});
 * selection ({@link #setRevisions}, {@link #setBranches}, {@link #setAll}; none means everything); a base ({@link #setBase}, or a
 * destination via {@link #setDestination} or {@link #setDestinationPath}; only one destination is accepted); {@link #setExact};
 * {@link #setForce}.
 * <ul>
 *   <li>The bundle holds ancestors (inclusive) of the selection minus ancestors (inclusive) of the base. With a destination, the
 *       base is the common heads and only the destination's visible range is considered (its secret changesets count as absent
 *       and are bundled again). The library never reads paths from configuration.</li>
 *   <li>Selecting by branch means the ancestors of that branch's heads (secret excluded), united with explicit revisions;
 *       this differs from Mercurial.</li>
 *   <li>Secret: on a handle whose hidden axis is off ({@code HgScope.VISIBLE}, {@code HgScope.INCLUDING_SECRET}) an unselected bundle (all, or
 *       destination-only) contains neither secret nor hidden changesets; a handle made by {@code hg.includingSecretAndHidden()}
 *       accepts hidden revisions in the selection, and an unselected bundle then holds every changeset, hidden and secret ones
 *       included. A selection whose ancestor the scope does not show is refused with {@code HgRejectedException(USAGE)}.
 *       Warning: a bundle of hidden changesets that carries no markers (see {@link #setObsolescence}) makes every one of them
 *       visible in the repository that applies it. Naming a revision
 *       directly is not "including secret": a secret revision on a default handle gives {@code UNKNOWN}. To include it, use a
 *       {@code hg.includingSecret()} handle (with {@code none-v3} so phases can be carried).</li>
 *   <li>An LFS repository bundles pointers only, no objects, and works without {@code lfs.url}. Marker parts are bundled only on request, see {@link #setObsolescence}.
 *       {@link #setExact} computes the base from the selection instead of using a counterpart (an explicit base is ignored).</li>
 * </ul>
 *
 * @apiNote Stream bundles ({@code streamv2} and similar, {@link BundleSpec#isStream()}) carry the whole repository file set, so
 * changeset-selecting inputs ({@code setRevisions}, {@code setBranches}, {@code setBase}, {@code setDestination},
 * {@code setDestinationPath}, {@code setExact}) give {@code HgRejectedException(USAGE)}; only {@code setAll} is allowed. A
 * repository with secret or hidden changesets or obsolescence markers cannot produce a stream bundle
 * ({@code HgRejectedException(SECRET)}), unless {@code server.uncompressedallowsecret} allows secret changesets.
 * @apiNote A stream bundle holds each store file by a hard link made under the repository lock, so the store must be on a
 * file system that supports hard links; otherwise the call fails and there is no fallback that copies the files (Mercurial 7.2
 * does not link, so it has no such requirement).
 * @apiNote Output handling: with nothing to bundle no file is created and {@code BundleResult.written} is {@code false}. The file
 * is streamed into a temporary file in the same directory and then renamed. On failure the partial file is removed (a file that
 * already existed at the destination stays untouched) and the repository is unchanged. Memory use is kept low within a 2 GB cap.
 * The {@code preoutgoing} hook of this repository runs before the bundle is written (not for
 * stream bundles) and {@code outgoing} after it; hooks of the destination are not run.
 * @apiNote Errors: {@code HgLookupException(UNKNOWN)}; {@code HgTransportException(UNRELATED)} for an unrelated destination
 * (with {@link #setForce} everything is bundled); {@code HgRejectedException} with {@code USAGE} (unknown compression, or a stream bundle combined with a selection or destination;
 * a missing output throws {@code IllegalArgumentException} instead)
 * or {@code HOOK} ({@code preoutgoing}); {@code HgRepositoryException(IO)}; {@code HgLimitException(LIMIT_EXCEEDED)} when one
 * revision is 2 GiB or larger (partial output is removed); {@code HgCancelledException}.
 */
public interface BundleCommand extends HgCommand<BundleResult>, CancellableCommand<BundleCommand>, HookedCommand<BundleCommand> {

    /**
     * Sets the output file (this or {@link #setSink} is required).
     *
     * @param file output path; on failure its previous state remains
     * @return this command
     */
    BundleCommand setOutput(Path file);

    /**
     * Sets the output stream (this or {@link #setOutput} is required).
     *
     * @param sink target stream; closed by the caller; an exception thrown by it becomes the cause of an {@code IO} error
     * @return this command
     */
    BundleCommand setSink(OutputStream sink);

    /**
     * Sets the bundle specification.
     *
     * @param spec bundle spec; default {@code bzip2-v2} ({@code bzip2-v1} for repositories without generaldelta)
     * @return this command
     */
    BundleCommand setSpec(BundleSpec spec);

    /**
     * Selects revisions to bundle.
     *
     * @param revisions node, number or name selectors; default none (everything); secret handling is described on the type
     * @return this command
     */
    BundleCommand setRevisions(List<RevisionSelector> revisions);

    /**
     * Selects branches to bundle.
     *
     * @param branches branches whose heads and ancestors are bundled; secret heads are skipped
     * @return this command
     */
    BundleCommand setBranches(List<BranchName> branches);

    /**
     * Bundles everything (Mercurial {@code -a}).
     *
     * @param all {@code true} to bundle all changesets the handle's scope shows (secret and hidden ones are left out unless the
     *     scope includes them)
     * @return this command
     * @apiNote {@link #setBase} is ignored; combined with a destination it throws {@code HgRejectedException(USAGE)}.
     */
    BundleCommand setAll(boolean all);

    /**
     * Sets the base revisions whose ancestors are left out.
     *
     * @param base base nodes; a single null node or an empty list means no counterpart
     * @return this command
     */
    BundleCommand setBase(List<NodeId> base);

    /**
     * Sets the counterpart repository as an open handle; what its visible range has is left out.
     *
     * @param destination open handle; closed by the caller
     * @return this command
     */
    BundleCommand setDestination(Hg destination);

    /**
     * Sets the counterpart repository by path.
     *
     * @param destination repository path; opened read-only by the library (the original files stay byte-identical)
     * @return this command
     */
    BundleCommand setDestinationPath(Path destination);

    /**
     * Computes the base from the selected revisions (Mercurial {@code --exact}).
     *
     * @param exact {@code true} to compute; default {@code false}
     * @return this command
     */
    BundleCommand setExact(boolean exact);

    /**
     * Bundles everything even for an unrelated destination.
     *
     * @param force {@code true} to force; default {@code false}
     * @return this command
     */
    BundleCommand setForce(boolean force);

    /**
     * Overrides the repository's evolution exchange switch ({@code OpenOptions.evolutionExchange}) for this call.
     *
     * @param enabled {@code true} or {@code false} to force, {@code null} (default) to follow the repository handle
     * @return this command
     */
    BundleCommand setEvolutionExchange(@Nullable Boolean enabled);

    /**
     * Puts the obsolescence markers relevant to the bundled changesets into the file as a mandatory {@code OBSMARKERS} part (format
     * version 1; markers that involve a secret, archived or internal changeset are left out) and adds {@code ;obsolescence=yes} to
     * the bundle specification. The same happens when the specification given to {@link #setSpec} has {@code obsolescence=yes};
     * either one is enough. Without it a bundle never carries markers. When the evolution exchange is off, an
     * {@code obsolescence=} attribute in the given specification is accepted and the file is made without markers, but this setter is
     * refused.
     *
     * <p>{@link #call} throws {@link io.github.search5.hg4j.errors.HgRejectedException} ({@code USAGE}) if the evolution exchange
     * is off for this call, or if the specification is bundle1 (markers need bundle2). A stream bundle carries no markers.
     *
     * @param obsolescence {@code true} to carry markers; default {@code false}
     * @return this command
     */
    BundleCommand setObsolescence(boolean obsolescence);

    @Override
    BundleResult call() throws HgRepositoryException, HgLookupException, HgRejectedException, HgTransportException,
            HgLimitException, HgCancelledException;
}
