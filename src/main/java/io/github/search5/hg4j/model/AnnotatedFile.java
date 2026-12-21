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

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RepoPath;
import java.util.List;

/**
 * Line-by-line origin of one file (the result of annotate).
 *
 * <p>Line numbers run from 0 to below {@link #lineCount()}. Line text is the original bytes including the line
 * ending ({@code \n}, or {@code \r\n} for CRLF). A last line without a line break stays without one.
 *
 * @apiNote Immutable and independent of repository resources: everything is in memory, so a result remains
 *     usable after the {@code Hg} is closed.
 * @apiNote Mercurial's column-aligned text adds a line break after a last line that lacks one; this result does
 *     not.
 */
public abstract class AnnotatedFile {

    /** Restricts subclassing to this library. */
    AnnotatedFile() {}

    /**
     * Returns the requested path (the path at that revision).
     *
     * @return the path
     */
    public abstract RepoPath path();

    /**
     * Returns the node of the revision being viewed.
     *
     * @return the node
     */
    public abstract NodeId revision();

    /**
     * Tells whether the file is binary and no lines were produced.
     *
     * @return {@code true} only when {@code setTreatAsText(false)} was used and the file is binary; then
     *     {@link #lineCount()} is 0
     */
    public abstract boolean isBinary();

    /**
     * Returns the number of lines.
     *
     * @return the count; 0 for an empty file
     */
    public abstract int lineCount();

    /**
     * Returns the whole file content (the line texts joined).
     *
     * @return a copy of the bytes
     */
    public abstract byte[] contents();

    /**
     * Returns the text of line {@code i}, including its line ending.
     *
     * @param i line index, 0-based
     * @return a copy of the line bytes
     * @throws IndexOutOfBoundsException if {@code i} is out of range
     */
    public abstract byte[] lineBytes(int i);

    /**
     * Returns the originating changeset and file of line {@code i}.
     *
     * @apiNote The same origin is the same object, or an object that compares equal.
     * @param i line index, 0-based
     * @return the origin
     * @throws IndexOutOfBoundsException if {@code i} is out of range
     */
    public abstract AnnotateOrigin origin(int i);

    /**
     * Returns the line number the line had when it first appeared in the origin file.
     *
     * @param i line index, 0-based
     * @return the line number, 1-based (the value of {@code hg -l})
     * @throws IndexOutOfBoundsException if {@code i} is out of range
     */
    public abstract int originLine(int i);

    /**
     * Returns a list view with one value per line.
     *
     * @apiNote Elements are created lazily, on access.
     * @return the list view
     */
    public abstract List<AnnotatedLine> lines();
}
