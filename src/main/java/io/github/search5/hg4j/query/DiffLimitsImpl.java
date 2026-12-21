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

/** Immutable implementation of {@link DiffLimits}. Defaults: 32 MiB per side, 1.25 million lines per side, 8 MiB per line, none for the rest. */
final class DiffLimitsImpl extends DiffLimits {
    private final @Nullable Long sideMaxBytes;
    private final @Nullable Long sideMaxLines;
    private final @Nullable Long lineMaxBytes;
    private final @Nullable Long resultMaxBytes;
    private final @Nullable Long resultMaxLines;
    private final @Nullable Long requestTotalMaxBytes;
    private final @Nullable Long requestTotalMaxLines;
    private final @Nullable Long fileCountMax;

    DiffLimitsImpl(BuilderImpl b) {
        this.sideMaxBytes = b.sideMaxBytes;
        this.sideMaxLines = b.sideMaxLines;
        this.lineMaxBytes = b.lineMaxBytes;
        this.resultMaxBytes = b.resultMaxBytes;
        this.resultMaxLines = b.resultMaxLines;
        this.requestTotalMaxBytes = b.requestTotalMaxBytes;
        this.requestTotalMaxLines = b.requestTotalMaxLines;
        this.fileCountMax = b.fileCountMax;
    }

    @Override
    public @Nullable Long sideMaxBytes() {
        return sideMaxBytes;
    }

    @Override
    public @Nullable Long sideMaxLines() {
        return sideMaxLines;
    }

    @Override
    public @Nullable Long lineMaxBytes() {
        return lineMaxBytes;
    }

    @Override
    public @Nullable Long resultMaxBytes() {
        return resultMaxBytes;
    }

    @Override
    public @Nullable Long resultMaxLines() {
        return resultMaxLines;
    }

    @Override
    public @Nullable Long requestTotalMaxBytes() {
        return requestTotalMaxBytes;
    }

    @Override
    public @Nullable Long requestTotalMaxLines() {
        return requestTotalMaxLines;
    }

    @Override
    public @Nullable Long fileCountMax() {
        return fileCountMax;
    }

    static final class BuilderImpl implements Builder {
        @Nullable Long sideMaxBytes = 32L << 20;
        @Nullable Long sideMaxLines = 1_250_000L;
        @Nullable Long lineMaxBytes = 8L << 20;
        @Nullable Long resultMaxBytes = null;
        @Nullable Long resultMaxLines = null;
        @Nullable Long requestTotalMaxBytes = null;
        @Nullable Long requestTotalMaxLines = null;
        @Nullable Long fileCountMax = null;

        @Override
        public Builder sideMaxBytes(@Nullable Long v) {
            this.sideMaxBytes = v;
            return this;
        }

        @Override
        public Builder sideMaxLines(@Nullable Long v) {
            this.sideMaxLines = v;
            return this;
        }

        @Override
        public Builder lineMaxBytes(@Nullable Long v) {
            this.lineMaxBytes = v;
            return this;
        }

        @Override
        public Builder resultMaxBytes(@Nullable Long v) {
            this.resultMaxBytes = v;
            return this;
        }

        @Override
        public Builder resultMaxLines(@Nullable Long v) {
            this.resultMaxLines = v;
            return this;
        }

        @Override
        public Builder requestTotalMaxBytes(@Nullable Long v) {
            this.requestTotalMaxBytes = v;
            return this;
        }

        @Override
        public Builder requestTotalMaxLines(@Nullable Long v) {
            this.requestTotalMaxLines = v;
            return this;
        }

        @Override
        public Builder fileCountMax(@Nullable Long v) {
            this.fileCountMax = v;
            return this;
        }

        @Override
        public DiffLimits build() {
            positive("sideMaxBytes", sideMaxBytes);
            positive("sideMaxLines", sideMaxLines);
            positive("lineMaxBytes", lineMaxBytes);
            positive("resultMaxBytes", resultMaxBytes);
            positive("resultMaxLines", resultMaxLines);
            positive("requestTotalMaxBytes", requestTotalMaxBytes);
            positive("requestTotalMaxLines", requestTotalMaxLines);
            positive("fileCountMax", fileCountMax);
            return new DiffLimitsImpl(this);
        }

        private static void positive(String name, @Nullable Long v) {
            if (v != null && v <= 0) {
                throw new IllegalArgumentException(name + " must be positive: " + v);
            }
        }
    }
}
