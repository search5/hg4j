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
package io.github.search5.hg4j.hooks;

import io.github.search5.hg4j.errors.HgErrorKind;

/**
 * Thrown by a hook to reject a request and give a reason (unchecked).
 *
 * @apiNote The reason text is passed to the client as it is. Because the application wrote it, this is the one
 *     exception to the rule that messages never reveal server paths, so the application must not put
 *     internal information in it.
 * @apiNote The kind is always {@code HOOK}.
 */
public final class HgHookAbortException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param reason the reason shown to the client
     */
    public HgHookAbortException(String reason) {
        super(reason);
    }

    /**
     * Returns the error kind.
     *
     * @return always {@link HgErrorKind#HOOK}
     */
    public HgErrorKind kind() {
        return HgErrorKind.HOOK;
    }

    /**
     * Returns the reason to show to the client.
     *
     * @return the same text as {@link #getMessage()}
     */
    public String reason() {
        return getMessage();
    }
}
