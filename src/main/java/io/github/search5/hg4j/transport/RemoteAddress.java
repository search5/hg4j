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
package io.github.search5.hg4j.transport;

/**
 * Value view of a remote repository address, given to the application's {@code CredentialsProvider}. Immutable. A
 * local path source is not this type.
 *
 * @apiNote It carries no user information or password, and passwords are never put in error messages, logs, undo
 *     descriptions or results.
 * @param scheme {@code http}, {@code https} or {@code ssh}
 * @param host the host text
 * @param port the port (the default port if the address has none)
 * @param path the repository path, without a fragment ({@code #...}) and query
 */
public record RemoteAddress(String scheme, String host, int port, String path) {}
