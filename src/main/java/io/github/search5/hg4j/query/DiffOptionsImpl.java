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

/** Immutable implementation of {@link DiffOptions}. Default: 3 context lines, everything else off. */
final class DiffOptionsImpl extends DiffOptions {
    private final int contextLines;
    private final boolean git;
    private final boolean noDates;
    private final boolean allText;
    private final boolean ignoreAllSpace;
    private final boolean ignoreSpaceChange;
    private final boolean ignoreBlankLines;
    private final boolean ignoreSpaceAtEol;

    DiffOptionsImpl(BuilderImpl b) {
        this.contextLines = b.contextLines;
        this.git = b.git;
        this.noDates = b.noDates;
        this.allText = b.allText;
        this.ignoreAllSpace = b.ignoreAllSpace;
        this.ignoreSpaceChange = b.ignoreSpaceChange;
        this.ignoreBlankLines = b.ignoreBlankLines;
        this.ignoreSpaceAtEol = b.ignoreSpaceAtEol;
    }

    @Override
    public int contextLines() {
        return contextLines;
    }

    @Override
    public boolean git() {
        return git;
    }

    @Override
    public boolean noDates() {
        return noDates;
    }

    @Override
    public boolean allText() {
        return allText;
    }

    @Override
    public boolean ignoreAllSpace() {
        return ignoreAllSpace;
    }

    @Override
    public boolean ignoreSpaceChange() {
        return ignoreSpaceChange;
    }

    @Override
    public boolean ignoreBlankLines() {
        return ignoreBlankLines;
    }

    @Override
    public boolean ignoreSpaceAtEol() {
        return ignoreSpaceAtEol;
    }

    static final class BuilderImpl implements Builder {
        int contextLines = 3;
        boolean git;
        boolean noDates;
        boolean allText;
        boolean ignoreAllSpace;
        boolean ignoreSpaceChange;
        boolean ignoreBlankLines;
        boolean ignoreSpaceAtEol;

        @Override
        public Builder contextLines(int v) {
            this.contextLines = v;
            return this;
        }

        @Override
        public Builder git(boolean v) {
            this.git = v;
            return this;
        }

        @Override
        public Builder noDates(boolean v) {
            this.noDates = v;
            return this;
        }

        @Override
        public Builder allText(boolean v) {
            this.allText = v;
            return this;
        }

        @Override
        public Builder ignoreAllSpace(boolean v) {
            this.ignoreAllSpace = v;
            return this;
        }

        @Override
        public Builder ignoreSpaceChange(boolean v) {
            this.ignoreSpaceChange = v;
            return this;
        }

        @Override
        public Builder ignoreBlankLines(boolean v) {
            this.ignoreBlankLines = v;
            return this;
        }

        @Override
        public Builder ignoreSpaceAtEol(boolean v) {
            this.ignoreSpaceAtEol = v;
            return this;
        }

        @Override
        public DiffOptions build() {
            return new DiffOptionsImpl(this);
        }
    }
}
