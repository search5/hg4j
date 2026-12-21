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

import java.net.InetAddress;

/**
 * One connection target given to an {@link AddressChecker}. Immutable.
 *
 * @apiNote It carries no user information or password.
 * @param scheme {@code http}, {@code https} or {@code ssh}
 * @param host the host text of the address (the host used for the check and for the connection are the same)
 * @param port the port (the default port value if the address has none)
 * @param path the path of the address (the repository path for SSH)
 * @param address the resolved IP that will actually be connected to
 */
public record ConnectionTarget(String scheme, String host, int port, String path, InetAddress address) {}
