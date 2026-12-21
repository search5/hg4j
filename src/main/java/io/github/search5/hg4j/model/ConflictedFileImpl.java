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

import io.github.search5.hg4j.errors.HgRepositoryException;
import java.io.InputStream;

/**
 * Implementation of {@link ConflictedFile}, for library internal use.
 *
 * @implNote The marked text is computed when requested, so a large number of conflicts does not hold their
 *     texts in memory.
 */
public final class ConflictedFileImpl extends ConflictedFile {
    /** Way to open the marked text. */
    @FunctionalInterface
    public interface Opener {
        /**
         * Opens the marked text.
         *
         * @return a new stream
         * @throws HgRepositoryException on failure
         */
        InputStream open() throws HgRepositoryException;
    }

    private final String path;
    private final Kind kind;
    private final Opener opener;

    /**
     * Creates the handle. Intended for use by the library.
     *
     * @param path path in the merge result
     * @param kind kind of conflict
     * @param opener opens the marked text; used only for {@link Kind#CONTENT}
     */
    public ConflictedFileImpl(String path, Kind kind, Opener opener) {
        this.path = path;
        this.kind = kind;
        this.opener = opener;
    }

    @Override
    public String path() {
        return path;
    }

    @Override
    public Kind kind() {
        return kind;
    }

    @Override
    public boolean hasMarkedText() {
        return kind == Kind.CONTENT;
    }

    @Override
    public InputStream openMarkedText() throws HgRepositoryException {
        if (kind != Kind.CONTENT) {
            throw new io.github.search5.hg4j.errors.HgRepositoryException("this conflict has no marked text", io.github.search5.hg4j.errors.HgErrorKind.USAGE);
        }
        return opener.open();
    }
}
