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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgAddressRejectedException;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgTransportException;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.SshHostVerification;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** Implementation tests for the SSH source: R-15, R-116 (unbounded banner), R-115 (deadline for an unresponsive remote), R-25 (key authentication only) and R-30 (host check). */
class S08SshRulesTest {
    private Path work;

    @BeforeEach
    void setUp() throws Exception {
        RepoBundle repos = Vectors.bundle("S08", "repos.tar.xz");
        work = SafeFiles.newTempDir("s08ssh-");
        S08VectorTest.copyTree(repos.master().resolve("empty"), work.resolve("dst"));
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(work);
    }

    private Hg open(boolean allowLoopback) throws Exception {
        return open(allowLoopback, null);
    }

    private Hg open(boolean allowLoopback, HgLimits limits) throws Exception {
        AddressPolicy.Builder ap = AddressPolicy.builder();
        if (allowLoopback) {
            ap.allow("127.0.0.1");
        }
        return Hg.open(work.resolve("dst"), OpenOptions.defaults().environment((limits == null ? HgEnvironment.builder().addressPolicy(ap.build()) : HgEnvironment.builder().addressPolicy(ap.build()).limits(limits)).build()));
    }

    private static Credentials key(RemoteFixtures.SshHg ssh) {
        return Credentials.sshKey("u", ssh.clientKeyFile, null, new SshHostVerification.PinnedFingerprints(Set.of(ssh.hostFingerprint)));
    }

    @Test
    void anEndlessBannerStopsAtTheLimit() throws Exception {
        try (RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(work, (cmd, in, out, err) -> {
            // sending line by line would create one SSH packet per line (about 27,000) and exceeded the deadline under load, so send 64 KiB at a time
            byte[] block = "Welcome to the server, enjoy your stay\n".repeat(1680).getBytes(StandardCharsets.UTF_8);
            while (true) {
                out.write(block);
                out.flush();
            }
        }); Hg h = open(true, HgLimits.builder().readTimeout(Duration.ofSeconds(110)).build())) {
            // the limit on the banner before the answer is 1 MiB regardless of configuration; leave generous room so the connection-check deadline (readTimeout) is not hit first
            long t0 = System.nanoTime();
            assertThatThrownBy(() -> h.pull().setSource("ssh://u@127.0.0.1:" + ssh.port + "/repo").setCredentials(key(ssh))
                    .setTimeout(Duration.ofSeconds(100)).call())
                    .isInstanceOf(HgLimitException.class).hasMessageContaining("too much before its answer");
            // the time bounds are generous so they are less sensitive to load (45 seconds was once needed at a load average of 4). An implementation that waits forever
            // is cut off by the 100-second deadline above (the handshake deadline R-16b is raised to 110 seconds) with HgCancelledException(TIMEOUT), failing the HgLimitException assertion
            assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(120));
        }
    }

    /** Answers hello after a banner of {@code lines} lines of 64 bytes each (including the trailing newline). */
    private Throwable pullAfterBanner(int lines) throws Exception {
        byte[] line = ("x".repeat(63) + "\n").getBytes(StandardCharsets.UTF_8);
        try (RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(work, (cmd, in, out, err) -> {
            java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
            for (int i = 0; i < lines; i++) {
                all.writeBytes(line);
            }
            all.writeBytes("21\ncapabilities: lookup\n1\n\n".getBytes(StandardCharsets.UTF_8));
            out.write(all.toByteArray());
            out.flush();
        }); Hg h = open(true)) {
            return org.assertj.core.api.Assertions.catchThrowable(() -> h.pull()
                    .setSource("ssh://u@127.0.0.1:" + ssh.port + "/repo").setCredentials(key(ssh)).setTimeout(Duration.ofSeconds(100)).call());
        }
    }

    /** Banner noise before the answer is accepted up to 1 MiB in total (boundary included); beyond that it throws {@code HgLimitException}. */
    @Test
    void bannerNoiseUpToOneMiBIsSkippedAndMoreIsALimitError() throws Exception {
        assertThatThrownBy(() -> {
            throw pullAfterBanner((1 << 20) / 64 + 1);
        }).isInstanceOf(HgLimitException.class).hasMessageContaining("too much before its answer");
        Throwable within = pullAfterBanner((1 << 20) / 64);
        // hello was read past the noise, so this is not a limit error (the fake remote does not answer anything after it, so the call ends with a different transport error)
        assertThat(within).isInstanceOf(HgTransportException.class);
        assertThat(within.getMessage()).doesNotContain("too much before its answer").doesNotContain("no suitable response");
    }

    @Test
    void aSilentRemoteIsEndedByTheDeadline() throws Exception {
        try (RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(work, (cmd, in, out, err) -> {
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }); Hg h = open(true)) {
            long t0 = System.nanoTime();
            assertThatThrownBy(() -> h.pull().setSource("ssh://u@127.0.0.1:" + ssh.port + "/repo").setCredentials(key(ssh))
                    .setTimeout(Duration.ofSeconds(2)).call()).isInstanceOf(HgCancelledException.class)
                    .satisfies(e -> assertThat(((HgCancelledException) e).kind()).isEqualTo(HgErrorKind.TIMEOUT));
            assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(15));
        }
    }

    @Test
    void withoutAKeyOrWithAWrongHostKeyNothingIsSent() throws Exception {
        try (RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(work, (cmd, in, out, err) -> {
            throw new java.io.IOException("must not run");
        }); Hg h = open(true)) {
            // without a key (the password is not handed to SSH)
            assertThatThrownBy(() -> h.pull().setSource("ssh://u@127.0.0.1:" + ssh.port + "/repo")
                    .setCredentials(Credentials.password("u", "pw".toCharArray())).call()).isInstanceOf(HgTransportException.class);
            // wrong server key fingerprint
            assertThatThrownBy(() -> h.pull().setSource("ssh://u@127.0.0.1:" + ssh.port + "/repo")
                    .setCredentials(Credentials.sshKey("u", ssh.clientKeyFile, null,
                            new SshHostVerification.PinnedFingerprints(Set.of("SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"))))
                    .call()).isInstanceOf(HgTransportException.class);
        }
    }

    @Test
    void sshHostsAreCheckedLikeHttpHosts() throws Exception {
        try (Hg h = open(false)) {
            assertThatThrownBy(() -> h.pull().setSource("ssh://u@127.0.0.1:2222/repo").call())
                    .isInstanceOf(HgAddressRejectedException.class);
            assertThatThrownBy(() -> h.pull().setSource("ssh://u@[::1]/repo").call()).isInstanceOf(HgAddressRejectedException.class);
        }
    }
}
