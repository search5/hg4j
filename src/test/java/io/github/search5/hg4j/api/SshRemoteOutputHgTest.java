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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.SshHostVerification;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S08 R-15, R-42: on a successful SSH pull the remote's standard error reaches the application as {@code remote: } lines, matching the lines the real hg client prints. */
class SshRemoteOutputHgTest {
    @Test
    void remoteStderrOfASuccessfulPullReachesTheMonitorAsHgShowsIt() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path root = SafeFiles.newTempDir("sshout-");
        try {
            Path src = root.resolve("src");
            assertThat(TestHg.run(root, "init", src.toString()).rc()).isZero();
            Files.writeString(src.resolve("a"), "a\n");
            assertThat(TestHg.run(src, "commit", "-qAm", "a").rc()).isZero();
            Files.writeString(src.resolve(".hg/hgrc"), "[hooks]\npreoutgoing.n = echo hook-out; echo hook-err >&2\n");
            Path remoteHg = root.resolve("remotehg");
            Files.writeString(remoteHg, "#!/bin/sh\nprintf 'pre one\\n\\ncrlf\\r\\nprog 1\\rprog 2\\n   lead trail   \\n\\303\\251\\n' >&2\n"
                    + "/usr/bin/hg \"$@\"\nrc=$?\nprintf 'after-no-newline' >&2\nexit $rc\n");
            Path fakessh = root.resolve("fakessh");
            Files.writeString(fakessh, "#!/bin/sh\nfor a in \"$@\"; do last=\"$a\"; done\nexec sh -c \"$last\"\n");
            assertThat(remoteHg.toFile().setExecutable(true) && fakessh.toFile().setExecutable(true)).isTrue();

            Path viaHg = root.resolve("viahg");
            assertThat(TestHg.run(root, "init", viaHg.toString()).rc()).isZero();
            TestHg.Out o = TestHg.run(viaHg, "pull", "-e", fakessh.toString(), "--remotecmd", remoteHg.toString(), "ssh://h/" + src);
            assertThat(o.rc()).as(o.out()).isZero();
            // TestHg runs with LC_ALL=C and leaves the bytes untouched, so non-ASCII lines arrive as the same characters
            List<String> hg = o.out().split("\n").length == 0 ? List.of()
                    : java.util.Arrays.stream(o.out().split("\n")).filter(l -> l.startsWith("remote: ")).sorted().toList();
            assertThat(hg).contains("remote: hook-err", "remote: after-no-newline");

            Path dst = root.resolve("dst");
            assertThat(TestHg.run(root, "init", dst.toString()).rc()).isZero();
            List<String> ours = new ArrayList<>();
            Thread caller = Thread.currentThread();
            HgProgressMonitor monitor = new HgProgressMonitor() {
                @Override
                public void remoteOutput(String line) {
                    assertThat(Thread.currentThread()).isSameAs(caller);
                    ours.add(line);
                }

                @Override
                public boolean isCancelled() {
                    return false;
                }
            };
            try (RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(root);
                    Hg h = Hg.open(dst, OpenOptions.defaults().environment(HgEnvironment.builder()
                            .addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build()))) {
                ssh.hgBinary = remoteHg.toString();
                h.pull().setSource("ssh://u@127.0.0.1:" + ssh.port + "/" + src)
                        .setCredentials(Credentials.sshKey("u", ssh.clientKeyFile, null,
                                new SshHostVerification.PinnedFingerprints(Set.of(ssh.hostFingerprint))))
                        .setProgressMonitor(monitor).call();
            }
            assertThat(ours.stream().sorted().toList()).containsExactlyElementsOf(hg);
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
