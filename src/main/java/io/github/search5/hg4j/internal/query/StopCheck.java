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

import io.github.search5.hg4j.errors.HgErrorKind;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;

/**
 * Per-call deadline and cancellation checks for queries.
 *
 * <p>The deadline is bound to the calling thread and is checked at the same points that check for thread interruption (for
 * example while following copy sources). Without a deadline only interruption (and an optional cancel condition) is checked.
 * A deadline that has passed raises {@code TIMEOUT}; an interrupted thread or a true cancel condition raises {@code CANCELLED}.
 *
 * @implNote Checking is a no-op on threads that have no open {@link Scope}, so code outside deadline-aware commands is
 *     unaffected. The class registers {@link #poll} with the lower layers (revlog, delta, diff) when it is loaded, so those
 *     layers observe the same deadline; no deadline can exist before the class is loaded. The interrupt flag is not cleared.
 */
public final class StopCheck {
    private StopCheck() {}

    static {
        // Make the check points of the lower layers (revlog, delta, diff) honor the same deadline.
        io.github.search5.hg4j.internal.common.StopPoint.install(StopCheck::poll);
    }

    /**
     * Deadline cell of one call: an optional deadline time and an optional separate cancel condition (for example cancellation
     * by a progress observer).
     *
     * <p>Created when the call starts; a lazy iteration can reopen it on every step so the deadline keeps counting from the
     * first {@code call()}.
     */
    public static final class Deadline {
        private final long at;
        private final boolean has;
        private final @Nullable BooleanSupplier cancelled;

        Deadline(long at, boolean has, @Nullable BooleanSupplier cancelled) {
            this.at = at;
            this.has = has;
            this.cancelled = cancelled;
        }
    }

    private static final ThreadLocal<Deadline> DEADLINE = new ThreadLocal<>();

    /** Closing restores this thread's previous deadline cell. Must be closed on the thread that opened it. */
    public static final class Scope implements AutoCloseable {
        private final @Nullable Deadline previous;

        Scope(@Nullable Deadline previous) {
            this.previous = previous;
        }

        @Override
        public void close() {
            if (previous == null) {
                DEADLINE.remove();
            } else {
                DEADLINE.set(previous);
            }
        }
    }

    /**
     * Creates a deadline cell that expires {@code timeout} from now.
     *
     * @param timeout time allowed; {@code null} for no deadline
     * @return the cell, or {@code null} if there is no deadline
     */
    public static @Nullable Deadline deadlineAfter(@Nullable Duration timeout) {
        return timeout == null ? null : new Deadline(System.nanoTime() + timeout.toNanos(), true, null);
    }

    /**
     * Creates a deadline cell with an optional deadline and an optional cancel condition.
     *
     * @param timeout time allowed; {@code null} for no deadline
     * @param cancelled condition polled at check points; {@code null} for none
     * @return the cell, or {@code null} if both are absent
     */
    public static @Nullable Deadline deadlineAfter(@Nullable Duration timeout, @Nullable BooleanSupplier cancelled) {
        if (timeout == null && cancelled == null) {
            return null;
        }
        return new Deadline(timeout == null ? 0 : System.nanoTime() + timeout.toNanos(), timeout != null, cancelled);
    }

    /**
     * Puts this thread under a deadline cell.
     *
     * @param cell the cell to use; if {@code null}, an already open cell is kept, otherwise a cell without a deadline is opened
     * @return a scope that restores the previous cell when closed
     * @implNote {@link #poll} only does work while a cell is open. A lazy iteration reopens the same cell on every step so the
     *     deadline counted from the first {@code call()} continues.
     */
    public static Scope openAt(@Nullable Deadline cell) {
        Deadline prev = DEADLINE.get();
        if (cell != null) {
            DEADLINE.set(cell);
        } else if (prev == null) {
            DEADLINE.set(new Deadline(0, false, null));
        }
        return new Scope(prev);
    }

    /**
     * Opens a scope whose deadline is {@code timeout} from now.
     *
     * @param timeout time allowed; {@code null} for no deadline
     * @return a scope that restores the previous cell when closed
     */
    public static Scope open(@Nullable Duration timeout) {
        return openAt(deadlineAfter(timeout));
    }

    /**
     * Checks the deadline and cancellation.
     *
     * @throws QueryException with {@code TIMEOUT} if the deadline passed, or {@code CANCELLED} if the thread is interrupted or
     *     the cancel condition is true (the interrupt flag is left set)
     */
    public static void check() throws QueryException {
        Deadline d = DEADLINE.get();
        if (d != null && d.has && System.nanoTime() - d.at > 0) {
            throw new QueryException(HgErrorKind.TIMEOUT, "the deadline passed");
        }
        if (Thread.currentThread().isInterrupted() || d != null && d.cancelled != null && d.cancelled.getAsBoolean()) {
            throw new QueryException(HgErrorKind.CANCELLED, "the request was cancelled");
        }
    }

    /**
     * Check point for long loops: calls {@link #check} only on a thread with an open cell and does nothing elsewhere.
     *
     * @throws UncheckedIOException wrapping the {@link QueryException} from {@link #check}, so it can be called where checked
     *     exceptions are not declared
     */
    public static void poll() {
        if (DEADLINE.get() == null) {
            return;
        }
        try {
            HeapInjection.point("stop.poll"); // test hook at every check point
            check();
        } catch (QueryException e) {
            throw new UncheckedIOException(e);
        }
    }
}
