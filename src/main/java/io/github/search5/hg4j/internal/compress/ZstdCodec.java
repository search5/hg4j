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
package io.github.search5.hg4j.internal.compress;

import java.io.IOException;
import java.io.InputStream;

/**
 * The single entry point for zstd compression and decompression. Other code does not call a zstd library directly but uses only
 * this interface; to change the implementation, change {@link #DEFAULT} only.
 *
 * @apiNote An implementation must be able to decompress a stream even when the frame does not record the content length.
 */
public interface ZstdCodec {
    /** The implementation in use (zstd-jni). */
    ZstdCodec DEFAULT = new ZstdJniCodec();

    /**
     * Opens a decompressing view of a compressed stream.
     *
     * @param in the compressed input
     * @param maxWindowLog the largest accepted window size, as a power of two; a frame above it is refused while reading
     * @return the decompressed input
     * @throws IOException if the stream cannot be created; corruption is reported as an {@link IOException} while reading
     */
    InputStream decompress(InputStream in, int maxWindowLog) throws IOException;

    /**
     * Decompresses a small frame in one step, without a stream. This avoids the cost of creating a stream hundreds of thousands
     * of times when revlog chunks are unpacked.
     *
     * @param frame one complete frame
     * @param maxSize the largest content length that is accepted
     * @return the content; {@code null} when the header records no length, the length exceeds {@code maxSize}, the frame cannot
     *     be decoded this way, or the frame is corrupt (the caller then uses {@link #decompress}, which reports the error)
     */
    default byte @org.jspecify.annotations.Nullable [] decompressSmall(byte[] frame, int maxSize) {
        return null;
    }

    /**
     * Compresses the content into one frame.
     *
     * @param content the bytes to compress
     * @param level the zstd compression level
     * @return the frame; for content of up to 1,000,000 bytes the frame header records the content length, for longer content it
     *     does not
     * @throws java.io.UncheckedIOException if the native library cannot be loaded
     */
    byte[] compress(byte[] content, int level);

    /**
     * Opens a streaming compressor.
     *
     * @param out the destination
     * @param level the zstd compression level
     * @return the compressing stream; closing it ends the frame but does not close {@code out}. The frame header does not record
     *     the content length (the form that {@link #compress} also produces from 1,000,001 bytes on).
     * @throws IOException if the stream cannot be created, for example when the native library cannot be loaded
     */
    java.io.OutputStream compressStream(java.io.OutputStream out, int level) throws IOException;
}
