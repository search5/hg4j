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
package io.github.search5.hg4j.server;

import java.util.Objects;

/**
 * The answer of a server policy callback ({@link ObsMarkerPolicy}, {@link PublishPolicy}): allow the request or refuse the
 * whole request with a text.
 *
 * @apiNote Immutable and thread safe. A refusal ends the request with a protocol error ({@code error:abort}) and leaves the
 *     repository as it was before the request.
 */
public final class Decision {
    private static final Decision ALLOW = new Decision(null);

    private final String reason;

    private Decision(String reason) {
        this.reason = reason;
    }

    /**
     * Returns the decision that lets the request go on.
     *
     * @return the allowing decision
     */
    public static Decision allow() {
        return ALLOW;
    }

    /**
     * Returns a decision that refuses the whole request.
     *
     * @param reason the text the client sees; it must not contain server paths or secrets. A text longer than 255 bytes is cut in
     *     the abort message, and the whole text is also sent as a line of output
     * @return the refusing decision
     */
    public static Decision reject(String reason) {
        return new Decision(Objects.requireNonNull(reason));
    }

    /**
     * Tells whether the request is allowed.
     *
     * @return {@code true} to allow
     */
    public boolean allowed() {
        return reason == null;
    }

    /**
     * Returns the text of a refusal.
     *
     * @return the reason, or {@code null} for an allowing decision
     */
    public @org.jspecify.annotations.Nullable String reason() {
        return reason;
    }
}
