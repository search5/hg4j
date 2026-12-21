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
package io.github.search5.hg4j.write;

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.RepoPath;
import io.github.search5.hg4j.FileContent;

/**
 * One <b>file change</b> of a commit made without a working copy.
 *
 * <p>All changes are declarations relative to the <b>parent's manifest</b>, and their order has no meaning.
 * Content is a {@link FileContent} supplier and is never loaded whole into the heap (a 384 MiB file can be
 * committed with a 256 MiB heap).
 *
 * @apiNote Immutable and thread safe; a content supplier is the caller's responsibility.
 * @apiNote Common checks: the source of a delete, rename or copy must exist in the parent as a file (a folder
 *     is not a file), otherwise kind {@code MISSING}; source and target equal gives {@code PATH}. A path that
 *     is a target twice, or a delete that overlaps a target, gives {@code CONFLICT}, as does a result that
 *     would hold both a file {@code a} and {@code a/...}.
 * @apiNote A path that newly appears (a put path, the target of a rename or copy) goes through the path
 *     safety checks and a violation gives {@code PATH}. The path of a delete and the source of a rename or
 *     copy only need to be a name that exists in the parent, so that a bad name already imported can be
 *     removed.
 * @apiNote The source of a rename may be the target of another change in the same request (a swap).
 */
public sealed interface FileChange
        permits FileChange.Put, FileChange.Delete, FileChange.Rename, FileChange.Copy {

    /**
     * Put: the path gets this content and mode.
     *
     * @apiNote A new path is written as UTF-8 bytes. When an existing file is modified, the bytes found by the
     *     usual lookup order (UTF-8 first, then ISO-8859-1) are kept; to address by bytes exactly use
     *     {@link RepoPath#ofBytes}.
     * @param path repository-relative path
     * @param content the content; required
     * @param mode the mode; {@code null} means {@link FileMode#KEEP}
     */
    record Put(RepoPath path, FileContent content, @Nullable FileMode mode) implements FileChange {
        /**
         * Creates a put for a string path.
         *
         * @param path the path text, converted with {@code RepoPath.of(path)}
         * @param content the content; required
         * @param mode the mode; {@code null} means {@link FileMode#KEEP}
         */
        public Put(String path, FileContent content, @Nullable FileMode mode) {
            this(RepoPath.of(path), content, mode);
        }
    }

    /**
     * Delete: the path leaves the manifest.
     *
     * @param path path of a file in the parent
     */
    record Delete(RepoPath path) implements FileChange {
        /**
         * Creates a delete for a string path.
         *
         * @param path the path text
         */
        public Delete(String path) {
            this(RepoPath.of(path));
        }
    }

    /**
     * Rename: the source leaves the manifest and the target becomes a copy revision of the source.
     *
     * @apiNote The copy information points directly at the one source, even if the target already exists in
     *     the parent.
     * @param from source path (a file in the parent)
     * @param to target path
     * @param content the content; {@code null} means the <b>parent's</b> content of the source, even if the
     *     same request modifies the source
     * @param mode the mode; {@code null} means the mode of the source
     */
    record Rename(RepoPath from, RepoPath to, @Nullable FileContent content, @Nullable FileMode mode) implements FileChange {
        /**
         * Creates a rename for string paths.
         *
         * @param from source path text
         * @param to target path text
         * @param content the content, or {@code null} for the parent's source content
         * @param mode the mode, or {@code null} for the source's mode
         */
        public Rename(String from, String to, @Nullable FileContent content, @Nullable FileMode mode) {
            this(RepoPath.of(from), RepoPath.of(to), content, mode);
        }
    }

    /**
     * Copy: the source stays and the target becomes a copy revision of the source.
     *
     * @param from source path (a file in the parent)
     * @param to target path
     * @param content the content; {@code null} means the parent's content of the source
     * @param mode the mode; {@code null} means the mode of the source
     */
    record Copy(RepoPath from, RepoPath to, @Nullable FileContent content, @Nullable FileMode mode) implements FileChange {
        /**
         * Creates a copy for string paths.
         *
         * @param from source path text
         * @param to target path text
         * @param content the content, or {@code null} for the parent's source content
         * @param mode the mode, or {@code null} for the source's mode
         */
        public Copy(String from, String to, @Nullable FileContent content, @Nullable FileMode mode) {
            this(RepoPath.of(from), RepoPath.of(to), content, mode);
        }
    }
}
