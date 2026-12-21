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

/**
 * Progress reporting and cancellation for long-running commands (pull, bundle, unbundle, fork, fetchObjects,
 * verify, archive, cloneBundles), passed through {@code setProgressMonitor}.
 *
 * <p>This type is also the application's cancellation token: there is no separate token type. An
 * application that only needs cancellation implements {@link #isCancelled()} alone; the other methods do
 * nothing by default, so from Kotlin it can be written as {@code HgProgressMonitor { flag.get() }}.
 *
 * @apiNote Called on the thread that runs the command; implementations must return quickly.
 * @apiNote {@link #isCancelled()} must be thread safe, because another thread may set the cancel flag.
 * @apiNote When {@code isCancelled()} is true the command rolls back its transaction and ends with
 *     {@code HgCancelledException} of kind {@code CANCELLED}. If the command's deadline
 *     ({@code setTimeout}) passes, the kind is {@code TIMEOUT}. Thread interruption is honoured too, also
 *     during reads and LFS object downloads.
 */
@FunctionalInterface
public interface HgProgressMonitor {

    /** Monitor that neither reports progress nor cancels; equivalent to passing no monitor. */
    HgProgressMonitor NONE = () -> false;

    /**
     * Signals the start of a task.
     *
     * @param title task name; it contains no paths or secrets
     * @param totalWork total amount of work, or 0 if unknown
     */
    default void beginTask(String title, long totalWork) {}

    /**
     * Reports progress.
     *
     * @param completed work done since the previous call (not a running total)
     */
    default void update(long completed) {}

    /** Signals the end of a task; also called when the task ends by cancellation or error. */
    default void endTask() {}

    /**
     * Receives one line of text the remote produced for people to read: the standard error of an SSH remote
     * (such as hook output) and the {@code output} part of a reply. Like Mercurial, {@code remote: } is
     * prepended.
     *
     * @apiNote Called on the command's thread on both success and failure. The text is chosen by the remote
     *     and may contain control characters, so the application must escape it before showing it in a
     *     terminal, HTML or logs. If text cannot be delivered yet, only roughly the last 64 KiB is kept.
     *     Exceptions thrown here are ignored.
     * @param line one line of remote output
     */
    default void remoteOutput(String line) {}

    /**
     * Tells whether the application requested cancellation. Commands check it at suitable intervals.
     *
     * @return {@code true} if the command should stop and roll back
     */
    boolean isCancelled();
}
