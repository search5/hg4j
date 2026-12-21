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
package io.github.search5.hg4j.api;

import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;

/**
 * Deadline, cancellation and progress reporting for one {@code call()} (see {@code CancellableCommand} and
 * {@code HgProgressMonitor}).
 *
 * @implNote When the deadline passes the kind is {@code TIMEOUT}; when the monitor cancels or the thread is interrupted it is
 * {@code CANCELLED}. Every {@code beginTask} is paired with an {@code endTask}, also after cancellation or an error
 * ({@link #finish()}), and an exception thrown by the monitor never affects the command result. Instances are used only on the
 * thread that runs the command and are not synchronized.
 */
final class RunGuard {
    private final long deadline;
    private final boolean hasDeadline;
    private final @Nullable HgProgressMonitor monitor;
    private boolean timedOut;
    private boolean tripped;
    private boolean taskOpen;

    RunGuard(@Nullable Duration timeout, @Nullable HgProgressMonitor monitor) {
        this.hasDeadline = timeout != null;
        this.deadline = timeout == null ? 0 : System.nanoTime() + timeout.toNanos();
        this.monitor = monitor;
    }

    /** Tells whether the deadline passed or cancellation was requested; the deadline is checked first. */
    boolean tripped() {
        if (tripped) {
            return true;
        }
        if (hasDeadline && System.nanoTime() - deadline > 0) {
            timedOut = true;
            tripped = true;
        } else if (Thread.currentThread().isInterrupted() || monitor != null && cancelRequested()) {
            tripped = true;
        }
        return tripped;
    }

    private boolean cancelRequested() {
        try {
            return monitor.isCancelled();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Returns {@link #tripped()} as a supplier for code that takes a {@code BooleanSupplier}. */
    BooleanSupplier supplier() {
        return this::tripped;
    }

    /** Tells whether the deadline passed (as opposed to a cancellation). */
    boolean timedOut() {
        tripped();
        return timedOut;
    }

    /** Throws the {@code HgCancelledException} of the right kind if the command must stop. */
    void check() throws HgCancelledException {
        if (tripped()) {
            throw cancelled();
        }
    }

    HgCancelledException cancelled() {
        return timedOut ? new HgCancelledException("the deadline passed", HgErrorKind.TIMEOUT)
                : new HgCancelledException("cancelled", HgErrorKind.CANCELLED);
    }

    /**
     * Adjusts a public exception thrown by inner code to the deadline: a cancellation after the deadline becomes
     * {@code TIMEOUT}, and so does a failure to get a lock when the deadline passed; if only the lock wait limit passed, the
     * {@code LOCKED} error is kept.
     */
    HgException adapt(HgException e) {
        if (e instanceof HgCancelledException c && c.kind() == HgErrorKind.CANCELLED && timedOut()) {
            return new HgCancelledException("the deadline passed", HgErrorKind.TIMEOUT, c);
        }
        if (e.kind() == HgErrorKind.LOCKED && hasDeadline && timedOut()) {
            return new HgCancelledException("the deadline passed", HgErrorKind.TIMEOUT, e);
        }
        return e;
    }

    // ---- progress reporting
    /** Starts a new task, ending the open task first if there is one. */
    void task(String title, long total) {
        endTask();
        if (monitor != null) {
            try {
                monitor.beginTask(title, total);
                taskOpen = true;
            } catch (RuntimeException ignored) {
                // a monitor error must not affect the command
            }
        }
    }

    void update(long completed) {
        if (monitor != null && taskOpen && completed != 0) {
            try {
                monitor.update(completed);
            } catch (RuntimeException ignored) {
                // a monitor error must not affect the command
            }
        }
    }

    void endTask() {
        if (monitor != null && taskOpen) {
            taskOpen = false;
            try {
                monitor.endTask();
            } catch (RuntimeException ignored) {
                // a monitor error must not affect the command
            }
        }
    }

    /** Closes the open task however the command ended; call it from a {@code finally} block. */
    void finish() {
        endTask();
    }

    /** I/O exception that carries a cancellation out of an output stream. */
    static final class Abort extends IOException {
        private static final long serialVersionUID = 1L;
        final transient HgCancelledException cancelled;

        Abort(HgCancelledException cancelled) {
            super(cancelled.getMessage(), cancelled);
            this.cancelled = cancelled;
        }
    }

    /** Wraps an output stream: checks for cancellation on each write, reports the bytes written as progress, and closes the inner stream on close. */
    OutputStream guarded(OutputStream out) {
        return new FilterOutputStream(out) {
            @Override
            public void write(int b) throws IOException {
                step(1);
                out.write(b);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                step(len);
                out.write(b, off, len);
            }
        };
    }

    private void step(int len) throws IOException {
        if (tripped()) {
            throw new Abort(cancelled());
        }
        update(len);
    }
}
