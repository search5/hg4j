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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.api.RemoteFixtures;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.SshHostVerification;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** When pulling from an SSH source, objects fetched through {@code lfs.url} also count toward the total received-bytes limit (S08 R-114a). */
class SshPullLfsReceiveLimitTest {
    @Test
    void lfsBytesFetchedOverHttpCountAgainstTheReceiveLimit() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path dir = SafeFiles.newTempDir("slfs");
        try {
            Path repo = dir.resolve("repo");
            Path dst = dir.resolve("dst");
            assertThat(TestHg.run(dir, "init", repo.toString()).rc()).isZero();
            assertThat(TestHg.run(dir, "init", dst.toString()).rc()).isZero();
            Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nlfs =\n[lfs]\ntrack = all()\nusercache = "
                    + dir.resolve("usercache") + "\n");
            byte[] big = new byte[2_000_000];
            new Random(7).nextBytes(big);
            Files.write(repo.resolve("big"), big);
            assertThat(TestHg.run(repo, "-R", repo.toString(), "ci", "-qAm", "big").rc()).isZero();
            HgServerPolicy policy = HgServerPolicy.builder().build();
            HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
            try (Hg server = Hg.open(repo);
                    MiniContainer c = new MiniContainer((req, res) -> HgHttpServer.builder(server, policy).build().service(req, res));
                    RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(dir,
                            (cmd, in, out, err) -> HgSshServer.builder(server, policy).build().handle(in, out, err, false));
                    Hg client = Hg.open(dst, OpenOptions.defaults().environment(env))) {
                var result = client.pull().setSource("ssh://u@127.0.0.1:" + ssh.port + "/repo")
                        .setCredentials(Credentials.sshKey("u", ssh.clientKeyFile, null,
                                new SshHostVerification.PinnedFingerprints(Set.of(ssh.hostFingerprint))))
                        .setLfsUrl("http://127.0.0.1:" + c.port() + "/.git/info/lfs").setMaxReceiveBytes(500_000L).call();
                assertThat(result.newNodes()).hasSize(1);
                assertThat(result.unfetchedObjects()).hasSize(1);
            }
            Path objects = dst.resolve(".hg/store/lfs/objects");
            if (Files.exists(objects)) {
                try (Stream<Path> s = Files.walk(objects)) {
                    assertThat(s.filter(Files::isRegularFile).toList()).isEmpty();
                }
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
