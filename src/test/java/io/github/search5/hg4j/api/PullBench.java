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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.SshHostVerification;
import java.nio.file.Path;
import java.util.Set;

/**
 * Scale-measurement launcher (not a test; V12). Run it in a separate JVM under /usr/bin/time to measure elapsed time and peak RSS.
 * Usage: {@code ssh-serve workdir} (workdir/src is the server repository; prints port, fingerprint and key file on one line, then waits until standard input closes),
 * {@code pull-http URL targetRepo}, {@code pull-ssh port fingerprint keyFile targetRepo path}.
 */
public final class PullBench {
    private PullBench() {}

    public static void main(String[] a) throws Exception {
        HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
        switch (a[0]) {
            case "ssh-serve" -> {
                try (RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(Path.of(a[1]))) {
                    System.out.println("PORT " + ssh.port + " " + ssh.hostFingerprint + " " + ssh.clientKeyFile);
                    System.out.flush();
                    System.in.readAllBytes();
                }
            }
            case "pull-http" -> {
                long t0 = System.nanoTime();
                try (Hg h = Hg.open(Path.of(a[2]), OpenOptions.defaults().environment(env))) {
                    int n = h.pull().setSource(a[1]).setVerifyReceived(!Boolean.getBoolean("pull.noverify")).call().newNodes().size();
                    System.out.println("pulled " + n + " in " + (System.nanoTime() - t0) / 1_000_000 + " ms");
                }
            }
            case "pull-ssh" -> {
                long t0 = System.nanoTime();
                try (Hg h = Hg.open(Path.of(a[4]), OpenOptions.defaults().environment(env))) {
                    int n = h.pull().setSource("ssh://u@127.0.0.1:" + a[1] + "/" + a[5])
                            .setCredentials(Credentials.sshKey("u", Path.of(a[3]), null,
                                    new SshHostVerification.PinnedFingerprints(Set.of(a[2]))))
                            .call().newNodes().size();
                    System.out.println("pulled " + n + " in " + (System.nanoTime() - t0) / 1_000_000 + " ms");
                }
            }
            default -> throw new IllegalArgumentException(a[0]);
        }
    }
}
