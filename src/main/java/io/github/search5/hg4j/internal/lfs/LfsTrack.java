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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.config.ConfigSet;
import io.github.search5.hg4j.internal.config.ConfigText;
import io.github.search5.hg4j.internal.config.ConfigValues;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Decides whether a new file revision is stored as LFS. Used only by operations that create new revisions (commit, merge,
 * squash, graft). Immutable.
 *
 * <p>When the tree being committed contains a {@code .hglfs} file, only its rules apply. Otherwise the rule is
 * {@code lfs.track} (default {@code none()}) combined with {@code lfs.threshold}.
 *
 * @apiNote A configuration error is a {@link RepoFormatException} of kind {@link HgErrorKind#CONFIG}; the commit must fail.
 */
public final class LfsTrack {
    /** One {@code [track]} entry of {@code .hglfs}: the first rule whose pattern matches decides, using its condition. */
    private record Rule(TrackExpression.Condition pattern, TrackExpression.Condition condition) {}


    private final @Nullable List<Rule> hglfsRules;
    private final TrackExpression.@Nullable Condition track;
    private final long threshold;

    private LfsTrack(@Nullable List<Rule> hglfsRules, TrackExpression.@Nullable Condition track, long threshold) {
        this.hglfsRules = hglfsRules;
        this.track = track;
        this.threshold = threshold;
    }

    /**
     * Builds the rule.
     *
     * @param hglfs content of the {@code .hglfs} file in the tree being created, or {@code null} if absent (an empty file means
     *     nothing is LFS)
     * @param track value of {@code lfs.track}, or {@code null} for {@code none()}
     * @param threshold text of {@code lfs.threshold} (a byte size such as {@code 10MB}), or {@code null}
     * @return the compiled rule
     * @throws RepoFormatException of kind {@link HgErrorKind#CONFIG} if an expression or the threshold is invalid
     */
    public static LfsTrack compile(byte @Nullable [] hglfs, @Nullable String track, @Nullable String threshold)
            throws RepoFormatException {
        if (hglfs != null) {
            return new LfsTrack(parseHglfs(new String(hglfs, StandardCharsets.ISO_8859_1)), null, -1);
        }
        String expr = track == null ? "none()" : latin1(track);
        TrackExpression.Condition c = TrackExpression.compile("lfs.track", expr);
        long thr = threshold == null ? -1 : parseThreshold(threshold);
        if (thr < 0 && threshold != null) {
            // observed in Mercurial: a negative threshold is an expression error and fails the commit
            throw new RepoFormatException(HgErrorKind.CONFIG, "lfs.threshold is not a byte quantity ('" + threshold + "')");
        }
        if (thr == 0) {
            thr = -1; // 0 means no threshold: no file becomes LFS by size
        }
        return new LfsTrack(null, c, thr);
    }

    private static final Pattern HUGE = Pattern.compile("\\+?[0-9]+(?:\\.[0-9]*)?\\s*(kb|mb|gb|k|m|g|b)?", Pattern.CASE_INSENSITIVE);

    /**
     * Parses a byte-size text. Mercurial accepts numbers beyond 64 bits (a threshold no file can exceed, so nothing becomes
     * LFS); a well-formed positive number that overflows 64 bits is therefore treated as {@code Long.MAX_VALUE}.
     */
    private static long parseThreshold(String threshold) throws RepoFormatException {
        try {
            return ConfigValues.parseByteSize("lfs", "threshold", threshold);
        } catch (RepoFormatException e) {
            Matcher m = HUGE.matcher(threshold.strip());
            if (m.matches() && !(m.group(1) == null && threshold.contains("."))) {
                return Long.MAX_VALUE;
            }
            throw e;
        }
    }

    /**
     * Tells whether a file revision is stored as LFS.
     *
     * @param path repository path of the file, as bytes
     * @param size content length in bytes, without the filelog metadata header
     * @return {@code true} if the file is to be stored as LFS
     * @apiNote With {@code .hglfs}, the first rule whose pattern matches decides and a file matching no pattern is not LFS.
     *     Without it, a file is LFS when {@code lfs.track} matches or its size exceeds {@code lfs.threshold}.
     */
    public boolean isLfs(byte[] path, long size) {
        if (hglfsRules != null) {
            for (Rule r : hglfsRules) {
                if (r.pattern().test(path, size)) {
                    return r.condition().test(path, size);
                }
            }
            return false;
        }
        return track.test(path, size) || threshold >= 0 && size > threshold;
    }

    private static String latin1(String text) {
        return new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
    }

    /**
     * Reads the {@code [track]} section of {@code .hglfs}.
     *
     * @implNote The syntax is that of a configuration file; other sections and entries before the first section only have to
     *     be well formed. An entry written again moves to the position of its last write (observed in Mercurial), and the
     *     first matching pattern from the top decides.
     */
    private static List<Rule> parseHglfs(String text) throws RepoFormatException {
        String body = text.startsWith(BOM) ? text.substring(BOM.length()) : text;
        ConfigSet config = ConfigText.parse(body, ".hglfs");
        List<Rule> rules = new ArrayList<>();
        for (String shape : config.names("track")) {
            rules.add(new Rule(TrackExpression.compile(".hglfs", shape), TrackExpression.compile(".hglfs", java.util.Objects.requireNonNull(config.get("track", shape)))));
        }
        return rules;
    }

    /** The UTF-8 byte order mark as ISO-8859-1 text. */
    private static final String BOM = "\u00ef\u00bb\u00bf";
}
