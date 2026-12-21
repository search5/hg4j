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
package io.github.search5.hg4j.query;

import org.jspecify.annotations.Nullable;

/**
 * Size limits of a diff. Immutable.
 *
 * <p>When a limit is exceeded, it is not an error: the entry of that file becomes {@link DiffBody.TooLarge} and
 * the diff continues. An application can raise or remove limits (an accessor returning {@code null} means no
 * limit).
 *
 * @apiNote Even with limits raised or removed, a file whose comparison runs the heap out is not an error: that file becomes
 *     {@link DiffBody.TooLarge} with limit {@link DiffLimitKind#HEAP} (and {@code limitValue} 0) and the diff continues. Sides
 *     are measured by streaming, so a side that exceeds {@link #sideMaxBytes()}, {@link #sideMaxLines()} or
 *     {@link #lineMaxBytes()} is not put on the heap. (The figure of 256 MiB per side within a 2 GB bound is a measured
 *     target that no code enforces.)
 * @apiNote Defaults: 32 MiB per side, 1.25 million lines per side, 8 MiB per line, and no limit for the rest.
 */
public abstract class DiffLimits {

    /** Restricts subclassing to this library. */
    DiffLimits() {}

    /**
     * Returns the default limits.
     *
     * @return limits with the defaults documented on this class
     */
    public static DiffLimits defaults() {
        return new DiffLimitsImpl(new DiffLimitsImpl.BuilderImpl());
    }

    /**
     * Returns a builder initialised with the defaults.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new DiffLimitsImpl.BuilderImpl();
    }

    /**
     * Returns the limit for the size of one side of a file.
     *
     * @return bytes; default 32 MiB; {@code null} means no limit
     */
    public abstract @Nullable Long sideMaxBytes();

    /**
     * Returns the limit for the number of lines of one side of a file.
     *
     * @return lines; default 1,250,000; {@code null} means no limit
     */
    public abstract @Nullable Long sideMaxLines();

    /**
     * Returns the limit for the length of one line.
     *
     * @return bytes; default 8 MiB; {@code null} means no limit
     */
    public abstract @Nullable Long lineMaxBytes();

    /**
     * Returns the limit for the result size of one file (the sum of the hunk line contents).
     *
     * @return bytes; default {@code null} (no limit)
     */
    public abstract @Nullable Long resultMaxBytes();

    /**
     * Returns the limit for the number of result lines of one file.
     *
     * @return lines; default {@code null} (no limit)
     */
    public abstract @Nullable Long resultMaxLines();

    /**
     * Returns the limit for the total result size of the whole request. Files after it is exceeded become
     * {@link DiffBody.Skipped}.
     *
     * @return bytes; default {@code null} (no limit)
     */
    public abstract @Nullable Long requestTotalMaxBytes();

    /**
     * Returns the limit for the total number of result lines of the whole request.
     *
     * @return lines; default {@code null} (no limit)
     */
    public abstract @Nullable Long requestTotalMaxLines();

    /**
     * Returns the limit for the number of files. When exceeded, no more entries are produced and the end of the
     * stream is marked as truncated ({@code DiffSummary.truncated}).
     *
     * @return the number of files; default {@code null} (no limit)
     */
    public abstract @Nullable Long fileCountMax();

    /**
     * Builder for {@link DiffLimits}. A {@code null} value means no limit.
     *
     * @apiNote {@code build()} throws {@link IllegalArgumentException} when a value that is not {@code null} is
     *     zero or negative; the message names the field.
     */
    public interface Builder {
        /**
         * Sets the value returned by {@link DiffLimits#sideMaxBytes()}.
         *
         * @param v the limit, or {@code null} for no limit
         * @return this builder
         */
        Builder sideMaxBytes(@Nullable Long v);
        /**
         * Sets the value returned by {@link DiffLimits#sideMaxLines()}.
         *
         * @param v the limit, or {@code null} for no limit
         * @return this builder
         */
        Builder sideMaxLines(@Nullable Long v);
        /**
         * Sets the value returned by {@link DiffLimits#lineMaxBytes()}.
         *
         * @param v the limit, or {@code null} for no limit
         * @return this builder
         */
        Builder lineMaxBytes(@Nullable Long v);
        /**
         * Sets the value returned by {@link DiffLimits#resultMaxBytes()}.
         *
         * @param v the limit, or {@code null} for no limit
         * @return this builder
         */
        Builder resultMaxBytes(@Nullable Long v);
        /**
         * Sets the value returned by {@link DiffLimits#resultMaxLines()}.
         *
         * @param v the limit, or {@code null} for no limit
         * @return this builder
         */
        Builder resultMaxLines(@Nullable Long v);
        /**
         * Sets the value returned by {@link DiffLimits#requestTotalMaxBytes()}.
         *
         * @param v the limit, or {@code null} for no limit
         * @return this builder
         */
        Builder requestTotalMaxBytes(@Nullable Long v);
        /**
         * Sets the value returned by {@link DiffLimits#requestTotalMaxLines()}.
         *
         * @param v the limit, or {@code null} for no limit
         * @return this builder
         */
        Builder requestTotalMaxLines(@Nullable Long v);
        /**
         * Sets the value returned by {@link DiffLimits#fileCountMax()}.
         *
         * @param v the limit, or {@code null} for no limit
         * @return this builder
         */
        Builder fileCountMax(@Nullable Long v);
        /**
         * Creates the limits.
         *
         * @return a new immutable value
         */
        DiffLimits build();
    }
}
