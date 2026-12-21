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
package io.github.search5.hg4j.internal.common;

import org.jspecify.annotations.Nullable;

/**
 * Internal marker implemented by repository paths that were built from a string.
 *
 * <p>Such a path holds UTF-8 bytes. If every character is at most U+00FF and the ISO-8859-1 bytes differ from the UTF-8
 * bytes, {@link #latin1Alternative()} returns the ISO-8859-1 bytes. Writes that modify an existing file use them when the
 * manifest has no entry with the UTF-8 bytes but has one with these. A path given as exact bytes ({@code RepoPath.ofBytes})
 * does not implement this marker.
 */
public interface TextPath {
    /**
     * Returns the ISO-8859-1 bytes of the path, or {@code null} if there is no distinct alternative.
     *
     * @return the bytes, or {@code null} if there is no distinct alternative
     */
    byte @Nullable [] latin1Alternative();
}
