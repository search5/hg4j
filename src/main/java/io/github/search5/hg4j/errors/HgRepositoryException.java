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
package io.github.search5.hg4j.errors;

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.model.LockState;

/**
 * Thrown when a repository cannot be opened or written.
 *
 * <p>Comes from {@code Hg.open}, {@code Hg.init}, and from locking and rollback in write commands. Typical
 * kinds: {@code NOT_A_REPOSITORY}, {@code UNSUPPORTED_REQUIREMENT}, {@code ALREADY_EXISTS}, {@code LOCKED},
 * {@code ABANDONED}, {@code ROLLBACK_INCOMPLETE}, {@code CORRUPT}, {@code CONFIG}, {@code IO}.
 *
 * @apiNote The general contract of {@link HgException} applies: the message has no server path and the
 *     repository is left unchanged.
 * @apiNote The message of a configuration syntax error ({@code CONFIG}) is
 *     {@code config error at <file name only>:<line>: <line text>}. The file name is the last component only
 *     (for example {@code hgrc}, {@code hgrc-not-shared}, or the name of an included file); the full path goes
 *     only to {@code System.Logger}.
 * @apiNote For {@code LOCKED}, {@link #lockState()} returns the lock owner seen when the wait timed out, for every command that
 *     waits for a lock; it is {@code null} when no readable owner was recorded. Pass that value to {@code BreakLockCommand.setExpected} to release a stale lock, or read the current lock
 *     with {@code HealthCommand}.
 */
public final class HgRepositoryException extends HgException {

    private static final long serialVersionUID = 1L;

    private final transient @Nullable LockState lockState;

    /**
     * Creates the exception.
     *
     * @param message message safe to show to users
     * @param kind the error kind
     */
    public HgRepositoryException(String message, HgErrorKind kind) {
        super(message, kind, null);
        this.lockState = null;
    }

    /**
     * Creates a {@code LOCKED} exception that carries the lock owner. Intended for use by the library.
     *
     * @param message message safe to show to users
     * @param lockState the lock owner seen when the wait timed out
     */
    public HgRepositoryException(String message, LockState lockState) {
        super(message, HgErrorKind.LOCKED, null);
        this.lockState = lockState;
    }

    /**
     * Creates the exception with a cause.
     *
     * @param message message safe to show to users
     * @param kind the error kind
     * @param cause the underlying failure, or {@code null}
     */
    public HgRepositoryException(String message, HgErrorKind kind, @Nullable Throwable cause) {
        super(message, kind, cause);
        this.lockState = null;
    }

    /**
     * Returns the lock owner seen when the wait for the lock timed out.
     *
     * @apiNote It contains host and pid, so it is for the application's internal use and must not be shown
     *     to users (the message only states the kind).
     * @return the owner seen at the timeout for kind {@code LOCKED}; {@code null} for every other kind, and also when no readable owner was recorded
     */
    public @Nullable LockState lockState() {
        return lockState;
    }
}
