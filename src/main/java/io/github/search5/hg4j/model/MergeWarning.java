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
 * A warning of a merge that is not a conflict but that an application may want to know. Immutable.
 *
 * @param path the path
 * @param kind the kind of warning
 */
public record MergeWarning(String path, Kind kind) {

    /** Kind of warning. */
    public enum Kind {
        /** Both sides renamed the same file to different names. */
        RENAMED_DIFFERENTLY,
        /** One side deleted the file and the other renamed it. */
        DELETE_VS_RENAME,
        /** Files with the same content and no common ancestor differ in the executable bit. */
        EXECUTABLE_BIT_DIFFERS
    }
}
