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
package io.github.search5.hg4j.internal.query;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.config.EffectiveConfig;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Shared resources of one opened repository: layout, effective configuration and environment.
 *
 * <p>Sibling handles that use the same opened resources share them, and the handle that opened them closes them. The query scope (whether secret changesets are included) is not held here; derived data is computed per
 * scope.
 *
 * @implNote Thread safety: the configuration, generation, close flag, display name and write listener are volatile; the cached
 *     {@link RepoState} is guarded by {@code synchronized} accessors.
 */
public final class OpenRepo {
    private final RepoLayout layout;
    private volatile EffectiveConfig config;
    private final HgEnvironment environment;
    private final boolean pending;
    private volatile boolean closed;

    private OpenRepo(RepoLayout layout, EffectiveConfig config, HgEnvironment environment, boolean pending) {
        this.layout = layout;
        this.config = config;
        this.environment = environment;
        this.pending = pending;
    }

    /**
     * Opens a repository.
     *
     * @param root repository root directory
     * @param environment environment (configuration sources, event listener)
     * @return the opened resources
     * @throws IOException on read failure
     * @throws io.github.search5.hg4j.internal.error.RepoFormatException for an invalid layout or configuration
     */
    public static OpenRepo open(Path root, HgEnvironment environment) throws IOException {
        RepoLayout layout = RepoLayout.open(root);
        EffectiveConfig config = EffectiveConfig.open(environment, root);
        return new OpenRepo(layout, config, environment, false);
    }

    /**
     * Creates a sibling resource that reads the same repository; derived data and the closed state are separate.
     *
     * @param pending if {@code true}, the view shows the state before the transaction is closed: it uses
     *     {@code 00changelog.i.a}, {@code phaseroots.pending} and {@code bookmarks.pending} when they exist
     * @return the new resource
     * @implNote Those files are created by the writing side of a transaction while hooks run, so a pending view must not be used
     *     outside a transaction.
     */
    public OpenRepo view(boolean pending) {
        return new OpenRepo(layout, config, environment, pending);
    }

    /** Tells whether this resource reads the not-yet-committed state (see {@link #view(boolean)}). */
    public boolean pending() {
        return pending;
    }

    /** Returns the repository layout. */
    public RepoLayout layout() {
        return layout;
    }

    /** Returns the current effective configuration. */
    public EffectiveConfig config() {
        return config;
    }

    /**
     * Reloads the configuration files so that every handle sharing this resource sees the new values; for example a value
     * written by {@code Hg.configure()} is visible at once through {@code config()} of the same handle and in the server above it.
     *
     * @throws IOException on read failure
     */
    public void reloadConfig() throws IOException {
        this.config = EffectiveConfig.open(environment, layout.root());
    }

    /** Returns the environment this repository was opened with. */
    public HgEnvironment environment() {
        return environment;
    }

    /** Returns the repository requirements. */
    public Set<String> requirements() {
        return layout.requirements();
    }

    /** LFS object directory; meaningful only if the repository has the {@code lfs} requirement. */
    public Path lfsObjectsDir() {
        return layout.storeDir().resolve("lfs").resolve("objects");
    }

    /** Largefiles directory (in the store owner's {@code .hg}). */
    public Path largefilesDir() {
        return layout.storeOwnerHgDir().resolve("largefiles");
    }

    private RepoState state;
    private volatile long generation;

    /**
     * Returns the derived data, creating it on first use. It is shared by the group of handles.
     *
     * @throws IOException if the repository cannot be read
     */
    public synchronized RepoState state() throws IOException {
        if (state == null) {
            state = RepoState.of(this);
        }
        return state;
    }

    /** Discards the derived data after a write; the next read rebuilds it. Readers detect staleness with {@link #generation()}. */
    public synchronized void invalidateState() {
        state = null;
        generation++;
    }

    private volatile java.util.function.@Nullable Consumer<OpenRepo> writeListener;

    /** Sets the single callback run after a successful write (common post-processing, for example the automatic clone bundle check). */
    public void setWriteListener(java.util.function.@Nullable Consumer<OpenRepo> listener) {
        this.writeListener = listener;
    }

    /**
     * Reports that a write succeeded: discards the derived data ({@link #invalidateState()}), emits a {@code WRITE_COMPLETED}
     * event and runs the write listener. A failing listener does not change the result of the write.
     *
     * @param operation the operation that wrote
     */
    public void markWritten(io.github.search5.hg4j.OperationKind operation) {
        invalidateState();
        // Called once after the transaction is closed (repository lock released, post hooks done).
        notifyEvent(io.github.search5.hg4j.spi.HgEvent.Kind.WRITE_COMPLETED, operation, "", java.util.Map.of());
        var l = writeListener;
        if (l != null) {
            try {
                l.accept(this);
            } catch (RuntimeException | OutOfMemoryError e) {
                // a failing post-processor must not affect the write result
            }
        }
    }

    private volatile @Nullable String displayName;
    private volatile boolean evolutionExchange;

    /** Whether the library commands exchange obsolescence markers. */
    public boolean evolutionExchange() {
        return evolutionExchange;
    }

    /** Sets {@link #evolutionExchange()}; called when the handle is opened. */
    public void setEvolutionExchange(boolean on) {
        this.evolutionExchange = on;
    }

    /** Display name the application gave when opening (event field {@code repositoryDisplayName}), or {@code null}. */
    public @Nullable String displayName() {
        return displayName;
    }

    /** Sets the display name; {@code null} clears it. */
    public void setDisplayName(@Nullable String name) {
        this.displayName = name;
    }

    /**
     * Delivers an event to the environment's listener, if there is one.
     *
     * <p>An exception from the listener does not affect the calling operation. Messages and attributes must not contain server
     * paths.
     *
     * @param kind event kind
     * @param operation operation, or {@code null}
     * @param message message without server paths
     * @param attributes attributes without server paths; copied
     */
    public void notifyEvent(io.github.search5.hg4j.spi.HgEvent.Kind kind, io.github.search5.hg4j.@Nullable OperationKind operation,
            String message, java.util.Map<String, String> attributes) {
        var l = environment.eventListener();
        if (l == null) {
            return;
        }
        try {
            l.onEvent(new io.github.search5.hg4j.spi.HgEvent(kind, displayName, operation, message, java.util.Map.copyOf(attributes)));
        } catch (RuntimeException | OutOfMemoryError ignored) {
            // listener failures are ignored
        }
    }

    /** Number of times the derived data was discarded. */
    public long generation() {
        return generation;
    }

    /** Tells whether the resource was closed. */
    public boolean closed() {
        return closed;
    }

    /** Marks the resource as closed. */
    public void close() {
        closed = true;
    }

    /** Cheap check for inspection: tells whether {@code root} has a {@code .hg} directory. */
    public static boolean hasHgDir(Path root) {
        return Files.isDirectory(root.resolve(".hg"));
    }
}
