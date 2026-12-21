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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.config.ConfigValues;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.util.function.BiFunction;
import org.jspecify.annotations.Nullable;

/**
 * Compression levels for new chunks: {@code storage.revlog.zlib.level} (0 to 9, default 6) and
 * {@code storage.revlog.zstd.level} (0 to 22, default 3).
 *
 * @param zlib zlib level
 * @param zstd zstd level
 * @apiNote The level is only a choice of the writer and does not affect the stored format, so readers are unaffected. As
 *     observed in Mercurial 7.2, an out-of-range value is rejected on write ({@code invalid value for
 *     `storage.revlog.zlib.level` config: 10}), a non-integer is rejected as not a valid integer, and both keys are checked
 *     whichever compression is used. Here both failures are {@link HgErrorKind#CONFIG}. A zstd level of 0 is used as the
 *     default (3).
 */
public record CompressionLevels(int zlib, int zstd) {
    /** Default zlib level. */
    public static final int DEFAULT_ZLIB = 6;
    /** Default zstd level. */
    public static final int DEFAULT_ZSTD = 3;
    /** Both default levels. */
    public static final CompressionLevels DEFAULT = new CompressionLevels(DEFAULT_ZLIB, DEFAULT_ZSTD);

    /**
     * Reads the levels from the configuration.
     *
     * @param get configuration lookup {@code (section, name) -> value or null}
     * @return the levels, with defaults for unset keys
     * @throws RepoFormatException of kind {@link HgErrorKind#CONFIG} if a value is not an integer or is out of range
     */
    public static CompressionLevels read(BiFunction<String, String, @Nullable String> get) throws RepoFormatException {
        int zlib = level(get, "revlog.zlib.level", 0, 9, DEFAULT_ZLIB);
        int zstd = level(get, "revlog.zstd.level", 0, 22, DEFAULT_ZSTD);
        return new CompressionLevels(zlib, zstd == 0 ? DEFAULT_ZSTD : zstd);
    }

    private static int level(BiFunction<String, String, @Nullable String> get, String name, int min, int max, int dflt)
            throws RepoFormatException {
        String raw = get.apply("storage", name);
        if (raw == null) {
            return dflt;
        }
        long v = ConfigValues.parseInt("storage", name, raw);
        if (v < min || v > max) {
            throw new RepoFormatException(HgErrorKind.CONFIG, "invalid value for `storage." + name + "` config: " + v);
        }
        return (int) v;
    }
}
