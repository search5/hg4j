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

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdCompressCtx;
import com.github.luben.zstd.ZstdInputStream;
import com.github.luben.zstd.ZstdOutputStream;
import java.io.IOException;
import java.io.FilterOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * The {@link ZstdCodec} implemented with zstd-jni. Nothing outside this package refers to zstd-jni.
 *
 * @implNote Compression and decompression contexts hold native memory that is released only by closing, so they are not tied to
 *     threads. They are borrowed from small bounded pools and returned afterwards; contexts beyond the pool size are closed.
 *     A native library that cannot be unpacked (full or unwritable temporary directory, unsupported platform) surfaces as a
 *     {@link LinkageError}, which is converted to an {@link IOException} so that it never escapes as an {@code Error}.
 */
final class ZstdJniCodec implements ZstdCodec {
    /** Contents up to this length get their length recorded in the frame header; longer ones are written as a stream frame without it. */
    private static final int CONTENT_SIZE_MAX = 1_000_000;

    /** Number of contexts kept in each pool: at least 4, or the number of processors if larger. */
    private static final int KEPT = Math.max(4, Runtime.getRuntime().availableProcessors());
    private static final java.util.concurrent.BlockingQueue<ZstdCompressCtx> COMPRESSORS =
            new java.util.concurrent.ArrayBlockingQueue<>(KEPT);
    private static final java.util.concurrent.BlockingQueue<com.github.luben.zstd.ZstdDecompressCtx> DECOMPRESSORS =
            new java.util.concurrent.ArrayBlockingQueue<>(KEPT);

    @Override
    public InputStream decompress(InputStream in, int maxWindowLog) throws IOException {
        try {
            return new ZstdInputStream(in).setLongMax(maxWindowLog);
        } catch (RuntimeException e) {
            throw new IOException("zstd decompression failed", e);
        } catch (LinkageError e) {
            throw unavailable(e);
        }
    }

    @Override
    public byte @org.jspecify.annotations.Nullable [] decompressSmall(byte[] frame, int maxSize) {
        try {
            long size = Zstd.getFrameContentSize(frame);
            if (size <= 0 || size > maxSize) {
                return null;
            }
            com.github.luben.zstd.ZstdDecompressCtx ctx = DECOMPRESSORS.poll();
            if (ctx == null) {
                ctx = new com.github.luben.zstd.ZstdDecompressCtx();
            }
            try {
                byte[] out = ctx.decompress(frame, (int) size);
                return out.length == size ? out : null;
            } finally {
                if (!DECOMPRESSORS.offer(ctx)) {
                    ctx.close();
                }
            }
        } catch (RuntimeException | LinkageError e) {
            return null; // a library that cannot be loaded also gives null here: the caller then decodes through the stream path, which reports an IOException
        }
    }

    /** Converts a native library load failure to an {@link IOException}. The first failure is an {@code ExceptionInInitializerError}, later ones a {@code NoClassDefFoundError}. */
    private static IOException unavailable(LinkageError e) {
        return new IOException("the zstd native library could not be loaded", e);
    }

    @Override
    public byte[] compress(byte[] content, int level) {
        try {
            return compressChecked(content, level);
        } catch (LinkageError e) {
            throw new java.io.UncheckedIOException(unavailable(e));
        }
    }

    private static byte[] compressChecked(byte[] content, int level) {
        if (content.length <= CONTENT_SIZE_MAX) {
            // reuse the context: creating and destroying one per call would dominate the time when compressing small texts hundreds of thousands of times
            ZstdCompressCtx ctx = COMPRESSORS.poll();
            if (ctx == null) {
                ctx = new ZstdCompressCtx();
            }
            try {
                ctx.setLevel(level);
                return ctx.compress(content);
            } finally {
                if (!COMPRESSORS.offer(ctx)) {
                    ctx.close();
                }
            }
        }
        // from 1,000,001 bytes on the frame is a stream frame without the content length in its header
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(content.length / 2 + 64);
        try (ZstdOutputStream z = new ZstdOutputStream(out, level)) {
            z.write(content);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    @Override
    public OutputStream compressStream(OutputStream out, int level) throws IOException {
        // wrapped so that closing does not close out
        OutputStream shield = new FilterOutputStream(out) {
            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                out.write(b, off, len);
            }

            @Override
            public void close() throws IOException {
                out.flush();
            }
        };
        try {
            return new ZstdOutputStream(shield, level);
        } catch (LinkageError e) {
            throw unavailable(e);
        }
    }
}
