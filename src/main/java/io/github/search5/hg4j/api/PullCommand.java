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
import io.github.search5.hg4j.errors.HgTransportException;
import io.github.search5.hg4j.model.PullResult;
import io.github.search5.hg4j.spi.CredentialsProvider;
import io.github.search5.hg4j.transport.Credentials;
import java.util.List;

/**
 * Fetches changesets from a remote (http, https, ssh, or a local source the application allowed) and applies them to the
 * repository. Obtained with {@code hg.pull()}. A {@code hg push} client is not part of this library.
 *
 * <p>Required input: {@code setSource}, the source address text: {@code http(s)://}, {@code ssh://[user@]host[:port]/path}, or a
 * local path or {@code file:} allowed by the configuration. A {@code #fragment} selects a branch, tag, changeset or bookmark
 * name like {@code setRevisions}. A {@code path://} alias is not resolved and is rejected; an http address with a query and any
 * control character are rejected before connecting. Other inputs are optional (see the setters). The address namespace (address
 * policy, whether local sources are allowed) is decided by the environment's {@code AddressPolicy}. No external program is run:
 * {@code ui.ssh} is not read and only the built-in SSH client is used.
 *
 * @apiNote Flow: the data is first received completely into a temporary file, then the repository lock is taken and the data is
 * applied. While receiving (a slow remote, LFS objects included), pushes and reads of the same repository do not wait. Inside the
 * lock the repository state is read again, so changes made by other writers while receiving are taken into account (this differs
 * from Mercurial, as designed).
 * @apiNote Transaction: one transaction. After a failure, rejection, disconnect or cancellation the repository equals its state
 * before the call. A successful pull leaves an undo record, and one {@code rollback} undoes all of it (bookmarks included). A
 * pull that changed nothing leaves an earlier undo record alone. Nothing is written to the remote, and no working copy, dirstate
 * or working file is created.
 * @apiNote Trust and resources: the remote is not trusted. Received data is checked (content matches its name, nothing missing,
 * format and paths are safe); a mismatch cancels everything with {@code HgFormatException} and leaves the repository unchanged.
 * Whole responses, bundles, parts and LFS objects are not collected on the heap; places that collect and parse a response are
 * bounded by {@code HgLimits.remoteResponseBufferMaxBytes}.
 * @apiNote Secret and hidden: secret and hidden changesets of the remote do not arrive. Obsolescence markers are exchanged only when the
 * evolution exchange is on ({@code OpenOptions.evolutionExchange} or {@link #setEvolutionExchange}); then the pull asks for them, applies them
 * with the format checks and the {@code HgLimits} limits of the server and reports the counts in {@code PullResult.obsMarkers()}. When it is off, an existing {@code obsstore}
 * of the receiving repository is left as is: a mandatory marker part in a received bundle is refused and an advisory one is dropped.
 * @apiNote Clone bundles: pulling into an empty repository without a revision selection looks for a clone bundle
 * ({@link #setUseCloneBundles}); the clone bundle and the following pull are staged in one file and applied in one transaction, so a single {@code txnclose} runs at the end (Mercurial 7.2 applies the clone bundle and the following pull in two transactions and runs {@code txnclose} twice; the difference is kept on purpose so that one rollback undoes both).
 * The setting {@code ui.clonebundles} (default true) can turn them off. Only the first usable manifest entry is tried.
 * An entry is usable if its URL is {@code http://} or {@code https://} in lower case or an inline {@code peer-bundle-cache://}
 * entry, its {@code BUNDLESPEC} is supported, its {@code REQUIREDRAM} fits the physical memory, and its {@code DIGEST} is
 * well formed (a comma-separated list of {@code name:hex} that includes {@code sha256} or {@code sha512}); other entries are
 * skipped. If the download cannot start (connection or status error), the pull fails with {@code TRANSPORT}, unless the
 * configuration {@code ui.clonebundlefallback} is true, in which case a normal pull follows. A download whose
 * {@code DIGEST} (SHA-256 if given, otherwise SHA-512) does not match fails with {@code BAD_BUNDLE} and never falls back.
 * @apiNote Host header: for plain http the library connects to the checked IP address, so the {@code Host} header carries the
 * name only if the JVM option {@code -Djdk.httpclient.allowRestrictedHeaders=host} is set; otherwise the IP address is sent as
 * {@code Host}, which is a known limit. The library never sets that option. https connects by name and is not affected.
 * @apiNote Phases and bookmarks: from a publishing server, received changesets are public (a local draft or secret changeset
 * that also exists on the remote becomes public). From a non-publishing server, the remote's phases are followed, but local phases
 * only move toward lower values (observed in Mercurial 7.2: a local public changeset stays public, a local secret one becomes draft, a draft one
 * becomes public when the remote has it public). With {@code setNewAsSecret(true)}, only newly arriving changesets are secret from the start;
 * the phase of existing changesets never changes (also not the public transition from a publishing source), remote bookmarks are
 * not applied, and because it is one transaction there is no moment when a new changeset looks draft or public. This is what
 * yona needs for pull-request references. Bookmarks are created or moved as in Mercurial's pull, and a diverged one creates
 * {@code X@n}. Names excluded from exchange (the environment's {@code bookmarkExclusion}) are never created, moved or deleted.
 * A remote bookmark with a wrong name or value is skipped alone and reported in the result. Mercurial 7.2 differs: it imports remote bookmarks named like a number or containing a colon (observed with {@code 123} and {@code a:b}), while this library skips names that read as a revision (kept on purpose: a remote that is not trusted must not be able to create a bookmark such as {@code tip} or {@code 123} that changes how a revision given by name is read).
 * @apiNote LFS and largefile objects: fetching objects is on by default ({@link #setFetchObjects}). If objects cannot be
 * fetched, the pull is not cancelled; changesets, phases and bookmarks are committed and the result lists what is missing. The
 * object address order is: the LFS address given by the application, the http(s) {@code lfs.url} of the configuration, then an
 * address derived from the source URL; {@code lfs.url=null://} does not mean "fetch no objects" but falls through to the next source (derivation applies only to an http or https source; in Mercurial 7.2, {@code null://} selects a store that fetches nothing; a pull itself fetches no objects there; the difference is kept on purpose because yona writes {@code lfs.url=null://} to every server repository and still needs the objects).
 * Objects are fetched even if the target has no extension configuration, and the {@code lfs} requirement is added (Mercurial 7.2 without the {@code lfs} extension refuses such changesets with "missing processor for flag '0x2000'"; with it, the requirement is added and objects are fetched only when a file is read; the difference is kept on purpose because a server repository has no extension configuration to enable).
 * @apiNote Authentication: credentials come from the user in the address, then those supplied by the application
 * ({@code setCredentials} or {@code setCredentialsProvider}), then the {@code [auth]} configuration, in that order. The library
 * never prompts and stores no password anywhere. Errors guarantee that the repository was not changed, and messages carry no
 * server path or password.
 * @apiNote Errors: {@code HgAuthException} (AUTH; a 401 is distinguishable from other failures);
 * {@code HgAddressRejectedException} (ADDRESS_REJECTED); {@code HgTransportException} ({@code TRANSPORT},
 * {@code REMOTE_NOT_FOUND}, {@code UNRELATED} for two repositories without a common changeset unless {@link #setForce});
 * {@code HgLookupException} ({@code UNKNOWN} for a revision or bookmark the remote lacks); {@code HgFormatException}
 * ({@code BAD_BUNDLE}, {@code PROTOCOL}); {@code HgRejectedException} ({@code HOOK}, and {@code USAGE} for an address form);
 * {@code HgRepositoryException} ({@code LOCKED}, {@code ABANDONED}, {@code ROLLBACK_INCOMPLETE}, {@code IO});
 * {@code HgLimitException} ({@code LIMIT_EXCEEDED} for the total received bytes or a response limit); {@code HgCancelledException}
 * ({@code CANCELLED}, {@code TIMEOUT}; observed while blocked in a read and while fetching LFS objects). Removing a repository
 * folder after a failed import or fork is the application's job.
 * @apiNote Hooks: hooks run with {@code HG_SOURCE=pull} and follow {@code setHooks}, the environment and the configuration. If
 * there is no new changeset, the {@code changegroup} and {@code incoming} hooks and the new-node notification are skipped.
 * @apiNote Local sources: for a local source (a path or {@code file:} allowed by the application), {@code setTimeout},
 * {@code setProgressMonitor} (cancellation and progress), {@code setMaxReceiveBytes} (size of the changegroup the source produces),
 * {@code setHooks}, {@code setNewAsSecret} and revision selection apply. These inputs are accepted but not used and do not
 * change the result: {@code setCredentials}, {@code setCredentialsProvider} (a local source has no authentication),
 * {@code setLfsUrl}, {@code setLfsUrlFromSource} (objects come from the source repository's object folder),
 * {@code setUseCloneBundles} and {@code setStream} (optimizations of remote transports).
 */
