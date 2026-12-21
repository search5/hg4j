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
 * Unexpected internal error (unchecked).
 *
 * <p>It is never mixed with conflicts or rejection kinds, and its kind is always
 * {@link HgErrorKind#INTERNAL}. It is raised for a failure that is not an input/output error and not one of the library's own
 * classified failures (a programming error such as a {@code RuntimeException} out of internal code); a real
 * {@code IOException} stays {@code HgRepositoryException(IO)}. It is <strong>not</strong> a {@link HgException}, so
 * {@code catch (HgException e)} does not catch it; the cause is available with {@code getCause()} and may contain paths.
 *
 * @apiNote The command wrote nothing to the repository and left no lock or temporary file. Applications
 *     normally do not catch it and map it to a server error (HTTP 500).
 */
public final class HgInternalException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message description of the failure
     * @param cause the underlying failure
     */
    public HgInternalException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * Returns the error kind.
     *
     * @return always {@link HgErrorKind#INTERNAL}
     */
    public HgErrorKind kind() {
        return HgErrorKind.INTERNAL;
    }
}
