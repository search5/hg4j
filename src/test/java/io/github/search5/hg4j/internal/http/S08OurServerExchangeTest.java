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
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Exchange in which this library's pull client fetches from this library's own server ({@code HgHttpServer} and {@code HgSshServer} of S06): first the
 * whole repository, then the increment after the server gains one revision. The received repository is read with a real hg through verify and log (S08 section 15, "against our S06 server").
 */
class S08OurServerExchangeTest {
    private static HgEnvironment env() {
        return HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
    }

    private static void commit(Path repo, String name, String date) throws Exception {
        Files.writeString(repo.resolve(name), name + "\n");
        assertThat(TestHg.run(repo, "-R", repo.toString(), "ci", "-qAm", name, "-d", date).rc()).isZero();
    }

    private static String heads(Path dir, Path repo) throws Exception {
        TestHg.Out v = TestHg.run(dir, "-R", repo.toString(), "verify", "-q");
        assertThat(v.rc()).as(v.out()).isZero();
        return TestHg.run(dir, "-R", repo.toString(), "log", "-T", "{node|short} {phase}\n", "-r", "sort(all(), node)").out();
    }

    private void exchange(boolean http) throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path repo = S06Scenes.unpack(Map.of("repo", "W1-linear", "hgrc", ServerFixture.BASE_RC), S06Scenes.repos());
        Path dir = repo.getParent();
        Path dst = dir.resolve("dst");
        assertThat(TestHg.run(dir, "init", dst.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
        HgServerPolicy policy = HgServerPolicy.builder().build();
        try (Hg server = Hg.open(repo)) {
            AutoCloseable transport;
            String url;
            io.github.search5.hg4j.transport.Credentials cred = null;
            if (http) {
                MiniContainer c = new MiniContainer((req, res) -> HgHttpServer.builder(server, policy).build().service(req, res));
                transport = c;
                url = "http://127.0.0.1:" + c.port() + "/";
            } else {
                RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(dir,
                        (cmd, in, out, err) -> HgSshServer.builder(server, policy).build().handle(in, out, err, false));
                transport = ssh;
                url = "ssh://u@127.0.0.1:" + ssh.port + "/repo";
                cred = Credentials.sshKey("u", ssh.clientKeyFile, null,
                        new SshHostVerification.PinnedFingerprints(Set.of(ssh.hostFingerprint)));
            }
            try (Hg client = Hg.open(dst, OpenOptions.defaults().environment(env()))) {
                var first = client.pull().setSource(url);
                if (cred != null) {
                    first.setCredentials(cred);
                }
                assertThat(first.call().newNodes()).hasSize(5);
                String log1 = heads(dir, dst);
                assertThat(log1.lines().count()).isEqualTo(5);
                assertThat(log1).doesNotContain("draft");
                commit(repo, "added", "1 0");
                server.toString(); // the server handle re-reads the repository on every request
                var second = client.pull().setSource(url);
                if (cred != null) {
                    second.setCredentials(cred);
                }
                assertThat(second.call().newNodes()).hasSize(1);
                assertThat(heads(dir, dst).lines().count()).isEqualTo(6);
                var third = client.pull().setSource(url);
                if (cred != null) {
                    third.setCredentials(cred);
                }
                assertThat(third.call().newNodes()).isEmpty();
            } finally {
                transport.close();
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void ourClientPullsFromOurHttpServer() throws Exception {
        exchange(true);
    }

    @Test
    void ourClientPullsFromOurSshServer() throws Exception {
        exchange(false);
    }
}
