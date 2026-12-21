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
 * Thrown when a remote requires authentication or the credentials are wrong.
 *
 * @apiNote Error kind is {@code AUTH}. It is a subclass of {@link HgTransportException} so an application
 *     can tell it apart from other transport failures.
 */
public final class HgAuthException extends HgTransportException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message message safe to show to users; contains no passwords
     */
    public HgAuthException(String message) {
        super(message, HgErrorKind.AUTH);
    }

    /**
     * Creates the exception with a cause.
     *
     * @param message message safe to show to users; contains no passwords
     * @param cause the underlying failure; its text is not copied into the message
     */
    public HgAuthException(String message, Throwable cause) {
        super(message, HgErrorKind.AUTH, cause);
    }
}
