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
package io.github.search5.hg4j.model;

import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.write.FileMode;
import java.io.InputStream;

/**
 * One file of a {@code TreeMergeCommand} result that is to be added to, or to replace a file in, "ours".
 *
 * <p>The content is read as a stream, one file at a time.
 *
 * @apiNote Not thread safe: it relies on repository resources, so use it only on the same thread and while the
 *     {@code Hg} is open.
 */
public abstract class MergedFile {

    /** Restricts subclassing to this library. */
    MergedFile() {}

    /**
     * Returns the path in the merge result.
     *
     * @return the path; the new path for a renamed file
     */
    public abstract String path();

    /**
     * Returns the file mode.
     *
     * @return regular, executable or symlink; {@link FileMode#KEEP} never appears
     */
    public abstract FileMode mode();

    /**
     * Opens the content as a stream.
     *
     * @apiNote Each call returns a new stream, which the caller closes. The marked text of a {@code CONTENT}
     *     conflict is not available here; use {@link ConflictedFile#openMarkedText()}.
     * @return a new stream
     * @throws HgLookupException with kind {@code LFS_MISSING} if the object of this file is missing
     *     ({@code missingObjects} lists only this file)
     * @throws HgRepositoryException with kind {@code IO} if reading fails
     */
    public abstract InputStream openContent() throws HgLookupException, HgRepositoryException;
}
