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
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.lfs.LfsMode;
import io.github.search5.hg4j.model.LfsFile;
import java.util.List;

/**
 * Lists the LFS files of a revision with their pointers and, optionally, the state of their objects in this repository. Obtained
 * with {@code hg.lfsFiles()}.
 *
 * <p>Two queries ({@link #setMode}): {@code CHANGED_BY} (default; LFS files <em>changed</em> by that changeset, i.e. the objects
 * a pull request would move) and {@code ALL} (every LFS file in the changeset's whole manifest, for a repository LFS screen).
 * Results are sorted by path.
 *
 * @apiNote Objects need not exist: only pointers are read. With {@link #setCheckObjects}{@code (true)} each entry reports
 * {@code PRESENT} or {@code MISSING} for the object file in this repository's object directory (user caches are not consulted and
 * content hashes are not recomputed); this is how objects missing after an import are found and then fetched with
 * {@link FetchObjectsCommand}. Only the object's length is compared with the size in the pointer. No command deletes objects; usage totals are computed by the application from
 * {@code RepositoryInfo.lfsObjectsDir()}. A repository whose requirements lack {@code lfs}, and the null revision, give an empty
 * list.
 * @apiNote {@link #setIncludeDeleted}{@code (true)} (only for {@code CHANGED_BY}) adds, without a pointer and marked
 * {@code deleted}, paths removed in that changeset that were LFS in the first parent (or the second if there is none). A path that
 * changed from LFS to a normal file is not added.
 * @apiNote Errors: {@code HgLookupException(UNKNOWN | HIDDEN | AMBIGUOUS)}; {@code HgRepositoryException(CORRUPT | IO)}.
 */
public interface LfsFilesCommand extends HgCommand<List<LfsFile>> {

    /**
     * Sets the revision (required).
     *
     * @param revision revision selector
     * @return this command
     */
    LfsFilesCommand setRevision(RevisionSelector revision);

    /**
     * Sets the revision (required).
     *
     * @param revision resolved node
     * @return this command
     */
    LfsFilesCommand setRevision(NodeId revision);

    /**
     * Chooses which files are listed.
     *
     * @param mode query mode; default {@code CHANGED_BY}
     * @return this command
     */
    LfsFilesCommand setMode(LfsMode mode);

    /**
     * Adds deleted LFS files (only for {@code CHANGED_BY}).
     *
     * @param includeDeleted {@code true} to add them; default {@code false}
     * @return this command
     */
    LfsFilesCommand setIncludeDeleted(boolean includeDeleted);

    /**
     * Fills in the object state of each entry.
     *
     * @param checkObjects {@code true} to check; default {@code false}
     * @return this command
     */
    LfsFilesCommand setCheckObjects(boolean checkObjects);

    @Override
    List<LfsFile> call() throws HgLookupException, HgRepositoryException;
}
