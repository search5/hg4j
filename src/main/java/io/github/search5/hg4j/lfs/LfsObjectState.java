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
 * State of an LFS object in this repository.
 *
 * @apiNote Only the repository's own object folder is examined; the user cache is not. A missing object is
 *     normal, for example an object that could not be received during an import, or in a repository brought
 *     in by file unbundle.
 */
public enum LfsObjectState {
    /** Not checked (not requested, or the file was deleted). */
    NOT_CHECKED,
    /** The object file exists. Only the name and size are checked; the content hash is not recomputed. */
    PRESENT,
    /** The object file does not exist. The application can fill it with {@code fetchObjects}. */
    MISSING
}
