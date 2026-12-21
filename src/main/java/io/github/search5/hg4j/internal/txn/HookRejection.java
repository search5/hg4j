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
import org.jspecify.annotations.Nullable;

/**
 * Thrown when a hook rejects a request while changes are being applied.
 *
 * <p>The output of the hook has already been sent to the client, so a bundle1 response does not carry the text of this
 * rejection again. This differs from a rejection by the application {@code preTransaction} hook at the point where the request
 * is received, which is a plain {@link TxnException}.
 */
public final class HookRejection extends TxnException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the rejection with error kind {@code HOOK}.
     *
     * @param message the rejection text of the hook
     * @param cause the underlying failure, or {@code null}
     */
    public HookRejection(String message, @Nullable Throwable cause) {
        super(HgErrorKind.HOOK, message, null, cause);
    }
}
