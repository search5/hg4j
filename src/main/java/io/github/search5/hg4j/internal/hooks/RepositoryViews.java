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
package io.github.search5.hg4j.internal.hooks;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;

/**
 * Provides the read-only {@link Hg} that {@code repository()} of a hook context returns: opened when a hook asks for it, and
 * closed when the hook ends.
 *
 * <p>The view of the state before a transaction closes reads the pending files ({@code HG_PENDING} points at the new
 * changesets, phases, and bookmarks); there is no new file format.
 *
 * @implNote The implementation of the {@code api} package announces how to open a handle through {@link #install} when it is
 *     first loaded, so that an internal class does not widen the public API. If the server opened a repository without any
 *     {@code Hg} handle, the implementation class is not loaded yet, and {@code load()} initializes it so that
 *     {@link #install} runs.
 */
public final class RepositoryViews {
    private RepositoryViews() {}

    /** How a read-only handle is opened. The handle becomes unusable when {@code live} turns false. */
    public interface Opener {
        /**
         * Opens a read-only handle on the repository view.
         *
         * @param repo repository
         * @param live turns false when the view is closed
         * @return the read-only handle
         */
        Hg open(OpenRepo repo, AtomicBoolean live);
    }

    private static volatile @Nullable Opener opener;

    /**
     * Called when {@code api.HgImpl} is loaded.
     *
     * @param o how read-only handles are opened
     */
    public static void install(Opener o) {
        opener = o;
    }

    /**
     * The view at one hook point. It is opened when {@link #hg()} is first called, and after {@link #close()} even handles
     * that were handed out can no longer be used, so it never outlives the transaction.
     */
    public static final class View implements AutoCloseable {
        private final @Nullable OpenRepo repo;
        private final boolean pending;
        private final AtomicBoolean live = new AtomicBoolean(true);
        private @Nullable Hg hg;

        View(@Nullable OpenRepo repo, boolean pending) {
            this.repo = repo;
            this.pending = pending;
        }

        /**
         * Returns the read-only handle; use it only on the thread that called the hook. Throws {@link IllegalStateException} after the view was closed or if no repository view is available.
         *
         * @return the read-only handle
         */
        public synchronized Hg hg() {
            if (!live.get()) {
                throw new IllegalStateException("the hook has finished: its repository view is no longer usable");
            }
            if (hg == null) {
                Opener o = opener;
                if (o == null) {
                    o = load();
                }
                if (o == null || repo == null) {
                    throw new IllegalStateException("no repository view is available");
                }
                hg = o.open(repo.view(pending), live);
            }
            return hg;
        }

        @Override
        public void close() {
            live.set(false);
        }
    }

    /** Initializes the implementation class of the public handle if the server opened the repository without one, so that {@link #install} is called. */
    private static @Nullable Opener load() {
        try {
            Class.forName("io.github.search5.hg4j.api.HgImpl", true, RepositoryViews.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            return null;
        }
        return opener;
    }

    /**
     * Returns a view for a place that does not know a repository; {@code hg()} throws.
     *
     * @return a view whose {@code hg()} throws
     */
    public static View none() {
        return new View(null, false);
    }

    /**
     * Returns a view of {@code repo}. With {@code pending} true it shows the state before the transaction closes (the pending
     * files if present), otherwise the state as committed now.
     *
     * @param repo repository
     * @param pending true for the state before the transaction closes
     * @return the view; close it when the hook ends
     */
    public static View view(OpenRepo repo, boolean pending) {
        return new View(repo, pending);
    }
}
