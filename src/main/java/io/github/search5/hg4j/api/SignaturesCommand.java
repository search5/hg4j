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

import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.SignatureEntry;
import java.time.Instant;
import java.util.List;

/**
 * Reads the {@code .hgsigs} signatures of the repository and verifies them with public keys supplied by the application.
 * Obtained with {@code hg.signatures()}.
 *
 * <p>The command writes nothing and takes no lock. It does not use a server keyring, a gpg program, a trust database or the
 * network.
 *
 * @apiNote What is read: all head revisions of the {@code .hgsigs} filelog (revisions without children inside the filelog),
 * then {@code .hg/localsigs}. This is independent of changelog heads, branches and any working copy. The signatures of the last
 * content remain after a commit that deleted the file, and lines deleted in a descendant revision are not read. Duplicates are not
 * removed. Entries are streamed in this order: the {@code .hgsigs} head revisions by descending filelog revision number
 * (filelog revision numbers differ between repositories, so the order is not portable), then the lines of
 * {@code .hg/localsigs}; within one revision, in file order. {@link Listing#VALID_ONLY} instead sorts the valid entries by
 * the revision number of the signed changeset, highest first, keeping the stream order within one target.
 * @apiNote Secret scope: the result of a default handle equals that of a repository without secret changesets (heads held only
 * by secret changesets and signatures of secret targets are omitted). A handle from {@code hg.includingSecret()} reads
 * everything. Naming a node with {@link #setTarget} does not include secret changesets: on a default handle a secret target gives
 * {@code HgLookupException(UNKNOWN)} whether or not it has signatures.
 * @apiNote Result and memory: the result is a streaming {@link HgCursor}, so a large {@code .hgsigs} is read line by line.
 * {@link Listing#VALID_ONLY} collects its results first and therefore uses memory proportional to the number of valid entries.
 * A line holds at most 64 KiB; a longer line becomes a single {@code BAD_LINE} entry. Verification of the same
 * {@code (node, version, signature)} gives the same answer within one call (the verdict is computed once and cached per call). Of the signature
 * bytes of a line, the leading complete signature is verified; anything after it does not affect that verdict and is not verified,
 * and a line that does not start with a signature counts as unsigned. Compressed content is not decompressed.
 * @apiNote Keys and time: the keys of {@link #setKeys} are armored or binary public keys including subkeys, user ids,
 * self-signatures and revocations. The same key list may be shared by several threads (it is immutable after loading). Expiry and
 * revocation are judged at {@link #setNow} (default: the environment clock), not at the time of signing.
 * @apiNote Errors: {@code HgLookupException} ({@code UNKNOWN}, {@code HIDDEN} for the {@link #setTarget} node) and
 * {@code HgRepositoryException} ({@code CORRUPT}, {@code IO}). There is no {@code USAGE} rejection; an unreadable public key is not
 * an error (see {@link #setKeys}). A censored {@code .hgsigs} revision is not an exception but an entry with status
 * {@code CENSORED}. An {@code .hgsigs} revision stored through LFS is read from the object; a revision that cannot be read
 * (missing object, corruption) yields one {@code UNREADABLE} entry for that revision only.
 */
public interface SignaturesCommand extends HgCommand<HgCursor<SignatureEntry>> {

    /** Selects which entries are returned. */
    enum Listing {
        /** Only valid signatures, the compatible list of Mercurial's {@code sigs} and {@code sigcheck}. This is the default. */
        VALID_ONLY,
        /**
         * All entries, including status and line problems: invalid signatures ({@code REVOKED}, {@code BAD},
         * {@code UNKNOWN_KEY}, {@code UNSUPPORTED}) and line problems ({@code BAD_LINE}, {@code UNKNOWN_VERSION},
         * {@code UNKNOWN_NODE}, {@code HIDDEN}, {@code CENSORED}). A line that is not verified is one entry, also when it holds
         * zero signatures.
         */
        ALL_ENTRIES
    }

    /**
     * Sets the public keys used for verification.
     *
     * @apiNote An empty list makes every signature {@code UNKNOWN_KEY}. An item that cannot be parsed is dropped from the list
     * (signatures made with it become {@code UNKNOWN_KEY} or {@code BAD}); the call does not fail, and a warning {@code HgEvent}
     * reports each dropped item, so one bad key does not block everything.
     *
     * @param publicKeys keys as armored or binary bytes; neither the list nor an item may be {@code null}
     * @return this command
     * @throws IllegalArgumentException if the list or an item is {@code null}
     */
    SignaturesCommand setKeys(List<byte[]> publicKeys);

    /**
     * Sets the time at which signatures are judged.
     *
     * @param now judgement time; default is the environment clock
     * @return this command
     */
    SignaturesCommand setNow(Instant now);

    /**
     * Restricts the result to the signatures of one changeset, like Mercurial's {@code sigcheck}.
     *
     * @apiNote Only lines whose node field equals the changeset's 40 <em>lowercase</em> hexadecimal digits match; a line
     * written in uppercase is not found. If there is no signature, the result is empty. The default is all.
     *
     * @param target the changeset
     * @return this command
     */
    SignaturesCommand setTarget(NodeId target);

    /**
     * Sets the range of returned entries.
     *
     * @param listing the range; default {@link Listing#VALID_ONLY}
     * @return this command
     */
    SignaturesCommand setListing(Listing listing);

    /**
     * Reads and verifies the signatures.
     *
     * @return the entries, streamed unless {@link Listing#VALID_ONLY} collects them
     * @throws HgLookupException if the {@link #setTarget} node is unknown or hidden
     * @throws HgRepositoryException on corruption or I/O failure
     */
    @Override
    HgCursor<SignatureEntry> call() throws HgLookupException, HgRepositoryException;
}
