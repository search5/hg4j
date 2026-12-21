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
package io.github.search5.hg4j.internal.lfs;

import io.github.search5.hg4j.internal.common.FileMatcher;
import io.github.search5.hg4j.internal.common.FilePatterns;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Decides whether a file newly added to a largefiles repository is a large file: it is large when it matches one of the
 * {@code largefiles.patterns} or when its size is at least {@code largefiles.minsize} MiB. Immutable.
 *
 * @apiNote A pattern without a kind prefix is a glob anchored at the repository root.
 */
public final class LargefileRules {
    private final List<FileMatcher> patterns;
    /** Size threshold in MiB (may be fractional). A value of 0 or NaN never makes a file large by size (Mercurial treats 0 as "no threshold"). */
    private final double minMiB;

    private LargefileRules(List<FileMatcher> patterns, double minMiB) {
        this.patterns = patterns;
        this.minMiB = minMiB;
    }

    /**
     * Creates the rules.
     *
     * @param patterns one entry per line of {@code largefiles.patterns}
     * @param minSizeMiB value of {@code largefiles.minsize} in MiB (default 10 in Mercurial); 0 disables the size rule
     * @return the rules
     */
    public static LargefileRules of(List<String> patterns, long minSizeMiB) {
        return of(patterns, (double) minSizeMiB);
    }

    /**
     * Same as {@link #of(List, long)} with a fractional size threshold.
     *
     * @param patterns one entry per line of {@code largefiles.patterns}
     * @param minSizeMiB value of {@code largefiles.minsize} in MiB, possibly fractional
     * @return the rules
     */
    public static LargefileRules of(List<String> patterns, double minSizeMiB) {
        List<FileMatcher> ms = new ArrayList<>();
        for (String p : patterns) {
            ms.add(FilePatterns.configPattern(p));
        }
        return new LargefileRules(List.copyOf(ms), minSizeMiB);
    }

    private static final Pattern DECIMAL = Pattern.compile("[0-9]+(?:\\.[0-9]+)?|\\.[0-9]+");

    /**
     * Parses one {@code largefiles.minsize} value: a non-negative decimal number; surrounding whitespace is stripped and an
     * empty value means no threshold (0). A sign, underscore, exponent, {@code inf} or {@code nan} is invalid.
     *
     * @implNote Mercurial 7.2 reads the value as a Python float and so also accepts these forms (observed: a
     *     negative value makes every file large, {@code inf} and {@code nan} make none large). They are not followed on purpose
     *     (kept on purpose): they are side effects of the Python number syntax, not a designed feature.
     *
     * @param raw configured text
     * @return the size in MiB
     * @throws IllegalArgumentException if the text is not of the accepted form
     */
    public static double parseMinSize(String raw) {
        String t = raw.strip();
        if (t.isEmpty()) {
            return 0;
        }
        if (!DECIMAL.matcher(t).matches()) {
            throw new IllegalArgumentException("largefiles: size must be number (not " + raw + ")");
        }
        return Double.parseDouble(t);
    }

    /**
     * Tells whether a new file is large.
     *
     * @param path repository path of the file
     * @param size content length in bytes
     * @return {@code true} if the size reaches the threshold or the path matches a pattern
     */
    public boolean isLarge(byte[] path, long size) {
        if (minMiB != 0 && size >= minMiB * (1 << 20)) {
            return true;
        }
        for (FileMatcher m : patterns) {
            if (m.matches(path)) {
                return true;
            }
        }
        return false;
    }
}
