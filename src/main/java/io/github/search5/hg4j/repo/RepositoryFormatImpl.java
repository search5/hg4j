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
package io.github.search5.hg4j.repo;

/** Implementation of {@link RepositoryFormat}: a value holder and its builder, with the table defaults. */
final class RepositoryFormatImpl extends RepositoryFormat {
    private final boolean useStore;
    private final boolean useFncache;
    private final boolean dotencode;
    private final boolean generaldelta;
    private final boolean sparseRevlog;
    private final RevlogCompression compression;
    private final NodemapMode nodemap;
    private final boolean dirstateV2;
    private final boolean dirstateTrackedHint;
    private final boolean shareSafe;
    private final boolean bookmarksInStore;
    private final boolean deltaInfoFlags;
    private final boolean internalPhase;

    private RepositoryFormatImpl(BuilderImpl b) {
        this.useStore = b.useStore;
        this.useFncache = b.useFncache;
        this.dotencode = b.dotencode;
        this.generaldelta = b.generaldelta;
        this.sparseRevlog = b.sparseRevlog;
        this.compression = b.compression;
        this.nodemap = b.nodemap;
        this.dirstateV2 = b.dirstateV2;
        this.dirstateTrackedHint = b.dirstateTrackedHint;
        this.shareSafe = b.shareSafe;
        this.bookmarksInStore = b.bookmarksInStore;
        this.deltaInfoFlags = b.deltaInfoFlags;
        this.internalPhase = b.internalPhase;
    }

    static Builder newBuilder() {
        return new BuilderImpl();
    }

    @Override
    public boolean useStore() {
        return useStore;
    }

    @Override
    public boolean useFncache() {
        return useFncache;
    }

    @Override
    public boolean dotencode() {
        return dotencode;
    }

    @Override
    public boolean generaldelta() {
        return generaldelta;
    }

    @Override
    public boolean sparseRevlog() {
        return sparseRevlog;
    }

    @Override
    public RevlogCompression revlogCompression() {
        return compression;
    }

    @Override
    public NodemapMode nodemap() {
        return nodemap;
    }

    @Override
    public boolean dirstateV2() {
        return dirstateV2;
    }

    @Override
    public boolean dirstateTrackedHint() {
        return dirstateTrackedHint;
    }

    @Override
    public boolean shareSafe() {
        return shareSafe;
    }

    @Override
    public boolean bookmarksInStore() {
        return bookmarksInStore;
    }

    @Override
    public boolean deltaInfoFlags() {
        return deltaInfoFlags;
    }

    @Override
    public boolean internalPhase() {
        return internalPhase;
    }

    private static final class BuilderImpl implements Builder {
        boolean useStore = true;
        boolean useFncache = true;
        boolean dotencode = true;
        boolean generaldelta = true;
        boolean sparseRevlog = true;
        RevlogCompression compression = RevlogCompression.ZSTD;
        NodemapMode nodemap = NodemapMode.OFF;
        boolean dirstateV2;
        boolean dirstateTrackedHint;
        boolean shareSafe = true;
        boolean bookmarksInStore;
        boolean deltaInfoFlags;
        boolean internalPhase;

        @Override
        public Builder useStore(boolean v) {
            useStore = v;
            return this;
        }

        @Override
        public Builder useFncache(boolean v) {
            useFncache = v;
            return this;
        }

        @Override
        public Builder dotencode(boolean v) {
            dotencode = v;
            return this;
        }

        @Override
        public Builder generaldelta(boolean v) {
            generaldelta = v;
            return this;
        }

        @Override
        public Builder sparseRevlog(boolean v) {
            sparseRevlog = v;
            return this;
        }

        @Override
        public Builder revlogCompression(RevlogCompression v) {
            compression = v;
            return this;
        }

        @Override
        public Builder nodemap(NodemapMode v) {
            nodemap = v;
            return this;
        }

        @Override
        public Builder dirstateV2(boolean v) {
            dirstateV2 = v;
            return this;
        }

        @Override
        public Builder dirstateTrackedHint(boolean v) {
            dirstateTrackedHint = v;
            return this;
        }

        @Override
        public Builder shareSafe(boolean v) {
            shareSafe = v;
            return this;
        }

        @Override
        public Builder bookmarksInStore(boolean v) {
            bookmarksInStore = v;
            return this;
        }

        @Override
        public Builder deltaInfoFlags(boolean v) {
            deltaInfoFlags = v;
            return this;
        }

        @Override
        public Builder internalPhase(boolean v) {
            internalPhase = v;
            return this;
        }

        @Override
        public RepositoryFormat build() {
            return new RepositoryFormatImpl(this);
        }
    }
}
