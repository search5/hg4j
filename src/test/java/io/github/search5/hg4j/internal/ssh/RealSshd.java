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

import static org.assertj.core.api.Assumptions.assumeThat;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter;

/**
 * Test helper that starts a real OpenSSH {@code sshd} in a container (V27). It is used only when the environment
 * variable {@code HG4J_REAL_SSHD=1} is set and {@code docker} is present; otherwise the test is skipped through a JUnit
 * assumption. The image is built once from {@code src/test/resources/realsshd/Dockerfile} (alpine with openssh and
 * mercurial) under the name {@link #IMAGE}, and on close only containers created by this object (names starting with
 * {@code hg4j-v27-}) are removed. The port is opened only on 127.0.0.1, at a random high port. Inside the container the
 * user is {@code hg} (password {@code pw1234}) and repositories live under {@code /srv}.
 */
final class RealSshd implements AutoCloseable {
    static final String IMAGE = "hg4j-v27-sshd:1";
    static final String HG = "/usr/bin/hg";

    final String name = "hg4j-v27-" + Long.toHexString(System.nanoTime());
    final int port;
    final Path work;
    final Path clientKeyFile;
    final Path wrongKeyFile;

    record Run(int code, String out, String err) {}

    /** Skips the test when the environment does not match. */
    static void assumeAvailable() {
        assumeThat("1".equals(System.getenv("HG4J_REAL_SSHD"))).as("HG4J_REAL_SSHD=1 이 아님").isTrue();
        assumeThat(Files.isExecutable(Path.of("/usr/bin/docker"))).as("docker 없음").isTrue();
        assumeThat(Files.isExecutable(Path.of(HG))).as("호스트 hg 없음").isTrue();
        try {
            assumeThat(run(List.of("docker", "version", "--format", "{{.Server.Version}}"), null, 30).code()).as("docker 데몬 없음").isZero();
        } catch (IOException | InterruptedException e) {
            assumeThat(false).as("docker 실행 불가: " + e).isTrue();
        }
    }

