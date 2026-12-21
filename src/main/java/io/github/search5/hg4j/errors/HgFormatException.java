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
 * Thrown for a format error in bytes received as a bundle or over the wire protocol.
 *
 * <p>Typical kinds: {@code BAD_BUNDLE}, {@code PROTOCOL} ({@code BAD_FORMAT} is accepted by the mapping but no code raises it today).
 *
 * @apiNote Corruption of data stored inside the repository is not reported with this class but as
 *     {@code HgRepositoryException} with kind {@code CORRUPT}.
 * @apiNote The message names only the kind of problem (for example "not a Mercurial bundle") and contains no
 *     path. The general contract of {@link HgException} applies; the repository is left unchanged.
 */
public final class HgFormatException extends HgException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message message safe to show to users
     * @param kind the error kind
     */
    public HgFormatException(String message, HgErrorKind kind) {
        super(message, kind, null);
    }

    /**
     * Creates the exception with a cause.
     *
     * @param message message safe to show to users
     * @param kind the error kind
     * @param cause the underlying failure, or {@code null}
     */
    public HgFormatException(String message, HgErrorKind kind, @Nullable Throwable cause) {
        super(message, kind, cause);
    }
}
