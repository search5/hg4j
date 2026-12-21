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
import io.github.search5.hg4j.RepoPath;
import io.github.search5.hg4j.NodeId;

/**
 * One entry of a folder tree.
 *
 * <p>A result is a flat sequence in byte order of the sort key ({@link #sortKey()}), and a folder comes just before
 * the entries below it. Build the hierarchy from {@link #depth()}, not from string prefixes: in a folder with mixed
 * encodings a child string may not start with the parent string. A file {@code a} and a folder {@code a} of the same
 * name both appear.
 */
public sealed interface TreeEntry permits TreeEntry.Folder, TreeEntry.File {

    /**
     * Returns the repository path, relative to the root, without a trailing {@code /} even for a folder.
     *
     * @apiNote Passing this string back yields the same entry.
     * @return the path
     */
    String path();

    /**
     * Returns the original bytes of {@link #path()}; the implementation shares the same bytes.
     *
     * @return the raw path
     */
    RepoPath rawPath();

    /**
     * Returns the last name component, relative to the queried folder.
     *
     * @return the name
     */
    String name();

    /**
     * Returns the level below the queried folder.
     *
     * @return the depth; 1 means directly below
     */
    int depth();

    /**
     * Returns the last changeset that changed the entry (for a folder, the last one that changed anything
     * below it).
     *
     * @return the node, or {@code null} if it was not requested
     */
    @Nullable NodeId lastChange();

    /**
     * Returns the key for continuing a listing: the path for a file, the path plus {@code /} for a folder.
     *
     * @apiNote Pass the key of the last entry of the previous response to {@code setAfterKey}.
     * @return the sort key
     */
    String sortKey();

    /**
     * A folder.
     *
     * @param path the path
     * @param name the name component
     * @param depth the level
     * @param lastChange the last change, only if requested
     * @param rawPath the original bytes of the path
     */
    record Folder(String path, String name, int depth, @Nullable NodeId lastChange, RepoPath rawPath) implements TreeEntry {
        /** {@inheritDoc} */
        @Override public String sortKey() { return path + "/"; }
    }

    /**
     * A file.
     *
     * @param path the path
     * @param name the name component
     * @param depth the level
     * @param kind regular, executable or symlink
     * @param fileNode node of the filelog revision
     * @param size size in bytes (for LFS the size in the pointer; the object is not read), or {@code null} if
     *     not requested
     * @param lastChange the last change, only if requested
     * @param rawPath the original bytes of the path
     */
    record File(String path, String name, int depth, FileKind kind, NodeId fileNode, @Nullable Long size, @Nullable NodeId lastChange,
                RepoPath rawPath) implements TreeEntry {
        /** {@inheritDoc} */
        @Override public String sortKey() { return path; }
    }
}
