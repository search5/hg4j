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
import io.github.search5.hg4j.RepoPath;
import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.ManifestEntry;
import io.github.search5.hg4j.model.PathEntry;

/**
 * Lists all files of a revision, or looks up the entry of a single path. Obtained with {@code hg.manifest()}.
 *
 * <p>{@link #call()} returns {@link ManifestEntry} values in path byte order, like {@code hg manifest --debug -r}; for large
 * repositories the folder query {@link TreeCommand} is cheaper. {@link #findOne()} answers only for the path set with
 * {@link #setPath} and does not build the full list. Call exactly one of the two, once. The command is read-only.
 *
 * @apiNote Revision: required; there is no default revision because a server repository has no working-copy parent. The null
 * node yields an empty list from {@code call()} and {@code null} from {@code findOne()}.
 * @apiNote Errors: {@code HgLookupException} with {@code UNKNOWN}, {@code HIDDEN} or {@code AMBIGUOUS}, and
 * {@code HgRepositoryException} with {@code CORRUPT} or {@code IO}.
 * @apiNote Path input: {@code .} components and repeated or trailing {@code /} are removed first (as Mercurial's command line
 * does); a path with a {@code ..} component, an absolute path or a path with NUL gives the same
 * {@code HgLookupException(UNKNOWN)} as a missing path; the message does not reveal path structure.
 */
public interface ManifestCommand extends HgCommand<HgCursor<ManifestEntry>> {

    /**
     * Sets the revision (required).
     *
     * @param revision revision selector
     * @return this command
     */
    ManifestCommand setRevision(RevisionSelector revision);

    /**
     * Sets the revision (required).
     *
     * @param revision resolved node
     * @return this command
     */
    ManifestCommand setRevision(NodeId revision);

    /**
     * Sets the path that {@link #findOne()} looks up.
     *
     * @param path repository path with {@code /} separators; not a pattern, and a trailing {@code /} matches nothing
     * @return this command
     */
    ManifestCommand setPath(String path);

    /**
     * Sets the path as raw bytes. Use either this or {@link #setPath(String)}.
     *
     * @param path repository path
     * @return this command
     */
    ManifestCommand setPath(RepoPath path);

    /**
     * Returns the manifest of the revision.
     *
     * @return entries in path byte order; the cursor is lazy, see {@link #setTimeout}
     * @throws HgLookupException if the revision cannot be resolved, or on timeout or cancellation
     * @throws HgRepositoryException on corruption or I/O failure
     */
    @Override
    HgCursor<ManifestEntry> call() throws HgLookupException, HgRepositoryException;

    /**
     * Looks up the entry of the path set with {@link #setPath}.
     *
     * @return the file or folder entry, or {@code null} if the path does not exist; if a file and a folder share the name, the
     *         file is returned
     * @throws HgLookupException if the revision cannot be resolved or the path is invalid
     * @throws HgRepositoryException on corruption or I/O failure
     */
    @Nullable PathEntry findOne() throws HgLookupException, HgRepositoryException;

    /**
     * Sets the deadline of one call.
     *
     * @apiNote The deadline is counted from the start of {@code call()}; when it passes, the call fails with
     * {@code HgLookupException(TIMEOUT)} and there is no partial result. An interrupted thread gives {@code CANCELLED}. The
     * default is no deadline (only interruption is observed). The returned cursor is lazy: every {@code hasNext} and
     * {@code next} checks the same deadline and reports expiry as {@code HgCursorException}. Inside long loops the check runs about
     * every 1024 steps. Same contract as {@link StatusCommand#setTimeout}.
     *
     * @param timeout positive duration
     * @return this command
     */
    ManifestCommand setTimeout(java.time.Duration timeout);
}