    static Run run(List<String> cmd, byte[] stdin, int timeoutSeconds) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        Path o = Files.createTempFile("rsshd-o", ".txt");
        Path e = Files.createTempFile("rsshd-e", ".txt");
        try {
            pb.redirectOutput(o.toFile());
            pb.redirectError(e.toFile());
            if (stdin == null) {
                pb.redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")));
            }
            Process p = pb.start();
            if (stdin != null) {
                try (OutputStream in = p.getOutputStream()) {
                    in.write(stdin);
                }
            }
            if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                p.waitFor(10, TimeUnit.SECONDS);
                return new Run(-1, Files.readString(o, StandardCharsets.UTF_8), "TIMEOUT");
            }
            return new Run(p.exitValue(), Files.readString(o, StandardCharsets.UTF_8), Files.readString(e, StandardCharsets.UTF_8));
        } finally {
            Files.deleteIfExists(o);
            Files.deleteIfExists(e);
        }
    }

    RealSshd(Path work) throws Exception {
        this.work = work;
        if (run(List.of("docker", "image", "inspect", IMAGE), null, 30).code() != 0) {
            Run b = run(List.of("docker", "build", "-q", "-t", IMAGE, Path.of("src/test/resources/realsshd").toAbsolutePath().toString()), null, 900);
            if (b.code() != 0) {
                throw new IllegalStateException("이미지 만들기 실패: " + b.err());
            }
        }
        Run r = run(List.of("docker", "run", "-d", "--name", name, "-p", "127.0.0.1::22", IMAGE), null, 120);
        if (r.code() != 0) {
            throw new IllegalStateException("컨테이너 실행 실패: " + r.err());
        }
        Run pr = run(List.of("docker", "port", name, "22/tcp"), null, 30);
        String line = pr.out().lines().filter(l -> l.startsWith("127.0.0.1:")).findFirst().orElseThrow();
        port = Integer.parseInt(line.substring(line.lastIndexOf(':') + 1));
        clientKeyFile = work.resolve("client_key");
        wrongKeyFile = work.resolve("wrong_key");
        KeyPair good = newKey(clientKeyFile);
        newKey(wrongKeyFile);
        sh("printf '%s\\n' '" + PublicKeyEntry.toString(good.getPublic()) + "' > /home/hg/.ssh/authorized_keys"
                + " && chown hg:hg /home/hg/.ssh/authorized_keys && chmod 600 /home/hg/.ssh/authorized_keys", true);
        // Wait up to 30 seconds until sshd accepts connections.
        long end = System.nanoTime() + 30_000_000_000L;
        while (true) {
            try (java.net.Socket s = new java.net.Socket()) {
                s.connect(new java.net.InetSocketAddress("127.0.0.1", port), 1000);
                s.setSoTimeout(2000);
                byte[] b = new byte[4];
                if (s.getInputStream().read(b) == 4 && new String(b, StandardCharsets.ISO_8859_1).equals("SSH-")) {
                    break;
                }
            } catch (IOException e) {
                // Not up yet.
            }
            if (System.nanoTime() > end) {
                throw new IllegalStateException("sshd 가 안 뜸: " + run(List.of("docker", "logs", name), null, 30).err());
            }
            Thread.sleep(200);
        }
    }

    private static KeyPair newKey(Path file) throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(256);
        KeyPair k = g.generateKeyPair();
        try (OutputStream o = Files.newOutputStream(file)) {
            OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(k, "test", null, o);
        }
        return k;
    }

    /**
     * Runs {@code sh -c} in the container (as user hg by default, or as root when {@code root} is true). Throws on
     * failure.
     */
    String sh(String script, boolean root) throws Exception {
        List<String> c = new ArrayList<>(List.of("docker", "exec"));
        if (!root) {
            c.addAll(List.of("-u", "hg"));
        }
        c.addAll(List.of(name, "sh", "-c", script));
        Run r = run(c, null, 1800);
        if (r.code() != 0) {
            throw new IllegalStateException("컨테이너 명령 실패(" + r.code() + "): " + script + "\n" + r.out() + r.err());
        }
        return r.out();
    }

    /** Runs as user hg in the container and returns the result as is; it does not throw on failure. */
    Run exec(String script) throws Exception {
        return run(List.of("docker", "exec", "-u", "hg", name, "sh", "-c", script), null, 1800);
    }

    String logs() throws Exception {
        Run r = run(List.of("docker", "logs", name), null, 60);
        return r.out() + r.err();
    }

    /** Runs the host hg (black box, with a 4 GB ulimit). */
    static Run hg(Path cwd, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("env", "-i", "PATH=" + System.getenv("PATH"), "HGRCPATH=", "HGPLAIN=1", "HGUSER=t", "LC_ALL=C",
                "HOME=" + cwd, "bash", "-c", "ulimit -v 4000000; exec \"$@\"", "x", HG));
        cmd.addAll(List.of(args));
        return run(cmd, null, 900);
    }

    /**
     * A host key inside the container: for each key type, the public key line (type and base64) and the SHA256
     * fingerprint.
     */
    record HostKey(String type, String b64, String sha256) {}

    List<HostKey> hostKeys() throws Exception {
        List<HostKey> out = new ArrayList<>();
        for (String t : List.of("ed25519", "ecdsa", "rsa")) {
            String pub = sh("cat /etc/ssh/ssh_host_" + t + "_key.pub", true).strip();
            String[] w = pub.split(" ");
            String fp = sh("ssh-keygen -lf /etc/ssh/ssh_host_" + t + "_key.pub", true).split(" ")[1];
            out.add(new HostKey(w[0], w[1], fp));
        }
        return out;
    }

    /**
     * A new ed25519 public key, used to build a known_hosts line holding the wrong host key (a different key of the
     * same type rather than a fresh key of another type).
     */
    String freshEd25519() throws Exception {
        sh("rm -f /tmp/other && ssh-keygen -q -t ed25519 -N '' -f /tmp/other", true);
        return sh("cat /tmp/other.pub", true).strip().split(" ")[1];
    }

    @Override
    public void close() {
        try {
            run(List.of("docker", "rm", "-f", name), null, 60);
        } catch (IOException | InterruptedException e) {
            // A cleanup failure is checked afterwards with docker ps in the report.
        }
    }
}
