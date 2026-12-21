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

/**
 * Entry for one path: "none", "file" or "folder". It is the result of {@code ManifestCommand.findOne()}, which
 * returns {@code null} for none.
 *
 * @apiNote In an old history where a file and a folder have the same name, the answer is the file.
 */
public sealed interface PathEntry permits PathEntry.File, PathEntry.Folder {

    /**
     * A file.
     *
     * @param entry the manifest entry of the file
     */
    record File(ManifestEntry entry) implements PathEntry {}

    /**
     * A folder (it exists because files are below it).
     *
     * @param path folder path, without a trailing {@code /}
     */
    record Folder(String path) implements PathEntry {}
}
