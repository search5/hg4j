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
 * Implementation of {@link MergedFile}, for library internal use.
 */
public final class MergedFileImpl extends MergedFile {
    /** Way to open the content. */
    @FunctionalInterface
    public interface Opener {
        /**
         * Opens the content.
         *
         * @return a new stream
         * @throws HgLookupException if an LFS object is missing
         * @throws HgRepositoryException if reading fails
         */
        InputStream open() throws HgLookupException, HgRepositoryException;
    }

    private final String path;
    private final FileMode mode;
    private final Opener opener;

    /**
     * Creates the file. Intended for use by the library.
     *
     * @param path path in the merge result
     * @param mode file mode
     * @param opener opens the content
     */
    public MergedFileImpl(String path, FileMode mode, Opener opener) {
        this.path = path;
        this.mode = mode;
        this.opener = opener;
    }

    @Override
    public String path() {
        return path;
    }

    @Override
    public FileMode mode() {
        return mode;
    }

    @Override
    public InputStream openContent() throws HgLookupException, HgRepositoryException {
        return opener.open();
    }
}
