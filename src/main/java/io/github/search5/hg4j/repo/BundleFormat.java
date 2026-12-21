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
 * Format of a clone bundle that the server generates automatically. These are the four required names.
 *
 * <p>The text written in configuration is the constant name in lower case with {@code _} replaced by {@code -}
 * ({@code GZIP_V2} becomes {@code gzip-v2}).
 *
 * @apiNote An unknown name, an upper-case name or {@code zstd-v1} is refused with {@code HgRejectedException} of
 *     kind {@code USAGE}. The {@code -v1} and {@code -v3} variants, short names and names with attributes that
 *     Mercurial also accepts are not in this type.
 */
public enum BundleFormat {
    /** Accepted by every client. */
    GZIP_V2,
    /** Small and fast; only for clients that support zstd. */
    ZSTD_V2,
    /** Uncompressed. */
    NONE_V2,
    /** Compressed with bzip2. */
    BZIP2_V2
}
