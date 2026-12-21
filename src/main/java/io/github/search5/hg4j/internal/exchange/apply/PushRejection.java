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
package io.github.search5.hg4j.internal.exchange.apply;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.txn.TxnException;
import java.util.Map;

/**
 * Rejection of a push request by the receiving side. The {@link Type} selects which error part the response carries; the
 * message never contains server paths.
 *
 * @implNote The public error kind is {@code CONCURRENT} for {@link Type#PUSHRACED} and {@code BAD_BUNDLE} for every other
 *     type. The request is rejected as a whole; nothing stays applied.
 */
public final class PushRejection extends TxnException {
    private static final long serialVersionUID = 1L;

    /** Rejection type. */
    public enum Type {
        /** {@code error:abort}. */
        ABORT,
        /** {@code error:pushraced}. */
        PUSHRACED,
        /** {@code error:pushkey}: carries the request part id, namespace, key, old value and new value. */
        PUSHKEY,
        /** Plain {@code fail} without a response frame (input that cannot be interpreted). */
        FAIL
    }

    private final Type type;
    private final transient Map<String, String> params;

    /** Creates a rejection without extra parameters. */
    public PushRejection(Type type, String message) {
        this(type, message, Map.of());
    }

    /**
     * Creates a rejection.
     *
     * @param type which error part the response uses
     * @param message text for the error part; must not contain server paths
     * @param params extra values for the error part (copied)
     */
    public PushRejection(Type type, String message, Map<String, String> params) {
        super(type == Type.PUSHRACED ? HgErrorKind.CONCURRENT : HgErrorKind.BAD_BUNDLE, message);
        this.type = type;
        this.params = Map.copyOf(params);
    }

    /** Returns the rejection type. */
    public Type type() {
        return type;
    }

    /** Returns the extra parameters for the error part (immutable). */
    public Map<String, String> params() {
        return params;
    }
}
