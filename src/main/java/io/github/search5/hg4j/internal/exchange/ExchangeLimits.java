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
package io.github.search5.hg4j.internal.exchange;

import io.github.search5.hg4j.HgLimits;

/**
 * Limits on length fields and totals while reading an exchange stream.
 *
 * <p>The defaults are fixed numbers; the application changes them through {@link HgLimits} ({@link #of}, {@link #forPush}).
 *
 * @param maxPartHeader maximum length of a part header (default 512 KiB)
 * @param maxStreamParams maximum length of the stream parameter text (default 64 KiB)
 * @param maxNameChunk maximum length of a file-name chunk in a changegroup (default 64 KiB)
 * @param maxMemoryTotal maximum total payload of parts collected in memory (default 64 MiB)
 * @param maxZstdWindowLog base-2 logarithm of the maximum zstd window size (default 27, which is 128 MiB)
 * @param maxMemoryPart maximum payload of one part collected in memory (default 16 MiB)
 * @param maxParts maximum number of parts in one bundle (default 100,000)
 * @param maxInflated maximum inflated body size; used only when receiving a push; unlimited ({@link Long#MAX_VALUE}) by default
 * @param maxRevision maximum size of one revision; used only when receiving a push; unlimited ({@link Long#MAX_VALUE}) by default
 */
public record ExchangeLimits(int maxPartHeader, int maxStreamParams, int maxNameChunk, long maxMemoryTotal,
        int maxZstdWindowLog, long maxMemoryPart, int maxParts, long maxInflated, long maxRevision) {
    /** Returns the default limits (for internal reads that have no application limits). */
    public static ExchangeLimits defaults() {
        return new ExchangeLimits(512 * 1024, 64 * 1024, 64 * 1024, 64L << 20, 27);
    }

    /** Sets the first five limits and uses defaults for the rest (no inflated-size or revision-size limit). */
    public ExchangeLimits(int maxPartHeader, int maxStreamParams, int maxNameChunk, long maxMemoryTotal, int maxZstdWindowLog) {
        this(maxPartHeader, maxStreamParams, maxNameChunk, maxMemoryTotal, maxZstdWindowLog, 16L << 20, 100_000, Long.MAX_VALUE,
                Long.MAX_VALUE);
    }

    /**
     * Builds read limits from the application limits.
     *
     * @param l the application limits
     * @return limits for the length fields and totals shared by pulling and receiving a push; the inflated-size and
     *     revision-size limits stay unlimited
     */
    public static ExchangeLimits of(HgLimits l) {
        return new ExchangeLimits(clamp(l.partHeaderMaxBytes()), clamp(l.streamParamMaxBytes()), clamp(l.fileNameChunkMaxBytes()),
                l.memoryPartsTotalMaxBytes(), 27, l.memoryPartMaxBytes(), l.partCountMax(), Long.MAX_VALUE, Long.MAX_VALUE);
    }

    private static int clamp(long v) {
        return (int) Math.min(v, Integer.MAX_VALUE);
    }

    /**
     * Builds read limits for receiving a push.
     *
     * @param l the application limits
     * @return the result of {@link #of} plus the optional inflated-size and per-revision size limits
     */
    public static ExchangeLimits forPush(HgLimits l) {
        ExchangeLimits r = of(l);
        Long inflated = l.inflatedMaxBytes();
        Long revision = l.revisionMaxBytes();
        return new ExchangeLimits(r.maxPartHeader, r.maxStreamParams, r.maxNameChunk, r.maxMemoryTotal, r.maxZstdWindowLog,
                r.maxMemoryPart, r.maxParts, inflated == null ? Long.MAX_VALUE : inflated,
                revision == null ? Long.MAX_VALUE : revision);
    }
}
