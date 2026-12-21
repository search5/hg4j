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

import java.util.List;
import org.jspecify.annotations.Nullable;

/** Implementation of {@link ServerFeatures}: a value holder and its builder. */
final class ServerFeaturesImpl extends ServerFeatures {
    private final @Nullable Boolean streamClone;
    private final @Nullable Boolean streamCloneAllowSecret;
    private final @Nullable Boolean preferStream;
    private final @Nullable Boolean disableFullBundle;
    private final @Nullable Boolean cloneBundles;
    private final @Nullable List<BundleFormat> cloneBundleAutoGenerateFormats;
    private final @Nullable Boolean lfs;
    private final @Nullable String lfsTrack;
    private final @Nullable Boolean largefiles;
    private final @Nullable Integer largefilesMinSizeMiB;
    private final @Nullable List<String> largefilesPatterns;
    private final @Nullable Boolean publishing;
    private final @Nullable ConcurrentPushMode concurrentPushMode;
    private final @Nullable Bundle1Access bundle1;
    private final @Nullable Bundle1Access bundle1GeneralDelta;
    private final @Nullable List<String> compressionEngines;
    private final @Nullable Integer zlibLevel;
    private final @Nullable Integer zstdLevel;
    private final @Nullable Integer revlogZstdLevel;

    private ServerFeaturesImpl(BuilderImpl b) {
        this.streamClone = b.streamClone;
        this.streamCloneAllowSecret = b.streamCloneAllowSecret;
        this.preferStream = b.preferStream;
        this.disableFullBundle = b.disableFullBundle;
        this.cloneBundles = b.cloneBundles;
        this.cloneBundleAutoGenerateFormats = b.cloneBundleAutoGenerateFormats == null ? null : List.copyOf(b.cloneBundleAutoGenerateFormats);
        this.lfs = b.lfs;
        this.lfsTrack = b.lfsTrack;
        this.largefiles = b.largefiles;
        this.largefilesMinSizeMiB = b.largefilesMinSizeMiB;
        this.largefilesPatterns = b.largefilesPatterns == null ? null : List.copyOf(b.largefilesPatterns);
        this.publishing = b.publishing;
        this.concurrentPushMode = b.concurrentPushMode;
        this.bundle1 = b.bundle1;
        this.bundle1GeneralDelta = b.bundle1GeneralDelta;
        this.compressionEngines = b.compressionEngines == null ? null : List.copyOf(b.compressionEngines);
        this.zlibLevel = b.zlibLevel;
        this.zstdLevel = b.zstdLevel;
        this.revlogZstdLevel = b.revlogZstdLevel;
    }

    static Builder newBuilder() {
        return new BuilderImpl();
    }

    @Override
    public @Nullable Boolean streamClone() {
        return streamClone;
    }

    @Override
    public @Nullable Boolean streamCloneAllowSecret() {
        return streamCloneAllowSecret;
    }

    @Override
    public @Nullable Boolean preferStream() {
        return preferStream;
    }

    @Override
    public @Nullable Boolean disableFullBundle() {
        return disableFullBundle;
    }

    @Override
    public @Nullable Boolean cloneBundles() {
        return cloneBundles;
    }

    @Override
    public @Nullable List<BundleFormat> cloneBundleAutoGenerateFormats() {
        return cloneBundleAutoGenerateFormats;
    }

    @Override
    public @Nullable Boolean lfs() {
        return lfs;
    }

    @Override
    public @Nullable String lfsTrack() {
        return lfsTrack;
    }

    @Override
    public @Nullable Boolean largefiles() {
        return largefiles;
    }

    @Override
    public @Nullable Integer largefilesMinSizeMiB() {
        return largefilesMinSizeMiB;
    }

    @Override
    public @Nullable List<String> largefilesPatterns() {
        return largefilesPatterns;
    }

    @Override
    public @Nullable Boolean publishing() {
        return publishing;
    }

    @Override
    public @Nullable ConcurrentPushMode concurrentPushMode() {
        return concurrentPushMode;
    }

    @Override
    public @Nullable Bundle1Access bundle1() {
        return bundle1;
    }

    @Override
    public @Nullable Bundle1Access bundle1GeneralDelta() {
        return bundle1GeneralDelta;
    }

    @Override
    public @Nullable List<String> compressionEngines() {
        return compressionEngines;
    }

    @Override
    public @Nullable Integer zlibLevel() {
        return zlibLevel;
    }

    @Override
    public @Nullable Integer zstdLevel() {
        return zstdLevel;
    }

