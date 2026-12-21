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
 * Kind of a file (the manifest flag). A folder is not a value of this enum.
 */
public enum FileKind {
    /** Regular file (git mode {@code 100644}). */
    REGULAR,
    /** Executable file (manifest flag {@code x}, git mode {@code 100755}). */
    EXECUTABLE,
    /** Symbolic link (flag {@code l}, git mode {@code 120000}); the content is the target text. */
    SYMLINK
}
