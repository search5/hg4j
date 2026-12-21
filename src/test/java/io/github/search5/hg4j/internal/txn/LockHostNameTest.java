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
package io.github.search5.hg4j.internal.txn;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** S02 A-5a: the lock owner host name where {@code /proc} does not exist (macOS, Windows). Not verified on real machines. */
class LockHostNameTest {
    @TempDir
    Path dir;

    @Test
    void procValueWins() throws Exception {
        Path proc = Files.writeString(dir.resolve("hostname"), "fromproc\n");
        assertThat(RepoLock.hostName(proc, () -> "other", Map.of("HOSTNAME", "env"))).isEqualTo("fromproc");
    }

    @Test
    void withoutProcAsksTheSystemNotTheEnvironment() {
        assertThat(RepoLock.hostName(dir.resolve("none"), () -> "mac.local", Map.of("HOSTNAME", "env"))).isEqualTo("mac.local");
    }

    @Test
    void unresolvableNameIsStillTheName() {
        assertThat(RepoLock.hostName(dir.resolve("none"), () -> {
            throw new UnknownHostException("macbook: nodename nor servname provided, or not known");
        }, Map.of())).isEqualTo("macbook");
    }

    @Test
    void environmentOnlyWhenTheSystemGivesNothing() {
        RepoLock.HostSource none = () -> {
            throw new UnknownHostException();
        };
        assertThat(RepoLock.hostName(dir.resolve("none"), none, Map.of("COMPUTERNAME", "PC"))).isEqualTo("PC");
        assertThat(RepoLock.hostName(dir.resolve("none"), none, Map.of())).isEqualTo("localhost");
    }
}
