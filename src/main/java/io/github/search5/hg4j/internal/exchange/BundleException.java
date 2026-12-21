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
package io.github.search5.hg4j.internal.exchange;

import java.io.IOException;

/**
 * A refusal met while reading an exchange format, with a {@link Reason} and a detail text.
 *
 * @implNote Reading never changes the repository when this is thrown. Converting it to a public error kind is the job of the
 *     code that applies the bundle.
 */
public final class BundleException extends IOException {
    private static final long serialVersionUID = 1L;

    /** Kind of refusal. */
    public enum Reason {
        /** The input ended before the end marker. */
        TRUNCATED,
        /** Any other format violation. */
        FORMAT,
        /** An unknown mandatory stream parameter (detail: its name). */
        UNSUPPORTED_SPARAM,
        /** An unknown mandatory part (detail: the lower-case kind). */
        UNSUPPORTED_PART,
        /** An unknown mandatory parameter of a known part (detail: the kind and the keys in byte order). */
        UNSUPPORTED_PARAM,
        /** The peer sent {@code error:abort} (detail: its message). */
        REMOTE_ABORT,
        /** A size limit was exceeded (a length field or a total). */
        LIMIT
    }

    private final Reason reason;
    private final String detail;

    /**
     * Creates the exception.
     *
     * @param reason the kind of refusal
     * @param detail extra text; empty when there is none
     */
    public BundleException(Reason reason, String detail) {
        super(reason + (detail.isEmpty() ? "" : ": " + detail));
        this.reason = reason;
        this.detail = detail;
    }

    /** Returns the kind of refusal. */
    public Reason reason() {
        return reason;
    }

    /** Returns the text attached to the reason, or an empty string. */
    public String detail() {
        return detail;
    }
}
