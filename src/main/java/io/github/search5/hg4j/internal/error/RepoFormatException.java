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
package io.github.search5.hg4j.internal.error;

import io.github.search5.hg4j.errors.HgErrorKind;
import java.io.IOException;

/**
 * Repository format error raised while opening or reading a repository (requires file, revlog, dirstate and the like).
 * The message never contains a server path. The layer above converts it to a public API exception using {@link #kind()}.
 */
public class RepoFormatException extends IOException {
    private static final long serialVersionUID = 1L;
    /** The kind of error. */
    private final HgErrorKind kind;

    /**
     * Creates the exception.
     *
     * @param kind the error kind that the public exception will carry
     * @param message description without server paths
     */
    public RepoFormatException(HgErrorKind kind, String message) {
        super(message);
        this.kind = kind;
    }

    /**
     * Creates the exception with a cause.
     *
     * @param kind the error kind that the public exception will carry
     * @param message description without server paths
     * @param cause the underlying failure
     */
    public RepoFormatException(HgErrorKind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    /**
     * Returns the error kind.
     *
     * @return the kind to put on the public exception
     */
    public HgErrorKind kind() {
        return kind;
    }
}
