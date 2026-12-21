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
package io.github.search5.hg4j;

import org.jspecify.annotations.Nullable;

/**
 * Options for opening a repository.
 *
 * @apiNote Immutable and thread safe. Every setter returns a new value, so the type doubles as its own
 *     builder.
 */
public abstract class OpenOptions {

    /** Restricts subclassing to this library. */
    OpenOptions() {}

    /**
     * Returns the default options: no environment (the built-in default is used), no display name, scope
     * {@link HgScope#VISIBLE}.
     *
     * @return the default options
     */
    public static OpenOptions defaults() {
        return OpenOptionsImpl.DEFAULTS;
    }

    /**
     * Sets the application environment.
     *
     * @param environment the environment, or {@code null} to use the built-in default
     * @return new options
     */
    public abstract OpenOptions environment(@Nullable HgEnvironment environment);

    /**
     * Sets the repository display name used in error messages.
     *
     * @apiNote Error messages never contain the server path; they use only this name. Without a name they
     *     state only the kind of error.
     * @param name the display name (not a path), or {@code null}
     * @return new options
     */
    public abstract OpenOptions displayName(@Nullable String name);

    /**
     * Sets the initial read scope.
     *
     * @apiNote Use {@code INCLUDING_SECRET} or {@code INCLUDING_SECRET_AND_HIDDEN} only when application code decides so, never from user input.
     * @param scope the scope; the default is {@link HgScope#VISIBLE}
     * @return new options
     */
    public abstract OpenOptions scope(HgScope scope);

    /**
     * Turns the evolution exchange of the library commands on or off for the repository handle. When on, {@code pull} asks
     * the remote for obsolescence markers and applies them, {@code unbundle} applies the {@code obsmarkers} parts of a file, and
     * {@code bundle} can write them ({@code BundleCommand.setObsolescence}). The same format checks and the {@code HgLimits}
     * limits {@code maxObsMarkerBytes} and {@code maxObsMarkerRecords} apply as on the server; there is no policy callback. Each of
     * those commands can override this with its own {@code setEvolutionExchange}.
     *
     * @param enabled {@code true} to exchange markers; default {@code false}, where a mandatory {@code obsmarkers} part is refused
     *     and an advisory one is dropped
     * @return the new options
     */
    public abstract OpenOptions evolutionExchange(boolean enabled);

    /**
     * Returns whether the library commands exchange obsolescence markers.
     *
     * @return the setting of {@link #evolutionExchange(boolean)}
     */
    public abstract boolean evolutionExchange();

    /**
     * Returns the environment.
     *
     * @return the environment, or {@code null} if none was set (the built-in default is used)
     */
    public abstract @Nullable HgEnvironment environment();

    /**
     * Returns the display name.
     *
     * @return the name, or {@code null}
     */
    public abstract @Nullable String displayName();

    /**
     * Returns the scope.
     *
     * @return the scope, {@link HgScope#VISIBLE} by default
     */
    public abstract HgScope scope();
}
