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

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.HgProgressMonitor;
import java.time.Duration;

/**
 * Cancellation and deadline inputs for commands that may run long (pull, bundle, unbundle, fork, fetchObjects, verify, archive,
 * cloneBundles, merge-related commands and write commands). Concrete commands implement it together with {@link HgCommand}.
 *
 * @apiNote A command stops and throws when the deadline passes ({@code HgCancelledException(TIMEOUT)}), when the monitor's
 * {@code isCancelled()} becomes true, or when the thread is interrupted ({@code CANCELLED}); the transaction is rolled back. These
 * are also observed while blocked in a read and while downloading LFS objects. The default deadline is none (unbounded); connect
 * and read timeouts have separate non-zero defaults in {@code HgLimits}.
 * @apiNote Locking: the repository lock is not held while calling a write request's signing facility, or publish callback
 * (a content filter of a commit runs while the commit holds the locks). The lock wait is the smaller of {@code HgLimits.lockTimeout} and the setting {@code ui.timeout} (default 600 seconds),
 * or whichever of the two is set; if this command's deadline passes while waiting, the result is
 * {@code HgCancelledException(TIMEOUT)}; if only the lock wait limit passes, {@code HgRepositoryException(LOCKED)}. Cancellation
 * and the deadline are observed while waiting for the lock, which stops the wait without touching the repository. Where a command
 * may stop after the lock is held and writing has begun is decided by the command.
 *
 * @param <C> the concrete command type, so that setters can return it
 */
public interface CancellableCommand<C extends CancellableCommand<C>> {

    /**
     * Sets the deadline for the whole operation.
     *
     * @param timeout positive duration
     * @return this command
     */
    C setTimeout(Duration timeout);

    /**
     * Sets the progress monitor, which also supplies cancellation.
     *
     * @param monitor monitor, or {@code null} for none
     * @return this command
     */
    C setProgressMonitor(@Nullable HgProgressMonitor monitor);
}
