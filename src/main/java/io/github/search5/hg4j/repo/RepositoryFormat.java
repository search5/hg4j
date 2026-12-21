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

/**
 * Format options of a new repository. They are decided once at creation and do not change later. Each accessor
 * corresponds one to one to an entry of the format table and decides a change in {@code .hg/requires}.
 *
 * <p>For the unsupported items (treemanifest, revlog v2, changelog v2, copies side data, archived phase,
 * fileindex v1, narrow, compression {@code none}, automatic format upgrades) there is <b>no field</b>. An
 * experimental feature cannot be chosen in code and appears only as {@code UNSUPPORTED} in {@link OptionCatalog}
 * for screens.
 *
 * @apiNote Immutable. Defaults are those of the table; persistent-nodemap is off.
 * @apiNote An incompatible combination (for example {@code store} off with {@code fncache} on) is not rejected by
 *     {@code build()} but by {@code InitCommand.call()}, before anything is created, with
 *     {@code HgRejectedException} of kind {@code UNSUPPORTED_OPTION}.
 * @apiNote Effects (only when the format is built from the {@code format.*} configuration, that is, without
 *     {@code setFormat}): turning {@code store} off also removes {@code fncache}, {@code dotencode}, {@code share-safe} and
 *     {@code bookmarksinstore}; without {@code fncache} there is no {@code dotencode}; turning {@code generaldelta} off
 *     also removes {@code sparserevlog}. An explicit {@code RepositoryFormat} is not adjusted: such a combination (including
 *     {@code store} off with {@code bookmarksinstore} on) is rejected.
 * @apiNote {@link #builder()} gives the table defaults without reading configuration. When
 *     {@code InitCommand} gets no {@code setFormat}, it builds this object from the effective {@code format.*}
 *     configuration of the environment.
 */
public abstract class RepositoryFormat {

    /** Restricts subclassing to this library. */
    RepositoryFormat() {}

    /**
     * Returns a builder initialised with the defaults.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return RepositoryFormatImpl.newBuilder();
    }

    /**
     * Tells whether the {@code store} folder layout is used ({@code format.usestore}).
     *
     * @return {@code true} (default) for a {@code store} folder; {@code false} puts the files directly under
     *     {@code .hg} (the old layout)
     */
    public abstract boolean useStore();

    /**
     * Tells whether the fncache (a list of hashed long names) is used ({@code format.usefncache}).
     *
     * @return the setting; default {@code true}; meaningful only with {@code store} on
     */
    public abstract boolean useFncache();

    /**
     * Tells whether leading dots and spaces in names are encoded ({@code format.dotencode}).
     *
     * @return the setting; default {@code true}; meaningful only with {@code fncache}
     */
    public abstract boolean dotencode();

    /**
     * Tells whether generaldelta is used ({@code format.usegeneraldelta}).
     *
     * @return the setting; default {@code true}; sparse-revlog needs it (see the class description for what happens when it is off)
     */
    public abstract boolean generaldelta();

    /**
     * Tells whether sparse-revlog is used ({@code format.sparse-revlog}); it implies {@code generaldelta}.
     *
     * @return the setting; default {@code true}
     */
    public abstract boolean sparseRevlog();

    /**
     * Returns the revlog compression ({@code format.revlog-compression}).
     *
     * @return the method; default {@link RevlogCompression#ZSTD}
     */
    public abstract RevlogCompression revlogCompression();

    /**
     * Returns the persistent-nodemap mode ({@code format.use-persistent-nodemap}).
     *
     * @return the mode; default {@link NodemapMode#OFF}
     */
    public abstract NodemapMode nodemap();

    /**
     * Tells whether dirstate v2 is used ({@code format.use-dirstate-v2}).
     *
     * @return the setting; default {@code false}; it has little effect on a server repository without a
     *     working copy
     */
    public abstract boolean dirstateV2();

