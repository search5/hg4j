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
package io.github.search5.hg4j.internal.txn;

import io.github.search5.hg4j.errors.HgErrorKind;
import java.io.IOException;
import org.jspecify.annotations.Nullable;

/**
 * An error of a lock or a transaction.
 *
 * <p>The message never contains a server path. {@link #kind()} is the public error kind the failure maps to; {@link #owner()} is
 * the owner string seen on a lock timeout.
 *
 * @apiNote The owner string identifies a host and a process, so it belongs only to the library exception and to logs and must
 *     not be copied into messages shown to remote clients.
 */
public class TxnException extends IOException {
    private static final long serialVersionUID = 1L;
    /** The public error kind. */
    private final HgErrorKind kind;
    /** The lock owner string seen on a timeout, or {@code null}. */
    private final @Nullable String owner;
    /** The file name of the lock that was waited on ({@code lock} or {@code wlock}), or {@code null}. */
    private final @Nullable String lockName;

    /**
     * Creates an exception without owner and cause.
     *
     * @param kind the public error kind
     * @param message the message, without server paths
     */
    public TxnException(HgErrorKind kind, String message) {
        this(kind, message, null, null);
    }

    /**
     * Creates an exception.
     *
     * @param kind the public error kind
     * @param message the message, without server paths
     * @param owner the lock owner string seen on a timeout, or {@code null}
     * @param cause the underlying failure, or {@code null}
     */
    public TxnException(HgErrorKind kind, String message, @Nullable String owner, @Nullable Throwable cause) {
        this(kind, message, owner, null, cause);
    }

    /**
     * Creates an exception for a lock wait that gave up.
     *
     * @param kind the public error kind
     * @param message the message, without server paths
     * @param owner the lock owner string seen on a timeout, or {@code null}
     * @param lockName the file name only (no directory) of the lock that was waited on, or {@code null}
     * @param cause the underlying failure, or {@code null}
     */
    public TxnException(HgErrorKind kind, String message, @Nullable String owner, @Nullable String lockName, @Nullable Throwable cause) {
        super(message, cause);
        this.kind = kind;
        this.owner = owner;
        this.lockName = lockName;
    }

    /**
     * Returns the public error kind.
     *
     * @return the error kind
     */
    public HgErrorKind kind() {
        return kind;
    }

    /**
     * Returns the lock owner string seen on a timeout, or {@code null}.
     *
     * @return the owner string, or {@code null}
     */
    public @Nullable String owner() {
        return owner;
    }

    /**
     * Returns the file name of the lock that was waited on, without any directory.
     *
     * @return {@code lock} (store lock) or {@code wlock} (working copy lock), or {@code null} when not known
     */
    public @Nullable String lockName() {
        return lockName;
    }
}
