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

import io.github.search5.hg4j.internal.compress.ZstdCodec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Compression and decompression of revlog chunks.
 *
 * <p>The first byte of a chunk selects the method: {@code x} (zlib), {@code 0x28} (zstd frame), {@code u} (the rest is
 * literal), or {@code 0x00} (the whole chunk is literal). An empty chunk is empty content.
 *
 * @implNote Decompression is streamed and stops as soon as the output exceeds {@code maxOutput}, which bounds the damage of
 *     a decompression bomb. Inflaters and deflaters are released on error paths as well. The zstd window is capped at
 *     {@link #MAX_ZSTD_WINDOW_LOG} regardless of configuration.
 */
public final class Chunks {
    /** Largest accepted zstd window size as a base-2 logarithm (128 MiB); frames needing more are rejected whatever the configuration. */
    public static final int MAX_ZSTD_WINDOW_LOG = 27;

    private static final int BUF = 64 * 1024;

    private Chunks() {}

    /** Compression method used when creating chunks. */
    public enum Method {
        /** zlib (deflate) chunks. */
        ZLIB,
        /** zstd frames. */
        ZSTD
    }

    /**
     * Decodes a chunk to its content.
     *
     * @param chunk stored chunk
     * @param maxOutput largest allowed decoded size in bytes
     * @throws IOException for a truncated or corrupt stream, a checksum error, or an unknown first byte
     * @return the content
     * @throws HgInputException with kind {@code RESOURCE} if the decoded size would exceed {@code maxOutput}
     */
    public static byte[] unchunk(byte[] chunk, long maxOutput) throws IOException {
        if (chunk.length == 0) {
            return chunk;
        }
        int first = chunk[0] & 0xff;
        switch (first) {
            case 'u':
                limit(chunk.length - 1L, maxOutput);
                return Arrays.copyOfRange(chunk, 1, chunk.length);
            case 0:
                limit(chunk.length, maxOutput);
                return chunk;
            case 'x':
                return inflate(chunk, maxOutput);
            case 0x28:
                return unzstd(chunk, maxOutput);
            default:
                throw new IOException("unknown compression header");
        }
    }

    private static void limit(long size, long maxOutput) {
        if (size > maxOutput) {
            throw new HgInputException(HgInputException.Kind.RESOURCE, "decompressed size exceeds the expected length");
        }
    }

    private static byte[] inflate(byte[] chunk, long maxOutput) throws IOException {
        Inflater inf = new Inflater();
        try {
            inf.setInput(chunk);
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(chunk.length * 4, 1 << 20));
            byte[] buf = new byte[BUF];
            while (!inf.finished()) {
                int n = inf.inflate(buf);
                if (n == 0 && !inf.finished() && (inf.needsInput() || inf.needsDictionary())) {
                    throw new IOException("truncated zlib stream");
                }
                limit(out.size() + (long) n, maxOutput);
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (DataFormatException e) {
            throw new IOException("corrupt zlib stream", e);
        } finally {
            inf.end();
        }
    }

    private static byte[] unzstd(byte[] chunk, long maxOutput) throws IOException {
        try (InputStream in = ZstdCodec.DEFAULT.decompress(new ByteArrayInputStream(chunk), MAX_ZSTD_WINDOW_LOG)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(chunk.length * 4, 1 << 20));
            byte[] buf = new byte[BUF];
            int n;
            while ((n = in.read(buf)) >= 0) {
                limit(out.size() + (long) n, maxOutput);
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (HgInputException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IOException("corrupt zstd stream", e);
        }
    }

    /**
     * Encodes content as a chunk.
     *
     * @param method compression method
     * @param content bytes to store
     * @param level compression level for {@code method}
     * @return the compressed form if it is smaller than the content; otherwise the content itself if its first byte is
     *     NUL, or the content prefixed with {@code u}. Empty content gives an empty chunk.
     */
    public static byte[] make(Method method, byte[] content, int level) {
        if (content.length == 0) {
            return content;
        }
        byte[] packed = method == Method.ZLIB ? deflate(content, level) : ZstdCodec.DEFAULT.compress(content, level);
        if (packed.length < content.length) {
            return packed;
        }
        if (content[0] == 0) {
            return content;
        }
        byte[] lit = new byte[content.length + 1];
        lit[0] = 'u';
        System.arraycopy(content, 0, lit, 1, content.length);
        return lit;
    }

    /**
     * Tells whether the chunk that {@link #make} would produce is certainly larger than {@code limit} bytes.
     *
     * @param method compression method
     * @param content text to judge
     * @param limit chunk size limit in bytes
     * @return {@code true} only when certain; {@code false} if it may be smaller, or if the content is shorter than 4096
     *     bytes or {@code limit} is at least the content size
     * @implNote Saves compression time for large texts whose result obviously exceeds the limit: the compressor stops as soon
     *     as its output passes the limit. For zlib the output only grows, so the answer is exact. For zstd, a one-shot and a
     *     streamed compression can differ slightly in size, so the limit is widened by a quarter plus 64 bytes and the result
     *     is "larger" only beyond that. Compression levels are 6 for zlib and 3 for zstd.
     */
    public static boolean surelyLarger(Method method, byte[] content, int limit) {
        return surelyLarger(method, content, limit, null);
    }

    /**
     * Remembers the compressed size of the first 4096 bytes of the previous text.
     *
     * <p>Consecutive texts of one revlog often keep the first 4096 bytes and change only the tail (a manifest gains a line or
     * two, a file gets an appended line), so an identical prefix is not compressed again. The same bytes always compress to
     * the same size, so the result is unchanged. Not thread-safe.
     */
    public static final class PrefixMemo {
        private byte @org.jspecify.annotations.Nullable [] prefix;
        private int size;

        private int level = -1;

        int sizeOf(byte[] content, int n, int zstdLevel) {
            byte[] p = prefix;
            if (p != null && level == zstdLevel && p.length == n && Arrays.equals(p, 0, n, content, 0, n)) {
                return size;
            }
            byte[] pre = n == content.length ? content : Arrays.copyOf(content, n);
            size = ZstdCodec.DEFAULT.compress(pre, zstdLevel).length;
            level = zstdLevel;
            prefix = n == content.length ? Arrays.copyOf(content, n) : pre;
            return size;
        }
    }

    /**
     * Same as {@link #surelyLarger(Method, byte[], int)} with a prefix memo.
     *
     * @param method compression method
     * @param content text to judge
     * @param limit chunk size limit in bytes
     * @param memo remembers the compressed size of the prefix across calls; {@code null} for none
     * @return {@code true} only when the chunk is certainly larger than {@code limit}
     */
    public static boolean surelyLarger(Method method, byte[] content, int limit, @org.jspecify.annotations.Nullable PrefixMemo memo) {
        return surelyLarger(method, content, limit, memo, 6, 3);
    }

    /**
     * Same as above with explicit compression levels.
     *
     * @param method compression method
     * @param content text to judge
     * @param limit chunk size limit in bytes
     * @param memo prefix memo, or {@code null}
     * @param zlibLevel zlib level; the judgement is only right if it matches the level used for writing
     * @param zstdLevel zstd level; same remark
     * @return {@code true} only when the chunk is certainly larger than {@code limit}
     */
    public static boolean surelyLarger(Method method, byte[] content, int limit, @org.jspecify.annotations.Nullable PrefixMemo memo,
            int zlibLevel, int zstdLevel) {
        if (content.length < 4096 || limit >= content.length) {
            return false;
        }
        if (method == Method.ZLIB) {
            Deflater d = new Deflater(zlibLevel);
            try {
                d.setInput(content);
                d.finish();
                byte[] buf = new byte[Math.min(BUF, limit + 64)];
                long total = 0;
                while (!d.finished()) {
                    total += d.deflate(buf);
                    if (total > limit) {
                        return true;
                    }
                }
                return false;
            } finally {
                d.end();
            }
        }
        // zstd: compress only a prefix in one shot. A prefix never compresses larger than the whole (modulo the slack above
        // for streamed-vs-one-shot differences), so a prefix over the limit implies the whole is over it. A streaming
        // compressor allocates a large workspace each time, which is too slow to create per revision.
        long cap = limit + limit / 4 + 64L;
        for (int part = 4096; ; part *= 8) {
            int n = Math.min(part, content.length);
            int size = memo != null && part == 4096 ? memo.sizeOf(content, n, zstdLevel)
                    : ZstdCodec.DEFAULT.compress(n == content.length ? content : Arrays.copyOf(content, n), zstdLevel).length;
            if (size > cap) {
                return true;
            }
            if (n == content.length) {
                return false;
            }
        }
    }

    private static byte[] deflate(byte[] content, int level) {
        Deflater d = new Deflater(level);
        try {
            d.setInput(content);
            d.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(content.length / 2 + 16);
            byte[] buf = new byte[BUF];
            while (!d.finished()) {
                out.write(buf, 0, d.deflate(buf));
            }
            return out.toByteArray();
        } finally {
            d.end();
        }
    }
}