    /**
     * Tells whether the dirstate tracked hint is used ({@code format.use-dirstate-tracked-hint}, requirement
     * {@code dirstate-tracked-key-v1}).
     *
     * @return the setting; default {@code false}
     */
    public abstract boolean dirstateTrackedHint();

    /**
     * Tells whether share-safe is used ({@code format.use-share-safe}): a forked repository follows the
     * configuration and requirements of its source.
     *
     * @return the setting; default {@code true}
     */
    public abstract boolean shareSafe();

    /**
     * Tells whether bookmarks are kept in the store ({@code format.bookmarks-in-store}, requirement
     * {@code bookmarksinstore}).
     *
     * @return the setting; default {@code false}
     */
    public abstract boolean bookmarksInStore();

    /**
     * Tells whether delta info flags are used ({@code format.use-delta-info-flags}, requirement
     * {@code delta-info-revlog}).
     *
     * @return the setting; default {@code false}
     */
    public abstract boolean deltaInfoFlags();

    /**
     * Tells whether the internal phase is used ({@code format.use-internal-phase}, requirement
     * {@code internal-phase-2}).
     *
     * @return the setting; default {@code false}
     */
    public abstract boolean internalPhase();

    /** Builder for {@link RepositoryFormat}. Each setter returns this builder. */
    public interface Builder {
        /**
         * Sets the value returned by {@link RepositoryFormat#useStore()}.
         *
         * @param v the new value
         * @return this builder
         */
        Builder useStore(boolean v);
        /**
         * Sets the value returned by {@link RepositoryFormat#useFncache()}.
         *
         * @param v the new value
         * @return this builder
         */
        Builder useFncache(boolean v);
        /**
         * Sets the value returned by {@link RepositoryFormat#dotencode()}.
         *
         * @param v the new value
         * @return this builder
         */
        Builder dotencode(boolean v);
        /**
         * Sets the value returned by {@link RepositoryFormat#generaldelta()}.
         *
         * @param v the new value
         * @return this builder
         */
        Builder generaldelta(boolean v);
        /**
         * Sets the value returned by {@link RepositoryFormat#sparseRevlog()}.
         *
         * @param v the new value
         * @return this builder
         */
        Builder sparseRevlog(boolean v);
        /**
         * Sets the value returned by {@link RepositoryFormat#revlogCompression()}.
         *
         * @param v the new value
         * @return this builder
         */
        Builder revlogCompression(RevlogCompression v);
        /**
         * Sets the value returned by {@link RepositoryFormat#nodemap()}.
         *
         * @param v the new value
         * @return this builder
         */
        Builder nodemap(NodemapMode v);
        /**
         * Sets the value returned by {@link RepositoryFormat#dirstateV2()}.
         *
         * @param v the new value
         * @return this builder
         */
        Builder dirstateV2(boolean v);
        /**
         * Sets the value returned by {@link RepositoryFormat#dirstateTrackedHint()}.
         *
         * @param v the new value
         * @return this builder
         */
        Builder dirstateTrackedHint(boolean v);
        /**
         * Sets the value returned by {@link RepositoryFormat#shareSafe()}.
         *
         * @param v the new value
         * @return this builder
         */
        Builder shareSafe(boolean v);
        /**
         * Sets the value returned by {@link RepositoryFormat#bookmarksInStore()}.
         *
         * @param v the new value
         * @return this builder
         */
        Builder bookmarksInStore(boolean v);
        /**
         * Sets the value returned by {@link RepositoryFormat#deltaInfoFlags()}.
         *
         * @param v the new value
         * @return this builder
         */
        Builder deltaInfoFlags(boolean v);
        /**
         * Sets the value returned by {@link RepositoryFormat#internalPhase()}.
         *
         * @param v the new value
         * @return this builder
         */
        Builder internalPhase(boolean v);
        /**
         * Creates the format.
         *
         * @return a new immutable value
         */
        RepositoryFormat build();
    }
}
