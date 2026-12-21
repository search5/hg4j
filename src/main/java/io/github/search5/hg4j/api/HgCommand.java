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

import io.github.search5.hg4j.errors.HgException;

/**
 * Common contract of all command objects. Commands are created by methods of {@link Hg} ({@code hg.log()}), configured by
 * chained {@code setXxx(...)} calls and run with {@link #call()}.
 *
 * @apiNote Builder: setters return the concrete command type. A missing required argument makes {@code call()} throw
 * {@link IllegalArgumentException} (a programming error, before the repository is touched).
 * @apiNote Single use: a command may run once. A second {@code call()} (already run or running) throws
 * {@link IllegalStateException}, and so does any setter after the run (methods whose names start with {@code set}, {@code add} or
 * {@code unset}). A call that ends with {@link IllegalArgumentException} (such as a missing required argument) does not count as
 * a use, so the command may be completed and run again; {@code setTimeout} rejects a zero or negative duration at once with the same exception. Streaming read commands offer consumption methods such as
 * {@code copyTo(OutputStream)} or {@code iterator()} instead of {@code call()} under the same rule.
 * @apiNote Thread safety: a command is confined to the thread that created it and usable only while the {@code Hg} that created
 * it is open; {@code Hg} itself serves one thread at a time. This is a usage contract; the library does not check the calling thread.
 * @apiNote Results are immutable. Results backed by repository resources (lazy cursors, display text of conflicting files) may be
 * used only while the {@code Hg} is open and on the same thread.
 * @apiNote Errors: a {@code call()} that can be rejected or fail throws a checked subtype of {@link HgException}; concrete
 * commands declare narrower {@code throws} clauses. Programming errors (null, out-of-range values, reuse) throw
 * {@code IllegalArgumentException} or {@code IllegalStateException}. A rejection leaves the repository unchanged: a write command
 * that opens a transaction rolls it back when it is rejected, and the other write commands either check their input before they
 * write ({@code configure}, {@code breakLock}, {@code clearRollbackMarker}) or remove what they created ({@code init}, {@code fork}). The one exception is content-addressed data: LFS and largefile objects stored by a commit or merge before its final
 * step may remain after a rejection or rollback (they belong to no changeset). Error text carries no server path: a
 * configuration error names only the file (last component), and the text of a message written by an application hook is
 * passed through as the hook gave it.
 * @apiNote Cancellation and deadlines are offered only by long-running commands ({@link CancellableCommand}); hooks only by write
 * commands ({@link HookedCommand}).
 *
 * @param <R> immutable result type of {@code call()}
 */
public interface HgCommand<R> {

    /**
     * Runs the command.
     *
     * @return the result
     * @throws HgException on rejection or failure (concrete commands narrow the type)
     * @throws IllegalStateException if the command was already run
     * @throws IllegalArgumentException if a required argument is missing or a value is invalid
     */
    R call() throws HgException;
}
