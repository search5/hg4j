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
package io.github.search5.hg4j.spi;

import org.jspecify.annotations.Nullable;

/**
 * Decision of the remote user of a server request. It is given to the {@code remoteUser(...)} option of a server
 * object.
 *
 * <p>The value is used for the {@code web.*} permission decision, for the {@code HG_URL=remote:http:<address>:<user or
 * empty>} of hooks, and for choosing the anonymous share of concurrent request permits.
 *
 * <p>The request type {@code R} is fixed by the server object (the HTTP server uses the servlet request); the type
 * parameter keeps this interface independent of servlets.
 *
 * @apiNote A {@code null} or empty result means anonymous. It is called at most once per request. Without a resolver
 *     the server object uses the request's default remote user (the servlet's {@code getRemoteUser()}).
 * @param <R> the request type
 */
@FunctionalInterface
public interface RemoteUserResolver<R> {

    /**
     * Returns the user name of a request.
     *
     * @param request the request
     * @return the user name, or {@code null} (or an empty string) for anonymous
     */
    @Nullable String remoteUser(R request);
}