public interface PullCommand extends HgCommand<PullResult>, CancellableCommand<PullCommand>, HookedCommand<PullCommand> {

    /**
     * Sets the source address (required).
     *
     * @param source address text; see the type description
     * @return this command
     */
    PullCommand setSource(String source);

    /**
     * Sets the credentials: an HTTP user and password, or an SSH key.
     *
     * @apiNote If a provider is also given with {@link #setCredentialsProvider}, these credentials are used first.
     *
     * @param credentials the credentials
     * @return this command
     */
    PullCommand setCredentials(Credentials credentials);

    /**
     * Sets a credentials provider that is called only when authentication is needed. It is never prompted interactively.
     *
     * @param provider provider of credentials
     * @return this command
     */
    PullCommand setCredentialsProvider(CredentialsProvider provider);

    /**
     * Selects the revisions to pull, like Mercurial's {@code -r}.
     *
     * @apiNote Only ancestors of the nodes that the remote's {@code lookup} resolves are fetched (the union if there are
     * several). An unknown name gives {@code UNKNOWN}; a secret or hidden changeset of the remote is unknown too.
     *
     * @param revisions branch, tag, changeset or bookmark names; the default is all
     * @return this command
     */
    PullCommand setRevisions(List<String> revisions);

    /**
     * Selects branches to pull, like {@code -b}: the heads of these branches and their ancestors.
     *
     * @param branches branch names; default none
     * @return this command
     */
    PullCommand setBranches(List<String> branches);

