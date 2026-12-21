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
package io.github.search5.hg4j.spi;

import java.util.List;

/**
 * The <b>set of content filters</b> for commit input. It is given only to {@code CommitCommand.setContentFilters}.
 *
 * <p>The built-in {@code eol} (the rules of {@code .hgeol}) is handled by the library; any other conversion is given as
 * an application {@link ContentFilter} bound to a pattern.
 *
 * @apiNote Immutable and thread safe. Without it (a {@code null} on the command) the received bytes are stored as they
 *     are; merge, archive and queries have no filters.
 * @apiNote If several filters match a file they are applied one after another in the order added. The
 *     {@code [encode]}, {@code [decode]} and {@code [patterns]} sections of the configuration are not read.
 * @apiNote Pattern limits: pattern files ({@code listfile:}, {@code include:} and similar) are read only if they are regular
 * files under the repository, with at most 1 MiB per file, nesting depth 16, 1000 files and 100000 patterns per request. A
 * regular expression may have at most 65536 characters, nesting 256 and 10^8 matching steps. A {@code set:} expression may
 * nest 1000 deep, and {@code grep} reads files over 32 MiB in overlapping 32 MiB windows (a single match longer than 1 MiB may
 * be missed). Exceeding a limit makes the writing command fail with {@code HgLimitException} of kind {@code RESOURCE}.
 * @apiNote A pattern syntax error appears in the writing command's {@code call()} as {@code HgRejectedException} of
 *     kind {@code USAGE}; an exception thrown by a filter appears as kind {@code FILTER}.
 */
public abstract class ContentFilters {

    /** Restricts subclassing to this library. */
    ContentFilters() {}

    /**
     * Returns a builder with no rules.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new BuilderImpl();
    }

    /**
     * Tells whether the built-in line ending conversion is used.
     *
     * @return the setting; default {@code false}
     */
    public abstract boolean builtinEol();

    /**
     * Returns the application's filter rules.
     *
     * @return the rules in the order added
     */
    public abstract List<Rule> rules();

    /**
     * A pattern bound to a filter.
     *
     * @param pattern file path pattern, for example {@code glob:*.sql}
     * @param filter the filter to apply
     */
    public record Rule(String pattern, ContentFilter filter) {}

    /** Builder for {@link ContentFilters}. */
    public interface Builder {
        /**
         * Turns the built-in {@code eol} conversion on or off.
         *
         * @param enabled {@code true} to turn it on
         * @return this builder
         */
        Builder builtinEol(boolean enabled);

        /**
         * Adds a filter for files that match the pattern.
         *
         * @param pattern the file path pattern
         * @param filter the filter
         * @return this builder
         */
        Builder add(String pattern, ContentFilter filter);

        /**
         * Creates the filter set.
         *
         * @return a new immutable value
         */
        ContentFilters build();
    }

    private static final class Impl extends ContentFilters {
        private final boolean eol;
        private final List<Rule> rules;

        Impl(boolean eol, List<Rule> rules) {
            this.eol = eol;
            this.rules = rules;
        }

        @Override
        public boolean builtinEol() {
            return eol;
        }

        @Override
        public List<Rule> rules() {
            return rules;
        }
    }

    private static final class BuilderImpl implements Builder {
        private boolean eol;
        private final java.util.ArrayList<Rule> rules = new java.util.ArrayList<>();

        @Override
        public Builder builtinEol(boolean enabled) {
            eol = enabled;
            return this;
        }

        @Override
        public Builder add(String pattern, ContentFilter filter) {
            rules.add(new Rule(java.util.Objects.requireNonNull(pattern), java.util.Objects.requireNonNull(filter)));
            return this;
        }

        @Override
        public ContentFilters build() {
            return new Impl(eol, List.copyOf(rules));
        }
    }
}
