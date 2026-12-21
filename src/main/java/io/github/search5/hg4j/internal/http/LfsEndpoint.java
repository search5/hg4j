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
package io.github.search5.hg4j.internal.http;

import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.query.OpenRepo;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.jspecify.annotations.Nullable;

/**
 * Serves the LFS HTTP paths.
 *
 * <p>The HTTP layer classifies the request first (address, method, ambiguity, read or write, permission, authorization) and hands
 * a request that passed to an implementation of this interface.
 *
 * @apiNote When no implementation is installed, both LFS paths answer {@code 404}.
 */
public interface LfsEndpoint {
    /**
     * A request handed over: the batch request (read), an object GET (read) or an object PUT (write).
     *
     * @param batch true for the batch request
     * @param oid the object id for an object request; {@code null} for batch
     * @param request the servlet request
     * @param response the servlet response
     * @param repo the open repository
     * @param hooks the application's hooks, or {@code null}
     * @param user the authenticated user, or {@code null} for an anonymous request
     */
    record Call(boolean batch, @Nullable String oid, HttpServletRequest request, HttpServletResponse response, OpenRepo repo,
            @Nullable HgHooks hooks, @Nullable String user) {}

    /**
     * Serves a request.
     *
     * @param call the request
     * @throws IOException if writing the response fails
     */
    void serve(Call call) throws IOException;
}
