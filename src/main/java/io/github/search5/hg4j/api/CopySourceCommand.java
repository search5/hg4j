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
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.CopySource;

/**
 * Returns the copy source recorded on a file revision. Obtained with {@code hg.copySource()}.
 *
 * <p>Given a revision and a path, it answers the copy information of that file revision (source path and source filelog node,
 * LFS included), or {@code null} if there is none. File content is not read.
 *
 * @apiNote Only what is recorded on that file revision is reported; to follow copies across intermediate commits use
 * {@link StatusCommand}.
 * @apiNote Errors: {@code HgLookupException} with {@code UNKNOWN} (including a file missing in that revision and a directory
 * path, which is not a file of the manifest) or {@code HIDDEN}. Path input: {@code .} components and repeated or trailing {@code /} are removed first (as Mercurial's command line does); a path
 * with a {@code ..} component, an absolute path or a path with NUL cannot open a filelog and gives the same
 * {@code HgLookupException(UNKNOWN)} as a missing path; the message does not reveal path structure.
 */
public interface CopySourceCommand extends HgCommand<@Nullable CopySource> {

    /**
     * Sets the revision (required).
     *
     * @param revision revision selector
     * @return this command
     */
    CopySourceCommand setRevision(RevisionSelector revision);

    /**
     * Sets the revision (required).
     *
     * @param revision resolved node
     * @return this command
     */
    CopySourceCommand setRevision(NodeId revision);

    /**
     * Sets the file path (required).
     *
     * @param path repository path with {@code /} separators
     * @return this command
     */
    CopySourceCommand setPath(String path);

    /**
     * Sets the file path as raw bytes.
     *
     * @param path repository path
     * @return this command
     */
    CopySourceCommand setPath(RepoPath path);

    @Override
    @Nullable CopySource call() throws HgLookupException, HgRepositoryException;
}
