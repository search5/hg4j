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
 * Thrown when a transfer to or from a remote fails.
 *
 * <p>Typical kinds: {@code TRANSPORT}, {@code REMOTE_NOT_FOUND}, {@code UNRELATED}. Authentication failures
 * and address rejections are subclasses ({@link HgAuthException}, {@link HgAddressRejectedException}) because
 * applications must tell them apart.
 *
 * @apiNote The general contract of {@link HgException} applies. The message never contains the password of a
 *     remote address.
 */
public sealed class HgTransportException extends HgException
        permits HgAuthException, HgAddressRejectedException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message message safe to show to users
     * @param kind the error kind
     */
    public HgTransportException(String message, HgErrorKind kind) {
        super(message, kind, null);
    }

    /**
     * Creates the exception with a cause.
     *
     * @param message message safe to show to users
     * @param kind the error kind
     * @param cause the underlying failure, or {@code null}
     */
    public HgTransportException(String message, HgErrorKind kind, @Nullable Throwable cause) {
        super(message, kind, cause);
    }
}
