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
package io.github.search5.hg4j.dockerenv;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.SshHostVerification;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Runs against a real OpenSSH sshd (image under {@code src/test/resources/dockerenv}: hg 7.2.6 standard and Rust builds, JRE 21).
 * 
 * <p>Cases 400 and 419: dropped connections and concurrent pushes when our SSH server is started by sshd as a ForceCommand, one
 * process per session.
 */
@Tag("serial")
class OpenSshDockerTest {
    private static Path work;
    private static DockerEnv.Box box;
    private static String ip;
    private static Set<String> fingerprints;
    private static int seq;

    @BeforeAll
    static void up() throws Exception {
        DockerEnv.assume();
        work = DockerEnv.workDir("openssh");
        box = new DockerEnv.Box(EtcConfigDockerTest.IMAGE, new ArrayList<>(DockerEnv.cpMount()), "/usr/sbin/sshd", "-D", "-e");
        ip = box.ip();
        box.sh("ssh-keygen -q -t ed25519 -N '' -f /tmp/k_ed && ssh-keygen -q -t rsa -b 3072 -N '' -f /tmp/k_rsa"
                + " && ssh-keygen -q -t ecdsa -N '' -f /tmp/k_ec && ssh-keygen -q -t ed25519 -N 'open sesame' -f /tmp/k_pw"
                + " && ssh-keygen -q -t rsa -N 'open sesame' -f /tmp/k_rsapw"
                + " && cat /tmp/k_*.pub > /home/hg/.ssh/authorized_keys && chown hg /home/hg/.ssh/authorized_keys"
                + " && chmod 600 /home/hg/.ssh/authorized_keys && cp /etc/ssh/sshd_config.d/hg4j.conf /root/base.conf");
        for (String k : List.of("k_ed", "k_rsa", "k_ec", "k_pw", "k_rsapw")) {
            DockerEnv.ok(DockerEnv.docker("cp", box.name + ":/tmp/" + k, work.resolve(k).toString()));
            Files.setPosixFilePermissions(work.resolve(k), PosixFilePermissions.fromString("rw-------"));
        }
        fingerprints = box.sh("for f in /etc/ssh/ssh_host_*_key.pub; do ssh-keygen -lf $f; done").lines().map(l -> l.split(" ")[1])
                .collect(Collectors.toSet());
        box.sh("su hg -c 'export HGUSER=t; hg init /srv/repo && cd /srv/repo && echo a > a && hg ci -qAm one && echo b > b && hg ci -qAm two'");
        for (int i = 0; i < 100 && DockerEnv.hg(work, "--config", "ui.ssh=" + ssh("k_ed"), "id", url("//srv/repo")).code() != 0; i++) {
            Thread.sleep(200);
        }
    }

    @AfterAll
    static void down() throws Exception {
        if (box != null) {
            box.close();
        }
        if (work != null) {
            DockerEnv.delete(work);
        }
    }

    @BeforeEach
    void defaults() throws Exception {
        configure("");
        box.sh("ln -sfn /opt/hg72/bin/hg /usr/local/bin/hg");
    }

    private static void configure(String extra) throws Exception {
        Files.writeString(work.resolve("extra.conf"), extra);
        DockerEnv.ok(DockerEnv.docker("cp", work.resolve("extra.conf").toString(), box.name + ":/root/extra.conf"));
        box.sh("cat /root/base.conf /root/extra.conf > /etc/ssh/sshd_config.d/hg4j.conf && /usr/sbin/sshd -t && kill -HUP 1");
        Thread.sleep(700);
    }

    private static String ssh(String key) {
        return "ssh -F /dev/null -i " + work.resolve(key) + " -o IdentitiesOnly=yes -o StrictHostKeyChecking=no"
                + " -o UserKnownHostsFile=/dev/null -o LogLevel=ERROR";
    }

    private static String url(String path) {
        return "ssh://hg@" + ip + path;
    }

