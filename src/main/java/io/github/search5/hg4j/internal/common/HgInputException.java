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
package io.github.search5.hg4j.internal.common;

/**
 * Internal exception for malformed input and for exceeded resource limits.
 *
 * <p>The calling layer converts it to the matching public {@code HgException}. The message never contains a file system
 * path of the server.
 */
public final class HgInputException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** Category of the failure. */
    public enum Kind {
        /** An unparseable pattern, expression, regular expression, or a violated rule of a pattern file. */
        INVALID_PATTERN,
        /** A time, step, size, or depth limit was exceeded. */
        RESOURCE
    }

    /** Failure category. */
    private final Kind kind;

    /**
     * Creates an exception of the given kind.
     *
     * @param kind failure category
     * @param message text; must not contain a file system path of the server
     */
    public HgInputException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    /**
     * Creates an exception of the given kind with a cause.
     *
     * @param kind failure category
     * @param message text; must not contain a file system path of the server
     * @param cause underlying exception
     */
    public HgInputException(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    /**
     * Returns the failure category.
     *
     * @return the category
     */
    public Kind kind() {
        return kind;
    }

    static HgInputException invalid(String message) {
        return new HgInputException(Kind.INVALID_PATTERN, message);
    }
}
