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
 * A bundle specification is invalid, or the repository cannot produce the requested kind of bundle.
 *
 * @implNote Messages follow Mercurial 7.2 wording without the {@code abort: } prefix and without the trailing help hint.
 */
public final class BundleSpecException extends IOException {
    private static final long serialVersionUID = 1L;

    private final boolean refusesSecret;

    /** Creates a plain refusal with the given message. */
    public BundleSpecException(String message) {
        this(message, false);
    }

    /**
     * Creates a refusal.
     *
     * @param message the message
     * @param refusesSecret {@code true} when a stream bundle is refused because of secret changesets or markers
     */
    public BundleSpecException(String message, boolean refusesSecret) {
        super(message);
        this.refusesSecret = refusesSecret;
    }

    /** Returns whether the refusal is about secret changesets or markers. */
    public boolean refusesSecret() {
        return refusesSecret;
    }
}
