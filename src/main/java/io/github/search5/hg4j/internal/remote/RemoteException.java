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
package io.github.search5.hg4j.internal.remote;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.txn.TxnException;

/**
 * Failure of a remote transfer or of an address check.
 *
 * <p>The {@link HgErrorKind} decides how the failure maps to the public exception (for example {@code AUTH},
 * {@code ADDRESS_REJECTED}, {@code TRANSPORT}, {@code REMOTE_NOT_FOUND}, {@code USAGE}).
 */
public final class RemoteException extends TxnException {
    private static final long serialVersionUID = 1L;

    /** HTTP status of the failure, or 0 if the failure is not an HTTP status error. */
    private final int httpStatus;

    /**
     * Creates an exception without a cause.
     *
     * @param kind error kind
     * @param message description
     */
    public RemoteException(HgErrorKind kind, String message) {
        super(kind, message);
        this.httpStatus = 0;
    }

    /**
     * Creates an exception with a cause.
     *
     * @param kind error kind
     * @param message description
     * @param cause underlying failure
     */
    public RemoteException(HgErrorKind kind, String message, Throwable cause) {
        super(kind, message, null, cause);
        this.httpStatus = 0;
    }

    private RemoteException(int httpStatus, String message) {
        super(HgErrorKind.TRANSPORT, message);
        this.httpStatus = httpStatus;
    }

    /** Failure of kind {@code TRANSPORT} for an HTTP error status returned by the remote. */
    static RemoteException httpStatus(int status, String reason) {
        return new RemoteException(status, "HTTP Error " + status + ": " + reason);
    }

    /** Whether this is a server-side failure (HTTP 5xx); decided from the received status code, not from the message text. */
    boolean serverFailure() {
        return httpStatus >= 500 && httpStatus <= 599;
    }
}
