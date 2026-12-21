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

import java.nio.file.Path;
import java.util.Set;

/**
 * How an SSH server key is verified. Immutable.
 *
 * @apiNote There is no case that turns verification off. Tests use {@code PinnedFingerprints}.
 * @apiNote Default: if the application gives no verification, {@code ~/.ssh/known_hosts} (under the JVM's
 *     {@code user.home}) is used and a host that is not listed there is rejected. Keys and settings in {@code ~/.ssh}
 *     (including {@code ~/.ssh/config}) are never read; only public-key authentication is used.
 * @apiNote A pinned fingerprint is compared ignoring a {@code SHA256:} prefix and trailing {@code =}.
 */
public sealed interface SshHostVerification
        permits SshHostVerification.KnownHostsFile, SshHostVerification.PinnedFingerprints {

    /**
     * Verifies with a file in {@code known_hosts} format.
     *
     * @param file the file path
     */
    record KnownHostsFile(Path file) implements SshHostVerification {}

    /**
     * Pins the server key fingerprints directly.
     *
     * @param sha256Fingerprints the allowed fingerprints, as {@code SHA256:...} text
     */
    record PinnedFingerprints(Set<String> sha256Fingerprints) implements SshHostVerification {}
}
