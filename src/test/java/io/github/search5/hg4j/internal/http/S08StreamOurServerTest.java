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
import io.github.search5.hg4j.model.PullResult;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.SshHostVerification;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * stream 받기를 이 라이브러리의 서버(S06 의 {@code HgHttpServer}, {@code HgSshServer})에서 받는 교환(S08 10절, 15절): 켜면 서버가 만든
 * STREAM2 로 revlog 파일이 바이트까지 같게 오고, 받은 저장소를 실제 hg 가 verify 하며, 서버에 개정이 늘면 이어서 보통 pull 로 받는다.
 */
class S08StreamOurServerTest {
    private static HgEnvironment env() {
        return HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
    }

    private static String hg(Path dir, Path repo, String... args) throws Exception {
        List<String> a = new ArrayList<>(List.of("-R", repo.toString()));
        a.addAll(List.of(args));
        TestHg.Out o = TestHg.run(dir, a.toArray(new String[0]));
        assertThat(o.rc()).as(o.out()).isZero();
        return o.out();
    }

    private static void sameStoreFiles(Path src, Path dst) throws Exception {
        Path ss = src.resolve(".hg/store");
        int n = 0;
        try (Stream<Path> s = Files.walk(ss)) {
            for (Path p : (Iterable<Path>) s.filter(Files::isRegularFile)::iterator) {
                String rel = ss.relativize(p).toString();
                if (rel.startsWith("data/") || rel.startsWith("00changelog.") || rel.startsWith("00manifest.")) {
                    assertThat(Files.readAllBytes(dst.resolve(".hg/store").resolve(rel))).as(rel).isEqualTo(Files.readAllBytes(p));
                    n++;
                }
            }
        }
        assertThat(n).isGreaterThan(2);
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
            Credentials cred = null;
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
                var first = client.pull().setSource(url).setStream(true);
                if (cred != null) {
                    first.setCredentials(cred);
                }
                PullResult r = first.call();
                assertThat(r.newNodes()).hasSize(5);
                sameStoreFiles(repo, dst);
                assertThat(hg(dir, dst, "verify", "-q")).isEmpty();
                assertThat(hg(dir, dst, "log", "-T", "{node|short}\n", "-r", "sort(all(), node)"))
                        .isEqualTo(hg(dir, repo, "log", "-T", "{node|short}\n", "-r", "sort(all(), node)"));
                assertThat(hg(dir, dst, "log", "-T", "{phase}\n", "-r", "all()")).doesNotContain("draft");
                // 서버에 한 개정이 늘면 이어서 받는다(비어 있지 않으므로 보통 pull)
                Files.writeString(repo.resolve("added"), "added\n");
                assertThat(TestHg.run(repo, "-R", repo.toString(), "ci", "-qAm", "added", "-d", "1 0").rc()).isZero();
                var second = client.pull().setSource(url).setStream(true);
                if (cred != null) {
                    second.setCredentials(cred);
                }
                assertThat(second.call().newNodes()).hasSize(1);
                assertThat(hg(dir, dst, "verify", "-q")).isEmpty();
            } finally {
                transport.close();
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void streamFromOurHttpServer() throws Exception {
        exchange(true);
    }

    @Test
    void streamFromOurSshServer() throws Exception {
        exchange(false);
    }
}