    private String pull(String key, String passphrase) throws Exception {
        var env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow(ip).build()).build();
        Path dir = work.resolve("local" + (seq++));
        try (Hg h = Hg.init().setDirectory(dir).setOptions(OpenOptions.defaults().environment(env)).call()) {
            h.pull().setSource(url("//srv/repo"))
                    .setCredentials(Credentials.sshKey("hg", work.resolve(key), passphrase == null ? null : passphrase.toCharArray(),
                            new SshHostVerification.PinnedFingerprints(fingerprints)))
                    .setTimeout(Duration.ofSeconds(30)).call();
        }
        return EnvRepos.hg(work, "-R", dir.toString(), "log", "-T", "{node}\\n");
    }

    private static String remoteNodes() throws Exception {
        return box.sh("hg -R /srv/repo --config trusted.users='*' log -T '{node}\\n'");
    }

    @Test
    void clientKeyKindsPassphrasesAndTheRustServer() throws Exception {
        for (String hg : List.of("/opt/hg72/bin/hg", "/opt/hgrust/bin/hg")) {
            box.sh("ln -sfn " + hg + " /usr/local/bin/hg");
            System.out.println("SSH server " + box.sh("su hg -c 'hg version -q; hg debuginstall | grep -i rust'"));
            for (String k : List.of("k_ed", "k_rsa", "k_ec")) {
                assertThat(pull(k, null)).as(hg + " " + k).isEqualTo(remoteNodes());
            }
            for (String k : List.of("k_pw", "k_rsapw")) {
                assertThat(pull(k, "open sesame")).as(hg + " " + k).isEqualTo(remoteNodes());
            }
        }
        for (String wrong : new String[] {null, "wrong"}) {
            assertThatThrownBy(() -> pull("k_pw", wrong)).isInstanceOfSatisfying(HgException.class,
                    e -> System.out.println("SSH passphrase " + wrong + ": " + e.kind() + " " + e.getMessage()));
        }
    }

    @Test
    void restrictedAlgorithms() throws Exception {
        for (String conf : List.of("KexAlgorithms curve25519-sha256\nCiphers chacha20-poly1305@openssh.com\nHostKeyAlgorithms ssh-ed25519\n",
                "KexAlgorithms ecdh-sha2-nistp521\nCiphers aes256-gcm@openssh.com\nHostKeyAlgorithms rsa-sha2-512\n",
                "KexAlgorithms diffie-hellman-group16-sha512\nCiphers aes128-ctr\nMACs hmac-sha2-512-etm@openssh.com\n"
                        + "HostKeyAlgorithms ecdsa-sha2-nistp256\n",
                "KexAlgorithms mlkem768x25519-sha256\n", "KexAlgorithms sntrup761x25519-sha512\n",
                "PubkeyAcceptedAlgorithms rsa-sha2-256\n")) {
            configure(conf);
            String key = conf.startsWith("PubkeyAccepted") ? "k_rsa" : "k_ed";
            String result;
            try {
                result = pull(key, null).equals(remoteNodes()) ? "OK" : "DIFF";
            } catch (HgException e) {
                result = e.kind() + " " + e.getMessage();
            }
            System.out.println("SSH algorithms [" + conf.replace('\n', ' ') + "] " + result);
            if (!conf.startsWith("KexAlgorithms mlkem") && !conf.startsWith("KexAlgorithms sntrup")) {
                assertThat(result).as(conf).isEqualTo("OK");
            }
        }
    }

    @Test
    void maxSessionsForceCommandAndBanner() throws Exception {
        configure("MaxSessions 1\n");
        assertThat(pull("k_ed", null)).isEqualTo(remoteNodes());
        configure("MaxSessions 0\n");
        assertThatThrownBy(() -> pull("k_ed", null)).isInstanceOfSatisfying(HgException.class,
                e -> System.out.println("SSH MaxSessions 0: " + e.kind() + " " + e.getMessage()));
        box.sh("echo 'authorised use only' > /etc/ssh/banner");
        configure("Banner /etc/ssh/banner\n");
        assertThat(pull("k_ed", null)).isEqualTo(remoteNodes());
        configure("ForceCommand echo 'This account is restricted'; exit 1\n");
        assertThatThrownBy(() -> pull("k_ed", null)).isInstanceOfSatisfying(HgException.class,
                e -> System.out.println("SSH restricted: " + e.kind() + " " + e.getMessage()));
        configure("ForceCommand eval \"$SSH_ORIGINAL_COMMAND\"\n");
        assertThat(pull("k_ed", null)).isEqualTo(remoteNodes());
        // the case where a login shell or motd writes to stdout first
        configure("ForceCommand echo 'Welcome to the machine'; echo; eval \"$SSH_ORIGINAL_COMMAND\"\n");
        DockerEnv.Run theirs = DockerEnv.hg(work, "--config", "ui.ssh=" + ssh("k_ed"), "clone", "-U", url("//srv/repo"),
                work.resolve("noise" + (seq++)).toString());
        String ours;
        try {
            ours = pull("k_ed", null).equals(remoteNodes()) ? "OK" : "DIFF";
        } catch (HgException e) {
            ours = e.kind() + " " + e.getMessage();
        }
        System.out.println("SSH stdout noise: hg rc=" + theirs.code() + " " + theirs.all().strip() + " | ours " + ours);
        assertThat(ours.equals("OK")).as(ours).isEqualTo(theirs.code() == 0);
    }

    // ----- our server behind sshd

    private static void ourServer() throws Exception {
        Files.writeString(work.resolve("ourhg"), "#!/bin/sh\nset -- $SSH_ORIGINAL_COMMAND\nexec /opt/java/openjdk/bin/"
                + DockerEnv.probe("stdio \"$3\"") + "\n");
        DockerEnv.ok(DockerEnv.docker("cp", work.resolve("ourhg").toString(), box.name + ":/usr/local/bin/ourhg"));
        box.sh("chmod 755 /usr/local/bin/ourhg");
        configure("ForceCommand /usr/local/bin/ourhg\nMaxStartups 20\n");
    }

    private static String repo(String name) throws Exception {
        box.sh("su hg -c 'export HGUSER=t; hg init /srv/" + name + " && cd /srv/" + name + " && echo a > a && hg ci -qAm one'");
        return "/" + "/srv/" + name;
    }

    private static List<String> push(Path client, String url) {
        return List.of("env", "-i", "PATH=" + System.getenv("PATH"), "HGRCPATH=", "HGPLAIN=1", "HGUSER=t", "LC_ALL=C.UTF-8", "HOME=" + work,
                DockerEnv.HG, "--config", "ui.ssh=" + ssh("k_ed"), "-R", client.toString(), "push", url);
    }

    private Path clientWithCommit(String url, long seed) throws Exception {
        Path c = work.resolve("c" + (seq++));
        EnvRepos.hg(work, "--config", "ui.ssh=" + ssh("k_ed"), "clone", url, c.toString());
        EnvRepos.commit(work, c, "f" + seed, 2000, seed);
        return c;
    }

    @Test
    void concurrentPushesThroughSshdWithOneServerProcessPerSession() throws Exception {
        ourServer();
        String path = repo("race");
        String url = url(path);
        int ok = 0;
        int serverRefused = 0;
        int clientRefused = 0;
        List<String> other = new ArrayList<>();
        int rounds = 20;
        for (int i = 0; i < rounds; i++) {
            Path a = clientWithCommit(url, 1000 + i);
            Path b = clientWithCommit(url, 2000 + i);
            var fa = CompletableFuture.supplyAsync(() -> run(push(a, url)));
            var fb = CompletableFuture.supplyAsync(() -> run(push(b, url)));
            DockerEnv.Run ra = fa.get(120, TimeUnit.SECONDS);
            DockerEnv.Run rb = fb.get(120, TimeUnit.SECONDS);
            int succeeded = (ra.code() == 0 ? 1 : 0) + (rb.code() == 0 ? 1 : 0);
            assertThat(succeeded).as(ra.all() + rb.all()).isEqualTo(1);
            ok++;
            String loser = (ra.code() == 0 ? rb : ra).all();
            if (loser.contains("repository changed while") || loser.contains("changed while")) {
                serverRefused++;
            } else if (loser.contains("push creates new remote head")) {
                clientRefused++;
            } else {
                other.add(loser);
            }
        }
        System.out.println("SSH race rounds=" + ok + " serverRefused=" + serverRefused + " clientRefused=" + clientRefused + " other=" + other);
        assertThat(other).isEmpty();
        assertThat(box.sh("hg -R /srv/race --config trusted.users='*' verify -q; hg -R /srv/race --config trusted.users='*' log -T x"))
                .isEqualTo("x".repeat(rounds + 1));
        assertThat(box.sh("ls /srv/race/.hg /srv/race/.hg/store")).doesNotContain("push-recv").doesNotContain("journal")
                .doesNotContain("lock");
    }

    private static DockerEnv.Run run(List<String> cmd) {
        try {
            return DockerEnv.run(120, cmd);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Push while someone else holds the lock, then the client dies: compares with a real hg server whether the server process ends and what becomes of the repository. */
    private String disconnectWhileWaiting(String name) throws Exception {
        String url = url(repo(name));
        Path c = clientWithCommit(url, 77);
        box.sh("su hg -c 'ln -s elsewhere:1 /srv/" + name + "/.hg/store/lock'");
        Process client = new ProcessBuilder(push(c, url)).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        Thread.sleep(5000);
        assertThat(client.isAlive()).as("잠금을 기다리는 중").isTrue();
        client.descendants().forEach(ProcessHandle::destroyForcibly);
        client.destroyForcibly();
        Thread.sleep(2000);
        String servers = "ps -eo args | grep -c -e 'EnvProbe stdi[o]' -e 'serve --stdi[o]' || true";
        String while1 = box.sh(servers).strip();
        box.sh("rm /srv/" + name + "/.hg/store/lock");
        for (int i = 0; i < 60 && !box.sh(servers).strip().equals("0"); i++) {
            Thread.sleep(500);
        }
        String left = box.sh(servers).strip();
        String log = box.sh("hg -R /srv/" + name + " --config trusted.users='*' log -T x; echo; hg -R /srv/" + name
                + " --config trusted.users='*' verify -q; ls /srv/" + name + "/.hg /srv/" + name + "/.hg/store");
        assertThat(log).doesNotContain("push-recv").doesNotContain("journal\n").doesNotContain("lock");
        return "serversWhileLocked=" + while1 + " serversAfter=" + left + " changesets=" + log.lines().findFirst().orElse("").length();
    }

    @Test
    void clientDisconnectWhileTheServerWaitsForTheLock() throws Exception {
        String theirs = disconnectWhileWaiting("gone-hg");
        ourServer();
        String ours = disconnectWhileWaiting("gone-ours");
        System.out.println("SSH disconnect hg: " + theirs + " | ours: " + ours);
        assertThat(ours).contains("serversAfter=0");
    }
}
