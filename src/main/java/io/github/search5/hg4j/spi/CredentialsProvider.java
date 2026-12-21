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
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.RemoteAddress;

/**
 * Supplier of credentials for a remote. It is given to commands ({@code PullCommand}, {@code FetchObjectsCommand})
 * and called <b>only when authentication is needed</b>.
 *
 * <p>Credentials are taken from, in order: (1) {@code user[:password]@} in the address, (2) what the application gave
 * (this provider, or the command's {@code setCredentials}), (3) the {@code [auth]} configuration.
 *
 * @apiNote The library never prompts. When a redirect goes to another origin, credentials are not carried over, so
 *     the provider is not called again for that address. Only password credentials are used, and only when the address
 *     has no user or the same user; SSH key credentials returned here are ignored (an {@code ssh} source takes its key
 *     from {@code setCredentials} and never calls the provider).
 */
@FunctionalInterface
public interface CredentialsProvider {

    /**
     * Returns the credentials for an address.
     *
     * @param address the address that asked for authentication; it carries no user information or password
     * @return the credentials, or {@code null} if there are none (the command then ends with an authentication
     *     failure)
     */
    @Nullable Credentials get(RemoteAddress address);
}
