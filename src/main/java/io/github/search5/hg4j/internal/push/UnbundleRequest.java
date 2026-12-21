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
package io.github.search5.hg4j.internal.push;

import io.github.search5.hg4j.hooks.HgHooks;
import java.io.InputStream;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;

/**
 * The meaning of an {@code unbundle} request: the body and the {@code heads} confirmation value.
 *
 * <p>The body may be any stream that the receiver can read to its end.
 *
 * @apiNote Builder style: the setters return the request itself. Not thread safe.
 * @implNote The receiver spools the body completely into a temporary file first and takes the repository lock only after
 *     that, so a slow client does not hold the lock.
 */
public final class UnbundleRequest {
    final InputStream body;
    /** The text of the {@code heads} argument (the wire value decoded from hex: {@code force}, {@code hashed <40hex>}, or a node list); {@code null} means no check. */
    @Nullable String headsArg;
    PushOrigin origin = PushOrigin.LOCAL;
    @Nullable HgHooks hooks;
    BooleanSupplier cancelled = () -> false;
    boolean outputToChannel;

    /**
     * Creates a request.
     *
     * @param body the request body, a bundle; the receiver reads it to its end and does not close it
     */
    public UnbundleRequest(InputStream body) {
        this.body = body;
    }

    /**
     * Sets the {@code heads} argument.
     *
     * @param wireValue the value as it was sent on the wire, for example {@code 666f726365} ({@code force} in hex),
     *     {@code 686173686564 <40hex>} ({@code hashed ...}), or a list of nodes; {@code null} for no check
     * @return this request
     */
    public UnbundleRequest headsArg(@Nullable String wireValue) {
        this.headsArg = wireValue;
        return this;
    }

    /**
     * Chooses where the hook output goes.
     *
     * @param toChannel true to return the output through {@link PushResponse#channelOutput()} (the SSH error channel) instead of
     *     putting it into {@code output} parts of the response
     * @return this request
     */
    public UnbundleRequest outputToChannel(boolean toChannel) {
        this.outputToChannel = toChannel;
        return this;
    }

    /**
     * Sets where the request came from.
     *
     * @param origin the origin, used for {@code HG_URL} and the user
     * @return this request
     */
    public UnbundleRequest origin(PushOrigin origin) {
        this.origin = origin;
        return this;
    }

    /**
     * Sets the hooks to run around the push.
     *
     * @param hooks the hooks, or {@code null} for none
     * @return this request
     */
    public UnbundleRequest hooks(@Nullable HgHooks hooks) {
        this.hooks = hooks;
        return this;
    }

    /**
     * Sets the cancellation probe.
     *
     * @param cancelled returns true when the caller has cancelled; checked while the body is spooled and applied
     * @return this request
     */
    public UnbundleRequest cancelled(BooleanSupplier cancelled) {
        this.cancelled = cancelled;
        return this;
    }
}