    /**
     * Selects bookmarks to import, like {@code -B}.
     *
     * @apiNote A named bookmark is moved to the remote position even if it diverged. An unknown bookmark gives
     * {@code UNKNOWN}.
     *
     * @param bookmarks bookmark names; default none
     * @return this command
     */
    PullCommand setBookmarks(List<String> bookmarks);

    /**
     * Receives newly arriving changesets as secret from the start.
     *
     * @apiNote When enabled, the phase of changesets that already existed does not change and remote bookmarks are not applied.
     *
     * @param secret {@code true} to receive as secret; default {@code false}
     * @return this command
     */
    PullCommand setNewAsSecret(boolean secret);

    /**
     * Overrides the repository's evolution exchange switch ({@code OpenOptions.evolutionExchange}) for this call.
     *
     * @param enabled {@code true} or {@code false} to force, {@code null} (default) to follow the repository handle
     * @return this command
     */
    PullCommand setEvolutionExchange(@Nullable Boolean enabled);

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
    PullCommand setVerifyReceived(boolean verify);

    /**
     * Places a bookmark in the same transaction; same meaning as {@code UnbundleCommand.setBookmark}.
     *
     * @apiNote The target must exist in this repository, including a changeset that just arrived. A name excluded from exchange
     * is rejected with {@code HgRejectedException(BOOKMARK)}. Use it to put a reserved bookmark on changesets received with
     * {@code setNewAsSecret(true)}.
     *
     * @param name bookmark name; checked like {@code hg bookmark} does
     * @param target target changeset
     * @param force move the bookmark even if the target is not a descendant of the old target
     * @return this command
     */
    PullCommand setBookmark(String name, NodeId target, boolean force);

    /**
     * Selects whether LFS and largefile objects are fetched too.
     *
     * @param fetch {@code true} (default) to fetch
     * @return this command
     */
    PullCommand setFetchObjects(boolean fetch);

    /**
     * Sets the LFS address given by the application, the first source of the object address order.
     *
     * @param url LFS address, or {@code null} (default) to decide from the configuration and the source
     * @return this command
     */
    PullCommand setLfsUrl(@Nullable String url);

    /**
     * Selects deriving the LFS address from the source address, ignoring {@code lfs.url} of the configuration.
     *
     * @param fromSource {@code true} to derive from the source; default {@code false}
     * @return this command
     */
    PullCommand setLfsUrlFromSource(boolean fromSource);

    /**
     * Selects whether clone bundles are used.
     *
     * @apiNote The address policy also applies to an address given by the remote, and no credentials are sent to it.
     *
     * @param use {@code true} (default) to use clone bundles
     * @return this command
     */
    PullCommand setUseCloneBundles(boolean use);

    /**
     * Selects a stream clone.
     *
     * @apiNote Even when enabled, a stream clone is used only if all of these hold: no revisions are selected, the pull is not
     * secret ({@code setNewAsSecret}), no bookmark placements are requested, the target is not a share, the target repository is
     * empty, and the remote advertises a stream. Otherwise a normal pull is done.
     * @apiNote A stream clone writes the remote's revlog files as they are, so the verification of received data cannot be done.
     * Enable it only for a trusted remote. The name checks (no writes outside the repository) and the requirement checks still
     * apply.
     *
     * @param stream {@code true} to use a stream clone; default {@code false}
     * @return this command
     */
    PullCommand setStream(boolean stream);

    /**
     * Allows pulling between repositories without a common changeset, like {@code force} of Mercurial's pull.
     *
     * @param force {@code true} to allow; default {@code false}
     * @return this command
     */
    PullCommand setForce(boolean force);

    /**
     * Limits the total bytes received from the remote.
     *
     * @apiNote Exceeding it fails with {@code LIMIT_EXCEEDED}.
     *
     * @param maxBytes limit in bytes, or {@code null} (default) to use {@code HgLimits.receiveMaxBytes} of the environment, which
     *        has no limit by default
     * @return this command
     */
    PullCommand setMaxReceiveBytes(@Nullable Long maxBytes);

    /**
     * Pulls and applies the changes.
     *
     * @return the new changesets, phase and bookmark changes and objects that could not be fetched
     * @throws HgRepositoryException on lock failure, an abandoned transaction or I/O failure
     * @throws HgLookupException if a requested revision or bookmark is unknown on the remote
     * @throws HgRejectedException if a hook rejects or the address form is invalid
     * @throws HgLimitException if a receive or response limit is exceeded
     * @throws HgTransportException on a transport failure, a missing remote or unrelated repositories
     * @throws HgFormatException if received data is malformed or fails verification
     * @throws HgCancelledException on cancellation or timeout
     */
    @Override
    PullResult call() throws HgRepositoryException, HgLookupException, HgRejectedException, HgLimitException,
            HgTransportException, HgFormatException, HgCancelledException;
}
