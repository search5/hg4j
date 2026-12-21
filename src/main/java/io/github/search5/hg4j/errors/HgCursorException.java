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

/**
 * Unchecked exception that carries an {@link HgException} raised while reading a lazy
 * {@link io.github.search5.hg4j.HgCursor}.
 *
 * <p>{@code Iterator.next()} cannot throw checked exceptions, so a failure in the middle of a cursor
 * (corruption, a missing LFS object, an error of the caller's {@code OutputStream}) leaves as this exception.
 * {@link #failure()} returns the original exception and {@link #kind()} its kind.
 *
 * @apiNote It carries only the library's own checked failures. An unexpected programming error ({@code RuntimeException}) in the
 *     middle of a cursor is not wrapped: it leaves as {@link HgInternalException}.
 * @apiNote A failure known before the first item is built (an unknown revision, not a folder) is not
 *     reported this way; the command's {@code call()} throws the checked exception instead.
 * @apiNote After this exception the cursor can only be closed.
 * @apiNote The message is the original exception's message, so it contains no server path.
 */
public final class HgCursorException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** The original exception, also available as the cause. */
    private final HgException failure;

    /**
     * Wraps a failure. Intended for use by the library.
     *
     * @param failure the original exception
     */
    public HgCursorException(HgException failure) {
        super(failure.getMessage(), failure);
        this.failure = failure;
    }

    /**
     * Returns the original checked exception.
     *
     * @return the exception raised while reading
     */
    public HgException failure() {
        return failure;
    }

    /**
     * Returns the kind of the original exception.
     *
     * @return the error kind
     */
    public HgErrorKind kind() {
        return failure.kind();
    }
}
