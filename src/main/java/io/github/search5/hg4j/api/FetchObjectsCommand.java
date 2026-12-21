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
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.errors.HgTransportException;
import io.github.search5.hg4j.model.FetchObjectsResult;
import io.github.search5.hg4j.model.ObjectRef;
import io.github.search5.hg4j.spi.CredentialsProvider;
import io.github.search5.hg4j.transport.Credentials;
import java.util.List;

/**
 * Fetches only the LFS and largefile objects that are missing locally. Obtained with {@code hg.fetchObjects()}.
 *
 * <p>Source (one required, unless {@link #setListOnly}): a remote address {@link #setSource} (HTTP(S) LFS batch API and the
 * largefile wire commands, over HTTP(S) and SSH; an SSH source has no default LFS URL, so for its LFS objects the application
 * must give {@link #setLfsUrl} or the repository must set {@code lfs.url}, otherwise they are reported as not fetched), or an open local repository {@link #setSourceRepository} (objects are
 * hard-linked, copied when linking fails; only that repository's objects are used, never a user cache). The local form is how a pull-request reference
 * moves a fork's objects into the receiving repository.
 *
 * <p>Scope: by default every object the repository refers to but lacks. {@link #setChangesets} restricts it to what those
 * changesets refer to; {@link #setObjects} names objects directly.
 *
 * @apiNote Side effects: only object files are added; changesets, phases, bookmarks, transactions and undo are untouched. The
 * call is idempotent and concurrent calls do not corrupt each other: every object is written to its own uniquely named temporary
 * file, verified against its name, and then placed under its final name by a hard link or an atomic rename; an object that is
 * already present and valid is left as it is. Address checks and authentication are the same as for pull.
 * @apiNote Integrity: a received object is stored only after its SHA-256 (LFS) or SHA-1 (largefile) and size are verified;
 * unverified objects are not left in the repository. Reading stops as soon as the body exceeds the pointer's size and the object
 * counts as not fetched.
 * @apiNote Failures: a failure of one object does not cancel the job; it is listed in the result's unfetched list with a reason
 * (batch failure, authentication, per-object error, disconnect, length or hash mismatch, address policy rejection, no address,
 * absent at the source), and the rest continue. Cancellation and deadlines of the application cancel everything.
 * @apiNote Errors: {@code HgTransportException} family for whole-job failures such as being unable to connect (authentication
 * failure is {@code HgAuthException}, an address policy rejection is {@code HgAddressRejectedException});
 * {@code HgLookupException(UNKNOWN)} for a named changeset; {@code HgRejectedException(USAGE)} for a malformed object name or a
 * source handle that includes secret changesets (no source at all throws {@code IllegalArgumentException}); {@code HgRepositoryException(IO)}; {@code HgLimitException(LIMIT_EXCEEDED)}; {@code HgCancelledException}.
 */
public interface FetchObjectsCommand extends HgCommand<FetchObjectsResult>, CancellableCommand<FetchObjectsCommand> {

    /**
     * Sets the remote source address (this or {@link #setSourceRepository} is required).
     *
     * @param source address
     * @return this command
     */
    FetchObjectsCommand setSource(String source);

    /**
     * Sets a local source repository (this or {@link #setSource} is required).
     *
     * @param source handle in the default scope (only objects of visible changesets are used; a handle whose scope includes secret
     *     or hidden changesets is refused with {@code HgRejectedException(USAGE)}); closed by the caller
     * @return this command
     */
    FetchObjectsCommand setSourceRepository(Hg source);

    /**
     * Sets credentials for a remote source.
     *
     * @param credentials credentials
     * @return this command
     */
    FetchObjectsCommand setCredentials(Credentials credentials);

    /**
     * Sets a credentials provider for a remote source.
     *
     * @param provider provider; called only when authentication is needed
     * @return this command
     */
    FetchObjectsCommand setCredentialsProvider(CredentialsProvider provider);

    /**
     * Sets an application-supplied LFS URL.
     *
     * @param url LFS URL; by default it is derived from the settings and the source
     * @return this command
     */
    FetchObjectsCommand setLfsUrl(String url);

    /**
     * Restricts the fetch to objects referenced by these changesets.
     *
     * @param changesets changeset nodes; default the whole repository
     * @return this command
     */
    FetchObjectsCommand setChangesets(List<NodeId> changesets);

    /**
     * Restricts the fetch to these objects.
     *
     * @param objects objects; default every referenced but missing object
     * @return this command
     */
    FetchObjectsCommand setObjects(List<ObjectRef> objects);

    /**
     * Only reports what is missing, like a dry run.
     *
     * @param listOnly {@code true} to list only; default {@code false}
     * @return this command
     * @apiNote No source is required and no connection is made. Objects absent from the repository (within {@code setChangesets} or
     * {@code setObjects}, otherwise the whole repository) are listed in {@code FetchObjectsResult.unfetchedObjects} with
     * {@code Reason.NO_SOURCE}; {@code fetchedCount} is 0.
     */
    FetchObjectsCommand setListOnly(boolean listOnly);

    /**
     * Sets the total number of bytes accepted from a remote.
     *
     * @param maxBytes byte limit; default is the environment limit
     * @return this command
     */
    FetchObjectsCommand setMaxReceiveBytes(Long maxBytes);

    @Override
    FetchObjectsResult call() throws HgRepositoryException, HgLookupException, HgRejectedException, HgLimitException,
            HgTransportException, HgCancelledException;
}
