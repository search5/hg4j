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
package io.github.search5.hg4j.lfs;

/**
 * Selects which files {@code LfsFilesCommand} lists.
 */
public enum LfsMode {
    /** LFS files <b>changed</b> by the changeset (those in its file list); the objects a pull request would move. This is the default. */
    CHANGED_BY,
    /** All LFS files in the manifest of the changeset (the repository's LFS file view). */
    ALL
}
