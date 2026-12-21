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

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.query.DiffBody;
import io.github.search5.hg4j.query.DiffStatus;
import java.io.IOException;
import java.io.OutputStream;

/**
 * Diff entry for one file. Immutable.
 *
 * <p>The structure ({@link #body()}) and the text ({@link #writeText}) come from the same entry and never
 * disagree, so an application that uses the structure does not have to parse the text again. Entries are ordered
 * by the bytes of the path. Passing the path string back (as a path filter) yields this entry. The entry is
 * created when the {@code DiffStream} hands it out, and only the content of the file currently being compared is
 * on the heap.
 *
 * @apiNote Abstract class; implementations are package-private.
 */
public abstract class FileDiff {

    /** Restricts subclassing to this library. */
    FileDiff() {}

    /**
     * Returns the new path (B side).
     *
     * @return the path; the old path for a deletion
     */
    public abstract String path();

    /**
     * Returns the old path (A side).
     *
     * @return the path for a copy or rename; {@code null} otherwise
     */
    public abstract @Nullable String oldPath();

    /**
     * Returns the status of the entry.
     *
     * @return the status
     */
    public abstract DiffStatus status();

    /**
     * Returns the file kind on the A side.
     *
     * @return the kind, or {@code null} if there is none (an addition)
     */
    public abstract @Nullable FileKind oldKind();

    /**
     * Returns the file kind on the B side.
     *
     * @return the kind, or {@code null} if there is none (a deletion)
     */
    public abstract @Nullable FileKind newKind();

    /**
     * Returns the content of the entry (hunks, binary, too large, object missing, skipped).
     *
     * @return the body
     */
    public abstract DiffBody body();

    /**
     * Writes the Mercurial text of this file (header and hunks, binary wording, git binary patch) as bytes.
     *
     * @apiNote An {@code ObjectMissing}, {@code TooLarge} or {@code Skipped} entry writes nothing, because
     *     Mercurial has no text for it and the library does not invent a substitute. Repeated calls write the
     *     same bytes.
     * @param out the destination
     * @throws IOException if the caller's stream fails
     */
    public abstract void writeText(OutputStream out) throws IOException;
}
