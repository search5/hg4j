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
package io.github.search5.hg4j.internal.ssh;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.model.PullResult;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.SshHostVerification;
import java.nio.file.Path;
import java.time.Duration;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * One large file through a real OpenSSH sshd (the real-sshd part of V27): random, incompressible content of {@code
 * HG4J_REAL_SSHD_MIB} MiB (256 by default, 1024 for 1 GiB) is pulled with {@code -Xmx256m}, and the test checks that it
 * does not accumulate on the heap and that the content is correct. Skipped unless {@code HG4J_REAL_SSHD=1} is set.
 */
@Tag("heavy")
@Tag("serial")
class RealSshdHeavyTest {
    @Test
    void aLargeRandomFileComesThroughTheRealSshdWithBoundedHeap() throws Exception {
        RealSshd.assumeAvailable();
        int mib = Integer.parseInt(System.getenv().getOrDefault("HG4J_REAL_SSHD_MIB", "256"));
        Path work = SafeFiles.newTempDir("realsshd-heavy-");
        try (RealSshd sshd = new RealSshd(work)) {
            sshd.sh("export HGUSER=t HGPLAIN=1; mkdir -p /srv/huge && cd /srv/huge && hg init && head -c " + ((long) mib << 20)
                    + " /dev/urandom > huge && hg add -q && hg ci -q -m huge -d '1 0'", false);
            String want = sshd.sh("sha256sum /srv/huge/huge", false).split(" ")[0];
            Path dir = work.resolve("local");
            AddressPolicy ap = AddressPolicy.builder().allow("127.0.0.1").build();
            var hostKeys = sshd.hostKeys();
            Credentials c = Credentials.sshKey("hg", sshd.clientKeyFile, null, new SshHostVerification.PinnedFingerprints(
                    hostKeys.stream().map(RealSshd.HostKey::sha256).collect(Collectors.toSet())));
            try (Hg h = Hg.init().setDirectory(dir).setOptions(OpenOptions.defaults().environment(HgEnvironment.builder().addressPolicy(ap).build())).call()) {
                long t0 = System.nanoTime();
                PullResult r = h.pull().setSource("ssh://hg@127.0.0.1:" + sshd.port + "//srv/huge").setCredentials(c)
                        .setTimeout(Duration.ofMinutes(30)).call();
                System.out.println("[RealSshd] " + mib + " MiB pull: " + Duration.ofNanos(System.nanoTime() - t0).toMillis() + " ms, maxHeap="
                        + (Runtime.getRuntime().maxMemory() >> 20) + " MiB");
                assertThat(r.newNodes()).hasSize(1);
            }
            if (System.getenv("HG4J_REAL_SSHD_HGCLIENT") != null) {
                // Optional comparison measurement: the time the real hg client (the ssh executable) needs to pull the
                // same input from the same container.
                Path dir2 = work.resolve("local-hg");
                assertThat(RealSshd.hg(work, "init", dir2.toString()).code()).isZero();
                Path key = work.resolve("client_key_600");
                java.nio.file.Files.copy(sshd.clientKeyFile, key);
                java.nio.file.Files.setPosixFilePermissions(key, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
                String ssh = "ssh -i " + key + " -p " + sshd.port
                        + " -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o IdentitiesOnly=yes";
                long t1 = System.nanoTime();
                RealSshd.Run hp = RealSshd.hg(dir2, "--cwd", dir2.toString(), "--config", "ui.ssh=" + ssh, "pull",
                        "ssh://hg@127.0.0.1:" + sshd.port + "//srv/huge");
                System.out.println("[RealSshd] " + mib + " MiB hg client pull: " + Duration.ofNanos(System.nanoTime() - t1).toMillis()
                        + " ms rc=" + hp.code() + " OUT=" + hp.out().replace("\n", "|") + " ERR=" + hp.err().replace("\n", "|"));
            }
            Path out = work.resolve("huge.out");
            RealSshd.Run cat = RealSshd.hg(dir, "--cwd", dir.toString(), "cat", "-r", "0", "-o", out.toString(), "huge");
            assertThat(cat.code()).as(cat.err()).isZero();
            assertThat(RealSshd.run(java.util.List.of("sha256sum", out.toString()), null, 600).out().split(" ")[0]).isEqualTo(want);
            RealSshd.Run v = RealSshd.hg(dir, "-R", dir.toString(), "verify", "-q");
            assertThat(v.code()).as(v.out() + v.err()).isZero();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
