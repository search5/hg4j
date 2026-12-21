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

import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.VerifyReport;

/**
 * Checks the repository read-only and reports problems. Obtained with {@code hg.verify()}.
 *
 * <p>Applications do not call it in normal operation; it serves operational checks and checks after recovery. The checks cover
 * the changelog, the manifest (including its text shape), cross-checks between them, filelogs, the fncache, working-copy
 * parents, LFS objects (never fetched from a remote, the user cache is not consulted, and a missing object is an error),
 * censored revisions and, optionally, largefiles. The check is the same for all repository formats. A corruption makes the
 * library report, not die: damage becomes problem items (errors and warnings) of the {@code VerifyReport} and the remaining checks continue. A corrupt
 * nodemap is a warning, not an error. In strict mode, damage that aborts a read is counted as an error.
 *
 * @apiNote Read-only: no file is changed, caches included. The check holds the store lock; if another process holds it, it
 * waits for the lock wait (the smaller of {@code ui.timeout}, default 600 s, and {@code HgLimits.lockTimeout}) and then fails with
 * {@code LOCKED}.
 * @apiNote Stale locks: a stale lock is never broken. The check then runs without the lock, up to the changelog as it was at
 * the start, adds one warning and sets {@code VerifyReport.lockless}; the interrupted-rollback marker is not written. A leftover
 * transaction or an interrupted-rollback marker is reported ({@code abandoned}) and the check continues.
 * @apiNote Cancellation and resources: it can run long, so it is a {@link CancellableCommand}; progress (stage and count) goes
 * to {@code HgProgressMonitor}, and cancellation to {@code isCancelled()} and thread interrupts. Heap use is proportional to
 * the number of revisions and files, and at most {@link #setMaxKeptProblems} problem items are kept, errors and warnings together (the counts stay exact). Because
 * holding the lock can take long, {@link #setLockless} checks without it.
 * @apiNote Errors (when the check cannot start; the equivalent of exit status 255): {@code HgRepositoryException} with
 * {@code LOCKED} (timeout), {@code CONFIG} (a bad hgrc), {@code CORRUPT} (an unreadable obsstore, a blank line in the fncache)
 * or {@code IO}; {@code HgCancelledException}. Unknown requirements and deferred formats are rejected earlier by
 * {@code Hg.open} with {@code UNSUPPORTED_REQUIREMENT}.
 */
public interface VerifyCommand extends HgCommand<VerifyReport>, CancellableCommand<VerifyCommand> {

    /**
     * Selects whether largefiles are checked.
     *
     * @apiNote {@code true} equals Mercurial's {@code verify --large --lfa --lfc}: for every revision, the existence of the object
     * each standin points to and its SHA-1. {@code false} turns all three off. To narrow it, call
     * {@link #setCheckAllLargefileRevisions(boolean)} and {@link #setCheckLargefileContents(boolean)} with {@code false}
     * afterwards (both {@code false} equals {@code --large}: only the existence of objects of the working-copy parent revision).
     *
     * @param checkLargefiles {@code true} to check largefiles; default {@code false}
     * @return this command
     */
    VerifyCommand setCheckLargefiles(boolean checkLargefiles);

    /**
     * Selects checking the largefiles of all revisions, like {@code --lfa}, instead of only the working-copy parent.
     *
     * @apiNote Passing {@code true} also turns the largefiles check on. A server repository without a working copy, or with a
     * null parent, has no revision to look at while this is off (Mercurial behaves the same).
     *
     * @param allRevisions {@code true} to check all revisions
     * @return this command
     */
    VerifyCommand setCheckAllLargefileRevisions(boolean allRevisions);

    /**
     * Selects checking the content of largefiles, like {@code --lfc}: not only that the file exists but that the SHA-1 of its
     * content equals its name.
     *
     * @apiNote Passing {@code true} also turns the largefiles check on.
     *
     * @param contents {@code true} to check contents
     * @return this command
     */
    VerifyCommand setCheckLargefileContents(boolean contents);

    /**
     * Limits the problem items kept in the report.
     *
     * @apiNote Errors and warnings share this limit: the first items of either kind are kept and the rest are only counted.
     *
     * @param maxKeptProblems maximum number of items; values below 1 are raised to 1; default 1000
     * @return this command
     */
    VerifyCommand setMaxKeptProblems(int maxKeptProblems);

    /**
     * Selects checking without the lock, only up to the changelog as it was at the start.
     *
     * @apiNote Writes are not blocked meanwhile.
     *
     * @param lockless {@code true} to skip the lock; default {@code false}
     * @return this command
     */
    VerifyCommand setLockless(boolean lockless);

    /**
     * Runs the check.
     *
     * @return the report; damage is in the report, not an exception
     * @throws HgRepositoryException if the check cannot start (lock timeout, bad configuration, unreadable obsstore, I/O failure)
     * @throws HgCancelledException on cancellation or timeout
     */
    @Override
    VerifyReport call() throws HgRepositoryException, HgCancelledException;
}
