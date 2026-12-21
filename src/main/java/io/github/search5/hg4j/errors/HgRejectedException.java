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
 * Thrown when a request is rejected because it does not satisfy the rules. The repository is unchanged.
 *
 * <p>Raised by the input checks of writes, merges, tags, signatures and init. Typical kinds:
 * {@code CONCURRENT}, {@code BOOKMARK}, {@code HOOK}, {@code USER}, {@code MESSAGE}, {@code DATE},
 * {@code EXTRA}, {@code BRANCH}, {@code CLOSEHEAD}, {@code NOCHANGE}, {@code TAGNAME}, {@code TAGEXISTS},
 * {@code TAGHEAD}, {@code NULL}, {@code SECRET}, {@code PATH}, {@code SYMLINK}, {@code MISSING},
 * {@code CONFLICT}, {@code ANCESTOR}, {@code NOTHING}, {@code EMPTY}, {@code SIGNATURE},
 * {@code UNSUPPORTED_OPTION}, {@code USAGE}, {@code FILTER}, {@code NOMERGE}.
 *
 * @apiNote The general contract of {@link HgException} applies: the message has no server path and the
 *     repository is left unchanged.
 */
public final class HgRejectedException extends HgException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message message safe to show to users
     * @param kind the error kind
     */
    public HgRejectedException(String message, HgErrorKind kind) {
        super(message, kind, null);
    }

    /**
     * Creates the exception with a cause.
     *
     * @param message message safe to show to users
     * @param kind the error kind
     * @param cause the underlying failure, or {@code null}
     */
    public HgRejectedException(String message, HgErrorKind kind, @Nullable Throwable cause) {
        super(message, kind, cause);
    }
}
