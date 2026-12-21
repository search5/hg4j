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
package io.github.search5.hg4j.internal.commit;

import io.github.search5.hg4j.errors.HgErrorKind;
import java.io.IOException;

/**
 * Signals that a commit, sign or tag request was rejected because it violates a rule.
 *
 * <p>The repository is left unchanged. Messages never contain server paths, so they are safe to show to remote callers.
 * The {@link HgErrorKind} carried here is the kind the public layer reports.
 */
public final class CommitException extends IOException {
    private static final long serialVersionUID = 1L;
    /** The error kind reported to the caller. */
    private final HgErrorKind kind;

    /**
     * Creates a rejection.
     *
     * @param kind the error kind reported to the caller
     * @param message a description without server paths
     */
    public CommitException(HgErrorKind kind, String message) {
        super(message);
        this.kind = kind;
    }

    /**
     * Returns the error kind of this rejection.
     *
     * @return the kind given at construction
     */
    public HgErrorKind kind() {
        return kind;
    }
}
