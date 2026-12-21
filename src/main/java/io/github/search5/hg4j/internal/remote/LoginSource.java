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
package io.github.search5.hg4j.internal.remote;

import org.jspecify.annotations.Nullable;

/**
 * Supplies HTTP credentials for a URL.
 *
 * @implNote Called only after the server answered {@code 401}; credentials are never prompted for. Returning {@code null}
 *     means none are available.
 */
@FunctionalInterface
interface LoginSource {
    /**
     * Returns the credentials for {@code url}.
     *
     * @param url the remote URL that requested authentication
     * @return the credentials, or {@code null} if there are none
     */
    @Nullable Login get(RemoteUrl url);
}
