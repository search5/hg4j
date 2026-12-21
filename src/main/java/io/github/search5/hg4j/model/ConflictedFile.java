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
 * One <b>conflicted file</b> in the result of a merge-style command.
 *
 * <p>It is a light handle holding the path and kind. The merge text with conflict markers is created on demand
 * by {@link #openMarkedText()}, so even 20,000 conflicted files do not keep their texts in memory. A conflict
 * is a result, not an exception, and when there are several, <b>all</b> are reported.
 *
 * @apiNote Not thread safe: it relies on repository resources, so use it only on the same thread and while the
 *     {@code Hg} is open.
 * @apiNote For a source blocked in a graft chain, the text is built with the <b>intermediate result</b> of the
 *     earlier sources as "ours". That intermediate result is not in the repository, so this handle is the only
 *     way to get it.
 */
public abstract class ConflictedFile {

    /** Restricts subclassing to this library. */
    ConflictedFile() {}

    /**
     * Kind of conflict. A file has one kind; if several fit, the first in the order below is used. There is
     * no kind specific to subrepositories.
     */
    public enum Kind {
        /** A file and a folder overlap, or the path cannot be created. */
        PATH,
        /** Both sides changed a largefile, or a large and a regular file overlap. */
        LARGE,
        /** One side deleted and the other modified. */
        DELETE,
        /** A symlink is involved. The "ours" version is kept. */
        SYMLINK,
        /** Content contains NUL. The "ours" version is kept. */
        BINARY,
        /** Line merge conflict. Text with markers is available. */
        CONTENT
    }

    /**
     * Returns the path in the merge result.
     *
     * @return the path; the new name if a rename is involved, the file side's name for a file and folder overlap
     */
    public abstract String path();

    /**
     * Returns the kind of conflict.
     *
     * @return the kind
     */
    public abstract Kind kind();

    /**
     * Tells whether marked text is available.
     *
     * @return {@code true} only for {@link Kind#CONTENT}
     */
    public abstract boolean hasMarkedText();

    /**
     * Opens a stream of the merge text with conflict markers ({@code <<<<<<<}, {@code =======},
     * {@code >>>>>>>}). Common lines at the start and end are kept outside the markers; labels come from the
     * request's {@code setMarkerLabels}.
     *
     * @apiNote Each call returns a new stream, which the caller closes.
     * @return a new stream
     * @throws HgRepositoryException with kind {@code IO} if reading fails
     * @throws IllegalStateException if {@link #hasMarkedText()} is {@code false}
     */
    public abstract InputStream openMarkedText() throws HgRepositoryException;
}
