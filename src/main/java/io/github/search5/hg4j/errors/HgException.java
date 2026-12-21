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

/**
 * Root of the checked exceptions of the public API. A {@code call()} that can be rejected or fail throws one
 * of the subclasses.
 *
 * <p>The nine checked subclasses are Repository, Lookup, Rejected, Limit, Transport, Auth, AddressRejected,
 * Format and Cancelled. The unchecked exceptions ({@code HgHookAbortException}, {@code HgInternalException},
 * {@code HgCursorException}) are not below this root.
 *
 * <p>Every exception has a {@link #kind()}. The class is the unit an application handles differently; the
 * kind is the finer category, named after Mercurial's rejection kinds.
 *
 * @apiNote Immutable after construction and thread safe. Serialization compatibility is not promised.
 * @apiNote {@link #getMessage()} is safe to show to users as it is: it contains no server file system path,
 *     password, or description, path or user of a secret changeset. A repository is named only by the
 *     display name the application gave.
 * @apiNote The cause ({@link #getCause()}) may contain paths. Applications must not show the cause's text,
 *     and the library does not copy it into its own message.
 * @apiNote Every rejection of kinds Lookup, Rejected, Limit, Cancelled and Format guarantees that the
 *     repository was not changed. The same holds for {@code HgRepositoryException} of kind {@code CORRUPT}
 *     on reads. An interruption in the middle of a write is handled by the transaction rollback.
 * @apiNote Conflicts and skipped items are not exceptions; they are returned in result objects.
 */
public abstract sealed class HgException extends Exception
        permits HgRepositoryException, HgLookupException, HgRejectedException, HgLimitException,
                HgTransportException, HgFormatException, HgCancelledException {

    private static final long serialVersionUID = 1L;

    /** The error kind. */
    private final HgErrorKind kind;

    /**
     * Creates the exception. Intended for use by the library.
     *
     * @apiNote For kind {@code CONFIG} the message is reduced so that it never contains the server's full path
     *     (file name only); the full path stays only in the cause.
     * @param message message safe to show to users
     * @param kind the error kind
     * @param cause the underlying failure, or {@code null}
     */
    protected HgException(String message, HgErrorKind kind, @Nullable Throwable cause) {
        super(kind == HgErrorKind.CONFIG ? io.github.search5.hg4j.internal.config.ConfigErrorText.forApplication(message) : message, cause);
        this.kind = kind;
    }

    /**
     * Returns the error kind.
     *
     * @return the kind
     */
    public final HgErrorKind kind() {
        return kind;
    }
}
