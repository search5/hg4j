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
package io.github.search5.hg4j.internal.write;

import io.github.search5.hg4j.internal.common.Chunks;

/**
 * Builds a new revlog chunk. Short content is not compressed: below 44 bytes for zlib and below 50 bytes for zstd it is stored as
 * a literal.
 */
final class ChunkMaker {
    private static final int ZLIB_MIN = 44;
    private static final int ZSTD_MIN = 50;

    private ChunkMaker() {}

    /** Compresses the content into a chunk with the given method and levels; empty content stays empty. */
    static byte[] make(Chunks.Method method, CompressionLevels levels, byte[] content) {
        if (content.length == 0) {
            return content;
        }
        int min = method == Chunks.Method.ZLIB ? ZLIB_MIN : ZSTD_MIN;
        if (content.length < min) {
            return literal(content);
        }
        return Chunks.make(method, content, method == Chunks.Method.ZLIB ? levels.zlib() : levels.zstd());
    }

    /** Builds an uncompressed chunk: content that starts with NUL is kept as is, anything else gets a {@code u} prefix. */
    static byte[] literal(byte[] content) {
        if (content.length == 0 || content[0] == 0) {
            return content;
        }
        byte[] lit = new byte[content.length + 1];
        lit[0] = 'u';
        System.arraycopy(content, 0, lit, 1, content.length);
        return lit;
    }
}
