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

/**
 * Decision whether one request is read-only. It is given to the {@code readOnlyResolver(...)} option of a server
 * object.
 *
 * <p>When it returns {@code true}, a write request gets HTTP 403 (body {@code 0\nrepository is read-only\n}), and a
 * {@code batch} that contains any write is refused as a whole with nothing executed. Read requests are not affected.
 *
 * @apiNote Called at most once per request, and only for a write request (a {@code batch} that contains a write counts as
 *     one) and only when the server itself is not already read-only; read requests never reach it. It runs before
 *     anything is written and does not depend on configuration files, the user or hooks.
 * @apiNote SSH has no request object, so there the decision is given as the boolean of
 *     {@code handle(in, out, err, readOnly)}.
 * @param <R> the request type
 */
@FunctionalInterface
public interface ReadOnlyResolver<R> {

    /**
     * Decides for one request.
     *
     * @param request the request
     * @return {@code true} if the request must be treated as read-only
     */
    boolean isReadOnly(R request);
}
