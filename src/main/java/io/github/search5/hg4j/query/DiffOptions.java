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

/**
 * Input options of a diff. These are the only options: the {@code [diff]} section of hgrc, environment variables
 * and the locale do not affect the result.
 *
 * <p>Not available: {@code -p}, {@code --noprefix}, {@code --reverse} (swap A and B), {@code --root},
 * {@code -I/-X} (use a path filter instead), and {@code -S}.
 *
 * @apiNote Immutable. A negative number of context lines can still be built, but the diff command's
 *     {@code call()} then rejects it with {@code HgRejectedException} of kind {@code USAGE}.
 */
public abstract class DiffOptions {

    /** Restricts subclassing to this library. */
    DiffOptions() {}

    /**
     * Returns options with every value at its default (3 context lines, git off).
     *
     * @return the default options
     */
    public static DiffOptions defaults() {
        return new DiffOptionsImpl(new DiffOptionsImpl.BuilderImpl());
    }

    /**
     * Returns a builder initialised with the defaults.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new DiffOptionsImpl.BuilderImpl();
    }

    /**
     * Returns the number of context lines ({@code -U}).
     *
     * @return the number; default 3
     */
    public abstract int contextLines();

    /**
     * Tells whether git format ({@code --git}) is on. When on, a rename or copy is one entry, files with only a
     * mode change and the addition or deletion of empty files also become entries, and headers have no date.
     *
     * @return {@code true} if on; default {@code false}
     */
    public abstract boolean git();

    /**
     * Tells whether dates are left out of headers ({@code --nodates}); it has no effect in git format.
     *
     * @return {@code true} if on; default {@code false}
     */
    public abstract boolean noDates();

    /**
     * Tells whether every file is treated as text ({@code -a}): no binary detection is done, and lines with NUL
     * also become hunks.
     *
     * @return {@code true} if on; default {@code false}
     */
    public abstract boolean allText();

    /**
     * Tells whether all whitespace is ignored ({@code -w}): lines are compared with spaces, tabs and
     * {@code \r} removed.
     *
     * @return {@code true} if on; default {@code false}
     */
    public abstract boolean ignoreAllSpace();

    /**
     * Tells whether changes in the amount of whitespace are ignored ({@code -b}): runs of whitespace count as
     * one, and trailing whitespace counts as none.
     *
     * @return {@code true} if on; default {@code false}
     */
    public abstract boolean ignoreSpaceChange();

    /**
     * Tells whether blank lines are ignored ({@code -B}): a changed region whose two sides are both blank lines
     * is dropped.
     *
     * @return {@code true} if on; default {@code false}
     */
    public abstract boolean ignoreBlankLines();

    /**
     * Tells whether whitespace at the end of a line is ignored ({@code -Z}).
     *
     * @return {@code true} if on; default {@code false}
     */
    public abstract boolean ignoreSpaceAtEol();

    /**
     * Builder for {@link DiffOptions}. The four whitespace options can be combined.
     */
    public interface Builder {
        /**
         * Sets the value returned by {@link DiffOptions#contextLines()}.
         *
         * @param v the new value
         * @return this builder
         */
        Builder contextLines(int v);
        /**
         * Sets the value returned by {@link DiffOptions#git()}.
         *
         * @param v the new value
         * @return this builder
         */
        Builder git(boolean v);
        /**
         * Sets the value returned by {@link DiffOptions#noDates()}.
         *
         * @param v the new value
         * @return this builder
         */
        Builder noDates(boolean v);
        /**
         * Sets the value returned by {@link DiffOptions#allText()}.
         *
         * @param v the new value
         * @return this builder
         */
        Builder allText(boolean v);
        /**
         * Sets the value returned by {@link DiffOptions#ignoreAllSpace()}.
         *
         * @param v the new value
         * @return this builder
         */
        Builder ignoreAllSpace(boolean v);
        /**
         * Sets the value returned by {@link DiffOptions#ignoreSpaceChange()}.
         *
         * @param v the new value
         * @return this builder
         */
        Builder ignoreSpaceChange(boolean v);
        /**
         * Sets the value returned by {@link DiffOptions#ignoreBlankLines()}.
         *
         * @param v the new value
         * @return this builder
         */
        Builder ignoreBlankLines(boolean v);
        /**
         * Sets the value returned by {@link DiffOptions#ignoreSpaceAtEol()}.
         *
         * @param v the new value
         * @return this builder
         */
        Builder ignoreSpaceAtEol(boolean v);
        /**
         * Creates the options.
         *
         * @return a new immutable value
         */
        DiffOptions build();
    }
}
