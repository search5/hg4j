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
package io.github.search5.hg4j.repo;

/**
 * Compression method of revlogs ({@code format.revlog-compression}).
 *
 * @apiNote {@code none} ({@code exp-compression-none}, experimental) is not supported, so it has no value here and
 *     cannot be chosen; opening a repository that uses it is refused.
 */
public enum RevlogCompression {
    /** The default. It adds the {@code revlog-compression-zstd} requirement. */
    ZSTD,
    /** No requirement is added (compatible with older clients). */
    ZLIB
}
