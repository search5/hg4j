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

import org.jspecify.annotations.Nullable;
import java.util.List;

/**
 * Features the server advertises. They are configuration written to the repository's {@code .hg/hgrc} and can be
 * changed after creation. {@code ConfigureCommand.setServerFeatures} writes them, and
 * {@code InitCommand.setInitialConfiguration} does the same right after init ({@code Hg.init()} itself does not
 * create an hgrc). The configuration key of each item is named in its accessor comment.
 *
 * <p>Fixed items have no field: {@code server.validate} (the library always validates) and
 * {@code server.streamunbundle} (the lock is taken after the whole body was received). Unsupported items
 * ({@code server.view}, narrow, stream v3, changegroup 04) have no field either. Obsolescence marker exchange and the topic list commands are not hgrc settings; see {@link io.github.search5.hg4j.server.HgServerPolicy}. Publishing
 * to an external address is not a setting but the environment's {@code CloneBundlePublisher}.
 *
 * @apiNote Immutable. An item not set in the builder (its accessor returns {@code null}) is not written to hgrc, so
 *     Mercurial's default applies.
 * @apiNote {@code upload-command} and {@code delete-command} are not read.
 */
public abstract class ServerFeatures {

    /** Restricts subclassing to this library. */
    ServerFeatures() {}

    /**
     * Returns a builder with nothing set.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return ServerFeaturesImpl.newBuilder();
    }

    /**
     * Returns {@code server.uncompressed}: allow and advertise stream clone.
     *
     * @return the setting, or {@code null} if not set (Mercurial's default is on)
     */
    public abstract @Nullable Boolean streamClone();

    /**
     * Returns {@code server.uncompressedallowsecret}: advertise stream even when secret changesets exist.
     *
     * @return the setting, or {@code null} if not set (Mercurial's default is off)
     */
    public abstract @Nullable Boolean streamCloneAllowSecret();

    /**
     * Returns {@code server.preferuncompressed}: recommend stream to clients.
     *
     * @return the setting, or {@code null} if not set (default off)
     */
    public abstract @Nullable Boolean preferStream();

    /**
     * Returns {@code server.disablefullbundle}: refuse a full pull clone.
     *
     * @return the setting, or {@code null} if not set (default off)
     */
    public abstract @Nullable Boolean disableFullBundle();

    /**
     * Returns {@code extensions.clonebundles}: advertise prepared bundles and serve them inline.
     *
     * @return the setting, or {@code null} if not set (default off)
     */
    public abstract @Nullable Boolean cloneBundles();

    /**
     * Returns {@code clone-bundles.auto-generate.formats}: the formats generated automatically.
     *
     * <p>There is no default format: the application gives the formats itself, and without formats nothing is
     * generated. Several can be used at once, and their order in the configuration does not matter.
     *
     * @return the formats; an empty list turns automatic generation off; {@code null} means the key is not
     *     written
     */
    public abstract @Nullable List<BundleFormat> cloneBundleAutoGenerateFormats();

    /**
     * Returns {@code extensions.lfs}: the LFS batch API and object transfer, advertised
     * as {@code lfs}.
     *
     * @return the setting, or {@code null} if not set (default off)
     */
    public abstract @Nullable Boolean lfs();

    /**
     * Returns {@code lfs.track}: which files are kept in LFS.
     *
     * @apiNote The {@code .hglfs} file method is part of the committed content and is not this value.
     * @return the pattern text, or {@code null} if not set
     */
    public abstract @Nullable String lfsTrack();

    /**
     * Returns {@code extensions.largefiles}: advertise {@code largefiles} and the {@code statlfile},
     * {@code putlfile} and {@code getlfile} commands.
     *
     * @return the setting, or {@code null} if not set (default off)
     */
    public abstract @Nullable Boolean largefiles();

    /**
     * Returns {@code largefiles.minsize}: the size from which a new file is made a largefile.
     *
     * @return the size in MiB, or {@code null} if not set
     */
    public abstract @Nullable Integer largefilesMinSizeMiB();

    /**
     * Returns {@code largefiles.patterns}: patterns of files to keep as largefiles.
     *
     * @return the patterns, or {@code null} if not set
     */
    public abstract @Nullable List<String> largefilesPatterns();

    /**
     * Returns {@code phases.publish}: changesets received by push become public.
     *
     * @return the setting, or {@code null} if not set (Mercurial's default is on)
     */
    public abstract @Nullable Boolean publishing();

    /**
     * Returns {@code server.concurrent-push-mode}.
     *
     * @return the mode, or {@code null} if not set (the default is {@link ConcurrentPushMode#CHECK_RELATED})
     */
    public abstract @Nullable ConcurrentPushMode concurrentPushMode();

    /**
     * Returns {@code server.bundle1}, {@code .push} and {@code .pull}.
     *
     * @return the access setting, or {@code null} if not set
     */
    public abstract @Nullable Bundle1Access bundle1();

    /**
     * Returns {@code server.bundle1gd}, {@code .push} and {@code .pull} (for generaldelta repositories).
     *
     * @return the access setting, or {@code null} if not set
     */
    public abstract @Nullable Bundle1Access bundle1GeneralDelta();

    /**
     * Returns {@code server.compressionengines}: names of the compression engines for wire responses.
     *
     * @return the names, or {@code null} if not set
     */
    public abstract @Nullable List<String> compressionEngines();

    /**
     * Returns {@code server.zliblevel}.
     *
     * @return the zlib level, or {@code null} if not set
     */
    public abstract @Nullable Integer zlibLevel();

