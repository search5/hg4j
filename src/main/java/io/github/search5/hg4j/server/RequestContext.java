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

import io.github.search5.hg4j.api.Hg;
import org.jspecify.annotations.Nullable;

/**
 * What a server policy callback may know about the request it judges.
 *
 * @apiNote The callback must not keep the object after it returns.
 */
public interface RequestContext {
    /**
     * Returns a read-only view of the repository as the request has changed it so far: changesets that the same request
     * already applied are visible, nothing is published yet.
     *
     * @return the repository view (scope {@code INCLUDING_SECRET}); closed by the library after the callback returns
     * @apiNote {@code includingSecretAndHidden()} on this view gives a read-only sibling that ends with the callback. Do not put
     *     what is read through it into the response: it can show hidden and secret changesets.
     */
    Hg repository();

    /**
     * Returns the authenticated user of the request.
     *
     * @return the remote user, or {@code null} for an anonymous request
     */
    @Nullable String remoteUser();
}