    @Override
    public @Nullable Integer revlogZstdLevel() {
        return revlogZstdLevel;
    }

    private static final class BuilderImpl implements Builder {
        @Nullable Boolean streamClone;
        @Nullable Boolean streamCloneAllowSecret;
        @Nullable Boolean preferStream;
        @Nullable Boolean disableFullBundle;
        @Nullable Boolean cloneBundles;
        @Nullable List<BundleFormat> cloneBundleAutoGenerateFormats;
        @Nullable Boolean lfs;
        @Nullable String lfsTrack;
        @Nullable Boolean largefiles;
        @Nullable Integer largefilesMinSizeMiB;
        @Nullable List<String> largefilesPatterns;
        @Nullable Boolean publishing;
        @Nullable ConcurrentPushMode concurrentPushMode;
        @Nullable Bundle1Access bundle1;
        @Nullable Bundle1Access bundle1GeneralDelta;
        @Nullable List<String> compressionEngines;
        @Nullable Integer zlibLevel;
        @Nullable Integer zstdLevel;
        @Nullable Integer revlogZstdLevel;

        @Override
        public Builder streamClone(@Nullable Boolean v) {
            streamClone = v;
            return this;
        }

        @Override
        public Builder streamCloneAllowSecret(@Nullable Boolean v) {
            streamCloneAllowSecret = v;
            return this;
        }

        @Override
        public Builder preferStream(@Nullable Boolean v) {
            preferStream = v;
            return this;
        }

        @Override
        public Builder disableFullBundle(@Nullable Boolean v) {
            disableFullBundle = v;
            return this;
        }

        @Override
        public Builder cloneBundles(@Nullable Boolean v) {
            cloneBundles = v;
            return this;
        }

        @Override
        public Builder cloneBundleAutoGenerateFormats(@Nullable List<BundleFormat> v) {
            cloneBundleAutoGenerateFormats = v;
            return this;
        }

        @Override
        public Builder lfs(@Nullable Boolean v) {
            lfs = v;
            return this;
        }

        @Override
        public Builder lfsTrack(@Nullable String v) {
            lfsTrack = v;
            return this;
        }

        @Override
        public Builder largefiles(@Nullable Boolean v) {
            largefiles = v;
            return this;
        }

        @Override
        public Builder largefilesMinSizeMiB(@Nullable Integer v) {
            largefilesMinSizeMiB = v;
            return this;
        }

        @Override
        public Builder largefilesPatterns(@Nullable List<String> v) {
            largefilesPatterns = v;
            return this;
        }

        @Override
        public Builder publishing(@Nullable Boolean v) {
            publishing = v;
            return this;
        }

        @Override
        public Builder concurrentPushMode(@Nullable ConcurrentPushMode v) {
            concurrentPushMode = v;
            return this;
        }

        @Override
        public Builder bundle1(@Nullable Bundle1Access v) {
            bundle1 = v;
            return this;
        }

        @Override
        public Builder bundle1GeneralDelta(@Nullable Bundle1Access v) {
            bundle1GeneralDelta = v;
            return this;
        }

        @Override
        public Builder compressionEngines(@Nullable List<String> v) {
            compressionEngines = v;
            return this;
        }

        @Override
        public Builder zlibLevel(@Nullable Integer v) {
            zlibLevel = v;
            return this;
        }

        @Override
        public Builder zstdLevel(@Nullable Integer v) {
            zstdLevel = v;
            return this;
        }

        @Override
        public Builder revlogZstdLevel(@Nullable Integer v) {
            revlogZstdLevel = v;
            return this;
        }

        @Override
        public ServerFeatures build() {
            if (largefilesMinSizeMiB != null && largefilesMinSizeMiB < 0) {
                throw new IllegalArgumentException("largefilesMinSizeMiB must not be negative: " + largefilesMinSizeMiB);
            }
            if (zlibLevel != null && (zlibLevel < -1 || zlibLevel > 9)) {
                throw new IllegalArgumentException("zlibLevel must be in -1..9: " + zlibLevel);
            }
            if (zstdLevel != null && zstdLevel > 22) {
                throw new IllegalArgumentException("zstdLevel must be at most 22: " + zstdLevel);
            }
            if (revlogZstdLevel != null && (revlogZstdLevel < 0 || revlogZstdLevel > 22)) {
                throw new IllegalArgumentException("revlogZstdLevel must be in 0..22: " + revlogZstdLevel);
            }
            return new ServerFeaturesImpl(this);
        }
    }
}
