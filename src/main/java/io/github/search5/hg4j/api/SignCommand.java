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
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.SignResult;
import io.github.search5.hg4j.spi.Signer;
import java.util.List;

/**
 * Signs existing changesets, either with a signing commit (a commit that appends lines to {@code .hgsigs}) or with a local
 * signature. Obtained with {@code hg.sign()}.
 *
 * <p>This signs nodes that already exist and is separate from the merge, squash and rebase flows: signing is done by whoever
 * holds the private key, and the server does not sign that it merged. An application that needs it calls this command after the
 * merge. Required input: {@code setTargets} (one or more; an empty list gives {@code EMPTY}), a signature source
 * ({@code setSigner} or {@code setSignatures}), a parent ({@code setParent}, or else the target of {@code setBookmark}) and
 * {@code setUser}; the last two do not apply to a local signature. Message, time, phase, parent expectation and the other inputs
 * follow {@link ParentedWriteCommand}.
 *
 * @apiNote Signing: the {@link Signer} is called once per target in the given order <b>without holding the repository lock</b>;
 * the signed text is only the node, so signing first and locking later gives the same result. Pre-made signature bytes can be
 * passed with {@code setSignatures} (the i-th for the i-th target). If a signature line ({@code <lowercase node> 0 <base64>})
 * would exceed 64 KiB, the signer fails or returns {@code null}, or the bytes are not an OpenPGP signature packet, nothing is
 * written and the call fails with {@code SIGNATURE}. The library handles no keys or passphrases and runs no external program.
 * @apiNote Commit: the new {@code .hgsigs} is the parent's content plus one line per target (duplicates are kept; lines of other
 * heads are not carried over). A closed parent head does not add {@code close}. If a commit with the same input already exists,
 * its node is returned. The default message is {@code Added signature for changeset <first 12 digits>} per target.
 * @apiNote Local signature: with {@code setLocal(true)} the same lines are appended to {@code .hg/localsigs} without a commit.
 * Parent, user, bookmark, phase and hooks are not used. A leftover transaction or an interrupted-rollback marker does not reject
 * it because only the working-directory lock is taken and the store is not written (observed in Mercurial 7.2: {@code sign --local} also succeeds with a leftover journal, while a signing commit is refused).
 * @apiNote Errors (the repository is unchanged): {@code HgRejectedException} with {@code EMPTY}, {@code NULL} (null node as
 * target), {@code SECRET} (a target that is more hidden than the new commit; a draft target may be signed by a public commit),
 * {@code SYMLINK} (the parent's {@code .hgsigs} is a symlink, or for a local signature {@code .hg/localsigs}),
 * {@code SIGNATURE}, and the concurrency and validation kinds of {@link ParentedWriteCommand}; {@code HgLookupException} with
 * {@code UNKNOWN} or {@code HIDDEN} for a target or the parent (a secret one is {@code UNKNOWN} without a secret-including
 * handle); {@code HgRepositoryException}; {@code HgCancelledException}. Hooks are the commit hooks; there are no
 * {@code pre-sign} or {@code post-sign} hooks.
 */
public interface SignCommand extends HgCommand<SignResult>, ParentedWriteCommand<SignCommand> {

    /**
     * Sets the changesets to sign (required).
     *
     * @param targets nodes; order and duplicates determine the order and number of lines
     * @return this command
     */
    SignCommand setTargets(List<NodeId> targets);

    /**
     * Sets the signing facility. It cannot be combined with {@link #setSignatures}.
     *
     * @param signer facility called once per target
     * @return this command
     */
    SignCommand setSigner(Signer signer);

    /**
     * Sets pre-made signature bytes. It cannot be combined with {@link #setSigner}.
     *
     * @param signatures the i-th entry signs the i-th target
     * @return this command
     * @throws IllegalArgumentException if the count differs from the number of targets
     */
    SignCommand setSignatures(List<byte[]> signatures);

    /**
     * Selects a local signature.
     *
     * @param local {@code true} to append to {@code .hg/localsigs} without a commit; default {@code false}
     * @return this command
     */
    SignCommand setLocal(boolean local);

    /**
     * Signs the targets.
     *
     * @return the commit node (absent for a local signature), whether it already existed, the line count and moved bookmarks
     * @throws HgRepositoryException on repository errors
     * @throws HgLookupException if a target or the parent is unknown or hidden
     * @throws HgRejectedException if the input is rejected
     * @throws HgCancelledException on cancellation or timeout
     */
    @Override
    SignResult call() throws HgRepositoryException, HgLookupException, HgRejectedException, HgCancelledException;
}
