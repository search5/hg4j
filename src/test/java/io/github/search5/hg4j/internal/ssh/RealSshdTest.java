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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgTransportException;
import io.github.search5.hg4j.model.PullResult;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.SshHostVerification;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import vectors.SafeFiles;

/**
 * Our SSH client against a real OpenSSH {@code sshd} (V27): the sshd of an alpine container runs a real {@code hg serve
 * --stdio}. Skipped unless {@code HG4J_REAL_SSHD=1} is set and docker is available, so it does not run in the default
 * test task. The client is {@code pull} of this library; the expected results come from the real hg in the container
 * and the real hg on the host ({@code verify}, {@code log}).
 */
@Tag("serial")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RealSshdTest {
    private static Path work;
    private static RealSshd sshd;
    private static List<RealSshd.HostKey> hostKeys;
    private static int seq;

    @BeforeAll
    static void up() throws Exception {
        RealSshd.assumeAvailable();
        work = SafeFiles.newTempDir("realsshd-");
        sshd = new RealSshd(work);
        hostKeys = sshd.hostKeys();
        // A small repository with a branch, a subdirectory, a binary file and a rename.
        sshd.sh("export HGUSER=t HGPLAIN=1; mkdir -p /srv/repo && cd /srv/repo && hg init && echo a > a && mkdir d && echo b > d/b"
                + " && head -c 300000 /dev/urandom > bin && hg add -q && hg ci -q -m one -d '1 0'"
                + " && echo more >> a && hg mv d/b d/c && hg ci -q -m two -d '2 0'"
                + " && hg up -q 0 && hg branch -q side && echo s > s && hg add -q s && hg ci -q -m three -d '3 0'", false);
    }

    @AfterAll
    static void down() throws Exception {
        if (sshd != null) {
            sshd.close();
        }
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    // ----- helpers

    private Path lastDir;

    private Hg init() throws Exception {
        AddressPolicy ap = AddressPolicy.builder().allow("127.0.0.1").build();
        Path dir = work.resolve("local" + (seq++));
        lastDir = dir;
        return Hg.init().setDirectory(dir).setOptions(OpenOptions.defaults().environment(HgEnvironment.builder().addressPolicy(ap).build()))
                .call();
    }

    private Credentials key() {
        return Credentials.sshKey("hg", sshd.clientKeyFile, null, pinned());
    }

    private SshHostVerification pinned() {
        return new SshHostVerification.PinnedFingerprints(hostKeys.stream().map(RealSshd.HostKey::sha256).collect(Collectors.toSet()));
    }

    private String url(int port, String path) {
        return "ssh://hg@127.0.0.1:" + port + path;
    }

    private PullResult pull(Hg h, String path) throws Exception {
        return h.pull().setSource(url(sshd.port, path)).setCredentials(key()).setTimeout(Duration.ofSeconds(120)).call();
    }

    private static String nodes(Path repo) throws Exception {
        RealSshd.Run r = RealSshd.hg(repo, "-R", repo.toString(), "log", "-T", "{node} {phase} {branch}\\n");
        assertThat(r.code()).as(r.err()).isZero();
        return r.out();
    }

    private void assertSameAsRemote(Hg h, String remotePath) throws Exception {
        Path repo = lastDir;
        // The pulled changesets came from a publishing server (the default), so they are public here regardless of the
        // phase on the remote side.
        String want = sshd.sh("hg -R " + remotePath + " log -T '{node} public {branch}\\n'", false);
        assertThat(nodes(repo)).isEqualTo(want);
        RealSshd.Run v = RealSshd.hg(repo, "-R", repo.toString(), "verify", "-q");
        assertThat(v.code()).as(v.out() + v.err()).isZero();
    }

    // ----- authentication and basic exchange

    @Test
    @Order(1)
    void keyAuthenticationAndPullThenIncrementalPull() throws Exception {
        try (Hg h = init()) {
            PullResult r = pull(h, "//srv/repo");
            assertThat(r.newNodes()).hasSize(3);
            assertSameAsRemote(h, "/srv/repo");
            // Add a revision on the remote with real hg and pull again: only the new one arrives.
            sshd.sh("export HGUSER=t HGPLAIN=1; cd /srv/repo && hg up -q default && echo three >> a && hg ci -q -m four -d '4 0'", false);
            PullResult r2 = pull(h, "//srv/repo");
            assertThat(r2.newNodes()).hasSize(1);
            assertSameAsRemote(h, "/srv/repo");
            // With nothing new, the pull succeeds with an empty result.
            assertThat(pull(h, "//srv/repo").newNodes()).isEmpty();
        }
    }

    @Test
    @Order(2)
    void passwordIsNeverOfferedAndAnUnknownKeyIsRefused() throws Exception {
        try (Hg h = init()) {
            assertThatThrownBy(() -> h.pull().setSource(url(sshd.port, "//srv/repo"))
                    .setCredentials(Credentials.password("hg", "pw1234".toCharArray())).call()).isInstanceOf(HgTransportException.class);
            assertThatThrownBy(() -> h.pull().setSource(url(sshd.port, "//srv/repo"))
                    .setCredentials(Credentials.sshKey("hg", sshd.wrongKeyFile, null, pinned())).setTimeout(Duration.ofSeconds(60)).call())
                    .isInstanceOf(HgTransportException.class);
            // A wrong user name.
            assertThatThrownBy(() -> h.pull().setSource("ssh://nobody@127.0.0.1:" + sshd.port + "/srv/repo")
                    .setCredentials(Credentials.sshKey("nobody", sshd.clientKeyFile, null, pinned())).setTimeout(Duration.ofSeconds(60)).call())
                    .isInstanceOf(HgTransportException.class);
        }
        String log = sshd.logs();
        assertThat(log).doesNotContain("Accepted password").doesNotContain("Failed password");
    }

    // ----- host key verification

    @Test
    @Order(3)
    void pinnedFingerprintsAndKnownHostsPolicies() throws Exception {
        String hostPort = "[127.0.0.1]:" + sshd.port;
        // Pin one fingerprint per key type; only the fingerprint of the negotiated type passes.
        int passes = 0;
        for (RealSshd.HostKey k : hostKeys) {
            try (Hg h = init()) {
                Credentials c = Credentials.sshKey("hg", sshd.clientKeyFile, null,
                        new SshHostVerification.PinnedFingerprints(Set.of(k.sha256())));
                // The server has several key types, so only the fingerprint of the negotiated type matches: the pull
                // either passes or is rejected, and in both cases the error kind is TRANSPORT.
                try {
                    h.pull().setSource(url(sshd.port, "//srv/repo")).setCredentials(c).setTimeout(Duration.ofSeconds(60)).call();
                    passes++;
                } catch (HgTransportException e) {
                    assertThat(e.kind()).isEqualTo(HgErrorKind.TRANSPORT);
                }
            }
        }
        assertThat(passes).as("협상된 종류의 지문 하나만 통과").isEqualTo(1);
        // A known_hosts listing every key type passes.
        Path good = work.resolve("known_good");
        Files.writeString(good, hostKeys.stream().map(k -> hostPort + " " + k.type() + " " + k.b64() + "\n").collect(Collectors.joining()),
                StandardCharsets.UTF_8);
        try (Hg h = init()) {
            h.pull().setSource(url(sshd.port, "//srv/repo")).setCredentials(
                    Credentials.sshKey("hg", sshd.clientKeyFile, null, new SshHostVerification.KnownHostsFile(good))).setTimeout(Duration.ofSeconds(60)).call();
            assertSameAsRemote(h, "/srv/repo");
        }
        // A hashed known_hosts ({@code ssh-keygen -H}) also passes.
        Path src = work.resolve("known_plain");
        Files.copy(good, src);
        String hashed = sshd.sh("cat > /tmp/kh <<'EOF'\n" + Files.readString(good) + "EOF\nssh-keygen -H -f /tmp/kh >/dev/null 2>&1; cat /tmp/kh", false);
        assertThat(hashed).contains("|1|");
        Path hp = work.resolve("known_hashed");
        Files.writeString(hp, hashed, StandardCharsets.UTF_8);
        try (Hg h = init()) {
            h.pull().setSource(url(sshd.port, "//srv/repo")).setCredentials(
                    Credentials.sshKey("hg", sshd.clientKeyFile, null, new SshHostVerification.KnownHostsFile(hp))).setTimeout(Duration.ofSeconds(60)).call();
        }
        // A line with a different key, an empty file, a missing file and a line for another port are all rejected.
        String other = sshd.freshEd25519();
        Path bad = work.resolve("known_bad");
        Files.writeString(bad, hostPort + " ssh-ed25519 " + other + "\n", StandardCharsets.UTF_8);
        Path empty = work.resolve("known_empty");
        Files.writeString(empty, "", StandardCharsets.UTF_8);
        Path wrongPort = work.resolve("known_port");
        Files.writeString(wrongPort, hostKeys.stream().map(k -> "[127.0.0.1]:1 " + k.type() + " " + k.b64() + "\n").collect(Collectors.joining()),
                StandardCharsets.UTF_8);
        int accepted = acceptedCount();
        for (Path p : List.of(bad, empty, work.resolve("known_missing"), wrongPort)) {
            try (Hg h = init()) {
                assertThatThrownBy(() -> h.pull().setSource(url(sshd.port, "//srv/repo")).setCredentials(
                        Credentials.sshKey("hg", sshd.clientKeyFile, null, new SshHostVerification.KnownHostsFile(p)))
                        .setTimeout(Duration.ofSeconds(60)).call()).as(p.getFileName().toString()).isInstanceOf(HgTransportException.class);
            }
        }
        // A wrong fingerprint is rejected.
        try (Hg h = init()) {
            assertThatThrownBy(() -> h.pull().setSource(url(sshd.port, "//srv/repo")).setCredentials(Credentials.sshKey("hg", sshd.clientKeyFile, null,
                    new SshHostVerification.PinnedFingerprints(Set.of("SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")))).call())
                    .isInstanceOf(HgTransportException.class);
        }
        // A rejected connection never reached the authentication stage (the server log shows no new success).
        assertThat(acceptedCount()).isEqualTo(accepted);
    }

    private int acceptedCount() throws Exception {
        return (int) sshd.logs().lines().filter(l -> l.contains("Accepted publickey")).count();
    }

    // ----- remote command stderr, exit code and channel close

    @Test
    @Order(4)
    void remoteFailuresCarryTheRemoteDiagnostics() throws Exception {
        try (Hg h = init()) {
            // A repository that does not exist: the remote hg writes to the error channel and exits with 255.
            HgException e = catchHg(() -> pull(h, "//srv/nope"));
            assertThat(e).isInstanceOf(HgTransportException.class);
            assertThat(e.kind()).isEqualTo(HgErrorKind.REMOTE_NOT_FOUND);
            assertThat(e.getMessage()).contains("abort: repository /srv/nope not found");
            // A relative path (one slash in the address) is resolved against the home directory.
            sshd.sh("ln -s /srv/repo /home/hg/rel", false);
            assertThat(h.pull().setSource(url(sshd.port, "/rel")).setCredentials(key()).setTimeout(Duration.ofSeconds(60)).call().newNodes())
                    .hasSizeGreaterThan(0);
            // Next, a command name that does not exist on the remote ({@code ui.remotecmd}): the shell exits with 127
            // and writes to the error channel.
        }
        Path dir = lastDir;
        Files.writeString(dir.resolve(".hg/hgrc"), "[ui]\nremotecmd = nohg-here\n", StandardCharsets.UTF_8);
        AddressPolicy ap = AddressPolicy.builder().allow("127.0.0.1").build();
        try (Hg h = Hg.open(dir, OpenOptions.defaults().environment(HgEnvironment.builder().addressPolicy(ap).build()))) {
            HgException e2 = catchHg(() -> pull(h, "//srv/repo"));
            System.out.println("[RealSshd] bad remotecmd: " + e2.getClass().getSimpleName() + " " + e2.kind() + " " + e2.getMessage());
            assertThat(e2).isInstanceOf(HgTransportException.class);
            assertThat(e2.getMessage()).containsIgnoringCase("nohg-here").containsIgnoringCase("not found");
        }
    }

    @Test
    @Order(5)
    void remoteStderrNoiseAndFailingHooks() throws Exception {
        sshd.sh("export HGUSER=t HGPLAIN=1; rm -rf /srv/noisy && hg clone -q /srv/repo /srv/noisy && cd /srv/noisy"
                + " && printf '[hooks]\\npreoutgoing.noise = echo noise-on-stderr >&2\\n' >> .hg/hgrc", false);
        try (Hg h = init()) {
            // Text a hook writes to the error channel does not block the pull, and does not leak into the result
            // either.
            assertThat(pull(h, "//srv/noisy").newNodes()).hasSize(4);
            assertSameAsRemote(h, "/srv/noisy");
        }
        sshd.sh("cd /srv/noisy && printf '[hooks]\\npreoutgoing.fail = echo refused-by-hook >&2; false\\n' >> .hg/hgrc", false);
        try (Hg h = init()) {
            HgException e = catchHg(() -> pull(h, "//srv/noisy"));
            System.out.println("[RealSshd] failing preoutgoing: " + e.getClass().getSimpleName() + " " + e.kind() + " " + e.getMessage());
            assertThat(e.getMessage()).contains("refused-by-hook");
            // Nothing was pulled in.
            assertThat(nodes(lastDir)).isEmpty();
        }
    }

    // ----- large data flow, slow connection, mid-transfer disconnect

    private static final int BIG_MIB = 24;

    private void makeBig(String path) throws Exception {
        sshd.sh("export HGUSER=t HGPLAIN=1; rm -rf " + path + " && mkdir -p " + path + " && cd " + path + " && hg init && head -c " + (BIG_MIB << 20)
                + " /dev/urandom > big && echo x > small && hg add -q && hg ci -q -m big -d '1 0'", false);
    }

    private String remoteSha(String file) throws Exception {
        return sshd.sh("sha256sum " + file, false).split(" ")[0];
    }

    private String localSha(Path file) throws Exception {
        RealSshd.Run r = RealSshd.run(List.of("sha256sum", file.toString()), null, 120);
        return r.out().split(" ")[0];
    }

    @Test
    @Order(6)
    void aLargeFileFlowsThroughTheChannel() throws Exception {
        makeBig("/srv/big");
        try (Hg h = init()) {
            long t0 = System.nanoTime();
            assertThat(pull(h, "//srv/big").newNodes()).hasSize(1);
            System.out.println("[RealSshd] " + BIG_MIB + " MiB pull: " + Duration.ofNanos(System.nanoTime() - t0).toMillis() + " ms");
            assertSameAsRemote(h, "/srv/big");
            // The host hg reads the content, and it equals the file in the container.
            Path out = work.resolve("big.out");
            RealSshd.Run r = RealSshd.hg(lastDir, "--cwd", lastDir.toString(), "cat", "-r", "0", "-o", out.toString(), "big");
            assertThat(r.code()).as(r.err()).isZero();
            assertThat(localSha(out)).isEqualTo(remoteSha("/srv/big/big"));
            Files.delete(out);
        }
    }

    @Test
    @Order(6)
    void streamCloneOverTheRealChannel() throws Exception {
        try (Hg h = init()) {
            PullResult r = h.pull().setSource(url(sshd.port, "//srv/repo")).setCredentials(key()).setStream(true)
                    .setTimeout(Duration.ofSeconds(120)).call();
            System.out.println("[RealSshd] stream clone: newNodes=" + r.newNodes().size());
            assertSameAsRemote(h, "/srv/repo");
        }
    }

    @Test
    @Order(7)
    void aSlowConnectionStillCompletes() throws Exception {
        makeBig("/srv/big");
        try (TcpProxy p = new TcpProxy(sshd.port, 3L << 20, -1, -1); Hg h = init()) {
            long t0 = System.nanoTime();
            PullResult r = h.pull().setSource(url(p.port, "//srv/big")).setCredentials(key()).setTimeout(Duration.ofSeconds(120)).call();
            long ms = Duration.ofNanos(System.nanoTime() - t0).toMillis();
            System.out.println("[RealSshd] 3 MiB/s pull: " + ms + " ms");
            assertThat(r.newNodes()).hasSize(1);
            assertThat(ms).as("늦춘 연결이 실제로 느렸다").isGreaterThan(3000);
            assertSameAsRemote(h, "/srv/big");
        }
    }

    @Test
    @Order(8)
    void aConnectionCutMidTransferLeavesNothingAndARetryWorks() throws Exception {
        makeBig("/srv/big");
        try (Hg h = init()) {
            try (TcpProxy p = new TcpProxy(sshd.port, 0, 4L << 20, -1)) {
                long t0 = System.nanoTime();
                HgException e = catchHg(() -> h.pull().setSource(url(p.port, "//srv/big")).setCredentials(key()).setTimeout(Duration.ofSeconds(120)).call());
                System.out.println("[RealSshd] cut: " + e.getClass().getSimpleName() + " " + e.kind() + " " + e.getMessage() + " after "
                        + Duration.ofNanos(System.nanoTime() - t0).toMillis() + " ms");
                // A truncated bundle surfaces as a format error (BAD_BUNDLE, the same condition as hg's {@code abort:
                // stream ended unexpectedly}).
                assertThat(e).isInstanceOf(HgException.class);
                assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(60));
            }
            // No half-received revision remains: the repository is empty and {@code verify} passes.
            assertThat(nodes(lastDir)).isEmpty();
            RealSshd.Run v = RealSshd.hg(lastDir, "-R", lastDir.toString(), "verify", "-q");
            assertThat(v.code()).as(v.out() + v.err()).isZero();
            // Pulling again works.
            assertThat(pull(h, "//srv/big").newNodes()).hasSize(1);
            assertSameAsRemote(h, "/srv/big");
        }
    }

    @Test
    @Order(9)
    void aStalledConnectionIsEndedByTheDeadline() throws Exception {
        makeBig("/srv/big");
        try (TcpProxy p = new TcpProxy(sshd.port, 0, -1, 2L << 20); Hg h = init()) {
            long t0 = System.nanoTime();
            HgException e = catchHg(() -> h.pull().setSource(url(p.port, "//srv/big")).setCredentials(key()).setTimeout(Duration.ofSeconds(8)).call());
            System.out.println("[RealSshd] stall: " + e.getClass().getSimpleName() + " " + e.kind() + " after "
                    + Duration.ofNanos(System.nanoTime() - t0).toMillis() + " ms");
            assertThat(e).isInstanceOf(HgCancelledException.class);
            assertThat(e.kind()).isEqualTo(HgErrorKind.TIMEOUT);
            assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(40));
            assertThat(nodes(lastDir)).isEmpty();
        }
    }

    @Test
    @Order(10)
    void theRemoteHgKilledMidTransferEndsTheChannelWithAnError() throws Exception {
        makeBig("/srv/big");
        try (TcpProxy p = new TcpProxy(sshd.port, 2L << 20, -1, -1); Hg h = init()) {
            Thread killer = new Thread(() -> {
                try {
                    while (p.down.get() < (3L << 20)) {
                        Thread.sleep(50);
                    }
                    sshd.exec("pkill -f 'serve --stdio'");
                } catch (Exception e) {
                    // The test fails on its assertions instead.
                }
            });
            killer.setDaemon(true);
            killer.start();
            long t0 = System.nanoTime();
            HgException e = catchHg(() -> h.pull().setSource(url(p.port, "//srv/big")).setCredentials(key()).setTimeout(Duration.ofSeconds(120)).call());
            System.out.println("[RealSshd] remote hg killed: " + e.getClass().getSimpleName() + " " + e.kind() + " " + e.getMessage() + " after "
                    + Duration.ofNanos(System.nanoTime() - t0).toMillis() + " ms");
            assertThat(e).isInstanceOf(HgException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(60));
            assertThat(nodes(lastDir)).isEmpty();
        }
    }

    @Test
    @Order(11)
    void aLargefileObjectIsFetchedThroughTheRealSshd() throws Exception {
        sshd.sh("export HGUSER=t HGPLAIN=1; rm -rf /srv/lf && mkdir -p /srv/lf && cd /srv/lf && hg init && printf '[extensions]\\nlargefiles =\\n' > .hg/hgrc"
                + " && head -c 67108864 /dev/urandom > lfbig && echo s > small && hg add -q --large lfbig && hg add -q small && hg ci -q -m lf -d '1 0'", false);
        String sha = sshd.sh("sha256sum /srv/lf/lfbig", false).split(" ")[0];
        String oid = sshd.sh("ls /srv/lf/.hg/largefiles | grep -E '^[0-9a-f]{40}$'", false).strip();
        try (Hg h = init()) {
            PullResult r = h.pull().setSource(url(sshd.port, "//srv/lf")).setCredentials(key()).setFetchObjects(true)
                    .setTimeout(Duration.ofSeconds(300)).call();
            System.out.println("[RealSshd] largefiles: newNodes=" + r.newNodes().size() + " unfetched=" + r.unfetchedObjects());
            assertThat(r.unfetchedObjects()).isEmpty();
        }
        Path obj = lastDir.resolve(".hg/largefiles").resolve(oid);
        assertThat(obj).exists();
        assertThat(localSha(obj)).isEqualTo(sha);
    }

    private interface Thrower {
        void run() throws Exception;
    }

    private static HgException catchHg(Thrower t) {
        try {
            t.run();
        } catch (HgException e) {
            return e;
        } catch (Exception e) {
            throw new AssertionError("Hg 오류가 아님: " + e, e);
        }
        throw new AssertionError("실패해야 하는데 성공");
    }
}
