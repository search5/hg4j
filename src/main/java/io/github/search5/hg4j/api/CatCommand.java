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
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Reads the content of one file at a revision. Obtained with {@code hg.cat()}.
 *
 * <p>Call exactly one consumption method, once: {@link #call()} (whole content as {@code byte[]}), {@link #copyTo} (to a stream),
 * {@link #openStream} (an {@code InputStream} the caller closes), {@link #readHead} (first n bytes, for binary or MIME
 * detection) or {@link #size} (length only). Example: {@code hg.cat().setRevision(node).setPath("a.txt").call()}.
 *
 * @apiNote Content: LFS and largefiles (when required, {@code <p>}; {@code .hglf/<p>} is a 41-byte standin) yield the real
 * content. No line-ending conversion and no {@code [decode]} filters are applied. Objects are read only from this repository's own
 * directory; user caches and remotes are never consulted. Length and hash are verified while reading.
 * @apiNote Limits: {@link #call()} refuses content above {@code HgLimits.catInMemoryMaxBytes} (default 64 MiB) with
 * {@code TOO_LARGE}; for LFS this is decided from the pointer size before reading. {@link #copyTo} has no limit and uses heap
 * independent of file size. {@link #size} returns the pointer's size for LFS without reading the body and works even if the object
 * is missing.
 * @apiNote Damaged size field: the size recorded in the revlog index is not needed to read the content, so a wrong value (a
 * negative one included) never causes an internal error. The result is the real content, or a {@code CORRUPT} rejection if the content
 * is damaged; the {@link #call()} limit refuses only when the recorded size is above the limit.
 * @apiNote Verification failure always ends with {@code HgRepositoryException(CORRUPT)} at the end, even if {@code copyTo}
 * already wrote part of the data; when reading from {@link #openStream} it appears as an {@code IOException} caused by
 * {@code HgRepositoryException}. An error in the caller's {@code OutputStream} becomes {@code HgRepositoryException(IO)}.
 * @apiNote Errors: {@code HgLookupException} with {@code UNKNOWN} (revision or path missing, also a file at the null node),
 * {@code HIDDEN}, {@code AMBIGUOUS}, {@code NOT_A_FILE} (directory path), {@code LFS_MISSING} (carries path, oid and size) or
 * {@code CENSORED} (when {@code censor.policy} is the default abort).
 * @apiNote Path input: {@code .} components and repeated or trailing {@code /} are removed first (as Mercurial's command line
 * does); a path with a {@code ..} component, an absolute path or a path with NUL cannot open a filelog and gives the same
 * {@code HgLookupException(UNKNOWN)} as a missing path; the message does not reveal path structure.
 */
public interface CatCommand extends HgCommand<byte[]> {

    /**
     * Sets the revision (required).
     *
     * @param revision revision selector; wrap user text in {@code new RevisionSelector.Any(text)}; bookmark, tag and branch names are accepted
     * @return this command
     */
    CatCommand setRevision(RevisionSelector revision);

    /**
     * Sets the revision (required).
     *
     * @param revision resolved node
     * @return this command
     */
    CatCommand setRevision(NodeId revision);

    /**
     * Sets the file path (required).
     *
     * @param path repository path with {@code /} separators, used as is; not a pattern
     * @return this command
     */
    CatCommand setPath(String path);

    /**
     * Sets the file path as raw bytes. Use either this or {@link #setPath(String)}.
     *
     * @param path repository path
     * @return this command
     */
    CatCommand setPath(RepoPath path);

    /**
     * Returns the whole content.
     *
     * @return file content
     * @throws HgLookupException see the type description
     * @throws HgLimitException when the content exceeds the in-memory limit
     * @throws HgRepositoryException on corruption or I/O failure
     */
    @Override
    byte[] call() throws HgLookupException, HgLimitException, HgRepositoryException;

    /**
     * Writes the content to a stream (no size limit).
     *
     * @param out target stream; not closed
     * @return number of bytes written
     * @throws HgLookupException see the type description
     * @throws HgRepositoryException on corruption, I/O failure or a failing {@code out}
     */
    long copyTo(OutputStream out) throws HgLookupException, HgRepositoryException;

    /**
     * Opens a new stream over the content.
     *
     * @return stream; the caller closes it
     * @throws HgLookupException a missing object and similar errors are thrown before the stream opens
     * @throws HgRepositoryException on I/O failure
     */
    InputStream openStream() throws HgLookupException, HgRepositoryException;

    /**
     * Reads the first bytes of the content.
     *
     * @param maxBytes maximum number of bytes, 0 or more
     * @return up to {@code maxBytes} bytes (fewer if the file is shorter)
     * @throws HgLookupException see the type description
     * @throws HgRepositoryException on corruption or I/O failure
     */
    byte[] readHead(int maxBytes) throws HgLookupException, HgRepositoryException;

    /**
     * Returns the content length.
     *
     * @return length in bytes
     * @throws HgLookupException see the type description
     * @throws HgRepositoryException on corruption or I/O failure
     */
    long size() throws HgLookupException, HgRepositoryException;

    /**
     * Sets a deadline for one call.
     *
     * @param timeout positive duration
     * @return this command
     * @apiNote Measured from the start of each {@code call}, {@code copyTo}, {@code readHead} or {@code size}, and from the opening
     * of {@code openStream} (the worker thread observes the same deadline and {@code read} then reports an {@code IOException}).
     * On expiry {@code HgLookupException(TIMEOUT)} is thrown with no partial result; an interrupt gives {@code CANCELLED}. The default
     * is no deadline. Checked roughly every 1024 steps inside long loops, as in {@link StatusCommand#setTimeout}.
     */
    CatCommand setTimeout(java.time.Duration timeout);
}
