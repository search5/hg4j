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
package io.github.search5.hg4j.internal.store;

/**
 * How file names inside the store are produced, derived from the repository requirements.
 *
 * <p>The constants are ordered from the most to the least featureful layout.
 */
public enum StoreLayout {
    /** {@code store}, {@code fncache} and {@code dotencode}: the full encoding. */
    FNCACHE_DOTENCODE(true, true, true),
    /** {@code store} and {@code fncache} without {@code dotencode}: the full encoding minus the encoding of a leading {@code .} or space. */
    FNCACHE(true, true, false),
    /** {@code store} only, no {@code fncache}: names get byte substitution only, with no hashed form. */
    STORE_PLAIN(true, false, false),
    /** No {@code store} directory: plain suffix names directly under {@code .hg}. */
    FLAT(false, false, false);

    private final boolean hasStore;
    private final boolean hasFncache;
    private final boolean dotencode;

    StoreLayout(boolean hasStore, boolean hasFncache, boolean dotencode) {
        this.hasStore = hasStore;
        this.hasFncache = hasFncache;
        this.dotencode = dotencode;
    }

    /**
     * Tells whether the layout has a {@code store} directory.
     *
     * @return {@code true} when store files live under {@code .hg/store}
     */
    public boolean hasStore() {
        return hasStore;
    }

    /**
     * Tells whether the layout keeps an {@code fncache} file.
     *
     * @return {@code true} when {@code store/fncache} lists the file names
     */
    public boolean hasFncache() {
        return hasFncache;
    }

    /**
     * Tells whether a leading {@code .} or space in a path component is encoded.
     *
     * @return {@code true} for the {@code dotencode} variant
     */
    public boolean dotencode() {
        return dotencode;
    }

    /**
     * Picks the layout from a set of requirement names.
     *
     * @param requirements the requirement names from {@code .hg/requires}
     * @return {@link #FLAT} without {@code store}, {@link #STORE_PLAIN} without {@code fncache}, otherwise
     *     {@link #FNCACHE_DOTENCODE} or {@link #FNCACHE} depending on {@code dotencode}
     */
    public static StoreLayout of(java.util.Set<String> requirements) {
        if (!requirements.contains("store")) {
            return FLAT;
        }
        if (!requirements.contains("fncache")) {
            return STORE_PLAIN;
        }
        return requirements.contains("dotencode") ? FNCACHE_DOTENCODE : FNCACHE;
    }
}
