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

/**
 * File mode. Used by write input and by merge test results; {@link #KEEP} never appears in a result.
 */
public enum FileMode {
    /** Regular file. */
    REGULAR,
    /** File with the executable flag. */
    EXECUTABLE,
    /** Symbolic link. The content is the link target bytes; an empty target and NUL are rejected with kind {@code SYMLINK}. */
    SYMLINK,
    /**
     * Keep (input only). A put keeps the mode of the same path in the parent, or regular if there is none. A
     * rename or copy keeps the mode of the <b>source</b>, not of a file that already existed at the target
     * path.
     */
    KEEP
}