    /**
     * Returns {@code server.zstdlevel}.
     *
     * @return the zstd level, or {@code null} if not set
     */
    public abstract @Nullable Integer zstdLevel();

    /**
     * Returns {@code storage.revlog.zstd.level}: the zstd level used when storing (a storage setting, not part
     * of the format).
     *
     * @return the level, or {@code null} if not set
     */
    public abstract @Nullable Integer revlogZstdLevel();

    /**
     * Builder for {@link ServerFeatures}. A {@code null} value means "not set".
     *
     * @apiNote {@code build()} rejects a value outside its documented range with an
     *     {@link IllegalArgumentException}: {@code zlibLevel} -1..9, {@code zstdLevel} at most 22 (zero and negative
     *     values are accepted, as in Mercurial), {@code revlogZstdLevel} 0..22 and {@code largefilesMinSizeMiB} at
     *     least 0. A {@code null} value is never rejected.
     */
    public interface Builder {
        /**
         * Sets the value returned by {@link ServerFeatures#streamClone()}.
         *
         * @param v the new value, or {@code null} for "not set"
         * @return this builder
         */
        Builder streamClone(@Nullable Boolean v);
        /**
         * Sets the value returned by {@link ServerFeatures#streamCloneAllowSecret()}.
         *
         * @param v the new value, or {@code null} for "not set"
         * @return this builder
         */
        Builder streamCloneAllowSecret(@Nullable Boolean v);
        /**
         * Sets the value returned by {@link ServerFeatures#preferStream()}.
         *
         * @param v the new value, or {@code null} for "not set"
         * @return this builder
         */
        Builder preferStream(@Nullable Boolean v);
        /**
         * Sets the value returned by {@link ServerFeatures#disableFullBundle()}.
         *
         * @param v the new value, or {@code null} for "not set"
         * @return this builder
         */
        Builder disableFullBundle(@Nullable Boolean v);
        /**
         * Sets the value returned by {@link ServerFeatures#cloneBundles()}.
         *
         * @param v the new value, or {@code null} for "not set"
         * @return this builder
         */
        Builder cloneBundles(@Nullable Boolean v);
        /**
         * Sets the value returned by {@link ServerFeatures#cloneBundleAutoGenerateFormats()}.
         *
         * @param v the new value, or {@code null} for "not set"
         * @return this builder
         */
        Builder cloneBundleAutoGenerateFormats(@Nullable List<BundleFormat> v);
        /**
         * Sets the value returned by {@link ServerFeatures#lfs()}.
         *
         * @param v the new value, or {@code null} for "not set"
         * @return this builder
         */
        Builder lfs(@Nullable Boolean v);
        /**
         * Sets the value returned by {@link ServerFeatures#lfsTrack()}.
         *
         * @param v the new value, or {@code null} for "not set"
         * @return this builder
         */
        Builder lfsTrack(@Nullable String v);
        /**
         * Sets the value returned by {@link ServerFeatures#largefiles()}.
         *
         * @param v the new value, or {@code null} for "not set"
         * @return this builder
         */
        Builder largefiles(@Nullable Boolean v);
        /**
         * Sets the value returned by {@link ServerFeatures#largefilesMinSizeMiB()}.
         *
         * @param v the new value, or {@code null} for "not set"
         * @return this builder
         */
        Builder largefilesMinSizeMiB(@Nullable Integer v);
        /**
         * Sets the value returned by {@link ServerFeatures#largefilesPatterns()}.
         *
         * @param v the new value, or {@code null} for "not set"
         * @return this builder
         */
        Builder largefilesPatterns(@Nullable List<String> v);
        /**
         * Sets the value returned by {@link ServerFeatures#publishing()}.
         *
         * @param v the new value, or {@code null} for "not set"
         * @return this builder
         */
        Builder publishing(@Nullable Boolean v);
        /**
         * Sets the value returned by {@link ServerFeatures#concurrentPushMode()}.
         *
         * @param v the new value, or {@code null} for "not set"
         * @return this builder
         */
        Builder concurrentPushMode(@Nullable ConcurrentPushMode v);
        /**
         * Sets the value returned by {@link ServerFeatures#bundle1()}.
         *
         * @param v the new value, or {@code null} for "not set"
         * @return this builder
         */
        Builder bundle1(@Nullable Bundle1Access v);
        /**
         * Sets the value returned by {@link ServerFeatures#bundle1GeneralDelta()}.
         *
         * @param v the new value, or {@code null} for "not set"
         * @return this builder
         */
        Builder bundle1GeneralDelta(@Nullable Bundle1Access v);
        /**
         * Sets the value returned by {@link ServerFeatures#compressionEngines()}.
         *
         * @param v the new value, or {@code null} for "not set"
         * @return this builder
         */
        Builder compressionEngines(@Nullable List<String> v);
        /**
         * Sets the value returned by {@link ServerFeatures#zlibLevel()}.
         *
         * @param v the new value, or {@code null} for "not set"
         * @return this builder
         */
        Builder zlibLevel(@Nullable Integer v);
        /**
         * Sets the value returned by {@link ServerFeatures#zstdLevel()}.
         *
         * @param v the new value, or {@code null} for "not set"
         * @return this builder
         */
        Builder zstdLevel(@Nullable Integer v);
        /**
         * Sets the value returned by {@link ServerFeatures#revlogZstdLevel()}.
         *
         * @param v the new value, or {@code null} for "not set"
         * @return this builder
         */
        Builder revlogZstdLevel(@Nullable Integer v);
        /**
         * Creates the features.
         *
         * @return a new immutable value
         */
        ServerFeatures build();
    }
}
