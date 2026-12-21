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
package io.github.search5.hg4j.internal.common;

import java.io.UncheckedIOException;
import org.jspecify.annotations.Nullable;

/**
 * Check point for deadline and cancellation inside long loops of the low layers (revlog, delta, diff).
 *
 * <p>The query layer's {@code StopCheck}, which knows the deadline, installs itself here. Outside query commands that
 * handle a deadline the check is a single volatile read, and it does nothing before installation. The indirection keeps the
 * low layers from depending on the query layer.
 */
public final class StopPoint {
    private StopPoint() {}

    /** Marker for the error thrown by the check point ({@code QueryException}); it travels as the cause of an {@link UncheckedIOException}. */
    public interface Signal {}

    private static volatile @Nullable Runnable hook;

    /**
     * Installs the check; called once by the deadline-aware class during its initialization.
     *
     * @param check the check to run at every check point
     */
    public static void install(Runnable check) {
        hook = check;
    }

    /** Check point: throws an {@link UncheckedIOException} whose cause is a {@link Signal} if the deadline has passed or the operation was cancelled. */
    public static void poll() {
        Runnable h = hook;
        if (h != null) {
            h.run();
        }
    }

    /**
     * Tells whether {@code e} was thrown by the check point, so a low-layer {@code catch (RuntimeException)} can rethrow it instead of reporting a format error.
     *
     * @param e exception caught
     * @return {@code true} if it came from the check point
     */
    public static boolean isStop(RuntimeException e) {
        return e instanceof UncheckedIOException u && u.getCause() instanceof Signal;
    }
}
