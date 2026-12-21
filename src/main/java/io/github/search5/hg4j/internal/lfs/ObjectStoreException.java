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
package io.github.search5.hg4j.internal.lfs;

import java.io.IOException;

/** Thrown when an object cannot be stored because of its input: the content differs from the oid or declared length, or exceeds the size limit. */
public final class ObjectStoreException extends IOException {
    private static final long serialVersionUID = 1L;

    /** Why the object was rejected. */
    public enum Reason {
        /** The length or the SHA-256 does not match. */
        MISMATCH,
        /** The optional size limit was exceeded. */
        TOO_LARGE,
        /** The body ended before the declared length (connection lost). */
        TRUNCATED
    }

    /** Why the object was rejected. */
    private final Reason reason;

    /**
     * Creates the exception.
     *
     * @param reason why the object was rejected
     * @param message description of the problem
     */
    public ObjectStoreException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    /**
     * Returns the reason.
     *
     * @return why the object was rejected
     */
    public Reason reason() {
        return reason;
    }
}
