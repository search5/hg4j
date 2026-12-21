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

import io.github.search5.hg4j.internal.hooks.HookUrls;
import io.github.search5.hg4j.spi.RemoteUserResolver;
import org.jspecify.annotations.Nullable;

/**
 * Where a request came from; the material for the hook environment variable {@code HG_URL}.
 *
 * <p>The user is the value decided by the application's {@link RemoteUserResolver}.
 *
 * @param transport {@code http} or {@code ssh}
 * @param address the client address; empty when unknown
 * @param user the authenticated user; {@code null} (or empty) for an anonymous request
 */
public record PushOrigin(String transport, String address, @Nullable String user) {
    /** An anonymous local origin, used when the caller gives none. */
    public static final PushOrigin LOCAL = new PushOrigin("http", "", null);

    /**
     * Creates an origin, asking the resolver once for the user of the request.
     *
     * @param transport {@code http} or {@code ssh}
     * @param address the client address; empty when unknown
     * @param request the transport's request object
     * @param resolver decides the user of the request; {@code null} means anonymous
     * @param <R> the request type
     * @return the origin; an empty user name becomes {@code null}
     */
    public static <R> PushOrigin of(String transport, String address, R request, @Nullable RemoteUserResolver<R> resolver) {
        String user = resolver == null ? null : resolver.remoteUser(request);
        return new PushOrigin(transport, address, user == null || user.isEmpty() ? null : user);
    }

    /**
     * Returns the value for the hook environment variable {@code HG_URL}.
     *
     * @return an {@code remote:ssh:} style address for SSH, the HTTP address with the user otherwise
     */
    public String hookUrl() {
        return transport.equals("ssh") ? HookUrls.ssh(address) : HookUrls.http(address, user);
    }
}
