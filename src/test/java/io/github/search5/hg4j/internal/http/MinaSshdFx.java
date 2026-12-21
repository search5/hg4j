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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.ssh.MinaSshdAdapter;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import vectors.SafeFiles;

/**
 * Test-only fixture: hosts {@code HgSshServer} through {@link MinaSshdAdapter} on a real MINA SSHD server (public-key authentication only) and creates the
 * {@code ui.ssh} wrapper scripts (in a temporary directory) that a real hg client uses. User {@code writer} may write, {@code reader} is read-only and the only repository name is
 * {@code repo}.
 */
final class MinaSshdFx implements AutoCloseable {
    final Path dir;
    final Path repo;
    final Hg hg;
    final SshServer sshd;
    final MinaSshdAdapter adapter;
    final int port;
    /** {@code ui.ssh} wrapper that connects with the authorized key. */
    final Path wrapper;
    /** Wrapper that connects with a key that is not authorized. */
    final Path strangerWrapper;
    /** Wrapper that connects without any key. */
    final Path noKeyWrapper;

    private MinaSshdFx(Path dir, Path repo, Hg hg, SshServer sshd, MinaSshdAdapter adapter, Path wrapper, Path strangerWrapper, Path noKeyWrapper) {
        this.dir = dir;
        this.repo = repo;
        this.hg = hg;
        this.sshd = sshd;
        this.adapter = adapter;
        this.port = sshd.getPort();
        this.wrapper = wrapper;
        this.strangerWrapper = strangerWrapper;
        this.noKeyWrapper = noKeyWrapper;
    }

    static MinaSshdFx linear(HgServerPolicy policy, HgLimits limits) throws Exception {
        Path repo = S06Scenes.unpack(java.util.Map.of("repo", "W1-linear", "hgrc", ServerFixture.BASE_RC), S06Scenes.repos());
        return open(repo, policy, limits);
    }

    static MinaSshdFx empty() throws Exception {
        Path work = SafeFiles.newTempDir("mina-empty-");
        Path repo = work.resolve("r");
        try {
            ContainerFx.run(S06Scenes.hg(S06Scenes.HG, work, work, List.of("init", repo.toString(), "--config", "format.use-persistent-nodemap=false"), 120),
                    "init");
            Files.writeString(repo.resolve(".hg/hgrc"), ServerFixture.BASE_RC, java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception | Error e) {
            SafeFiles.deleteTree(work);
            throw e;
        }
        return open(repo, HgServerPolicy.defaults(), null);
    }

    static MinaSshdFx big(int mib, boolean pattern, HgLimits limits) throws Exception {
        Path work = SafeFiles.newTempDir("mina-big-");
        Path repo = work.resolve("r");
        try {
            ContainerFx.bigRepo(repo, work, mib, pattern);
        } catch (Exception | Error e) {
            SafeFiles.deleteTree(work);
            throw e;
        }
        return open(repo, HgServerPolicy.defaults(), limits);
    }

    private static KeyPair keyPair() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(256);
        return g.generateKeyPair();
    }

    private static void writeKey(KeyPair kp, Path file) throws Exception {
        try (OutputStream o = Files.newOutputStream(file)) {
            OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(kp, "test", null, o);
        }
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    }

    private static Path script(Path dir, String name, Path key, Path known) throws IOException {
        String keyOpt = key == null ? "" : "-i '" + key + "' ";
        Path s = dir.resolve(name);
        Files.writeString(s, "#!/bin/sh\nexec ssh -F /dev/null " + keyOpt + "-o IdentitiesOnly=yes -o BatchMode=yes -o PreferredAuthentications=publickey"
                + " -o StrictHostKeyChecking=no -o UserKnownHostsFile='" + known + "' -o LogLevel=ERROR -o ConnectTimeout=20 \"$@\"\n",
                StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(s, PosixFilePermissions.fromString("rwx------"));
        return s;
    }

    static MinaSshdFx open(Path repo, HgServerPolicy policy, HgLimits limits) throws Exception {
        Path dir = repo.getParent();
        Hg hg = null;
        SshServer sshd = null;
        try {
            OpenOptions o = OpenOptions.defaults();
            if (limits != null) {
                o = o.environment(HgEnvironment.builder().limits(limits).build());
            }
            hg = Hg.open(repo, o);
            HgSshServer server = HgSshServer.builder(hg, policy).build();
            MinaSshdAdapter adapter = new MinaSshdAdapter((user, path) -> path.equals("repo")
                    ? new MinaSshdAdapter.Target(server, "reader".equals(user)) : null);
            KeyPair allowed = keyPair();
            PublicKey allowedPub = allowed.getPublic();
            KeyPair stranger = keyPair();
            Path ssh = Files.createDirectories(dir.resolve("sshfx"));
            Path allowedFile = ssh.resolve("id_allowed");
            Path strangerFile = ssh.resolve("id_stranger");
            writeKey(allowed, allowedFile);
            writeKey(stranger, strangerFile);
            Path known = ssh.resolve("known_hosts");
            sshd = SshServer.setUpDefaultServer();
            sshd.setHost("127.0.0.1");
            sshd.setPort(0);
            SimpleGeneratorHostKeyProvider hk = new SimpleGeneratorHostKeyProvider(ssh.resolve("hostkey.ser"));
            hk.setAlgorithm("EC");
            hk.setKeySize(256);
            sshd.setKeyPairProvider(hk);
            sshd.setPublickeyAuthenticator((user, key, session) -> KeyUtils.compareKeys(key, allowedPub));
            sshd.setCommandFactory(adapter);
            sshd.start();
            return new MinaSshdFx(dir, repo, hg, sshd, adapter, script(ssh, "ssh-allowed", allowedFile, known),
                    script(ssh, "ssh-stranger", strangerFile, known), script(ssh, "ssh-nokey", null, known));
        } catch (Exception | Error e) {
            if (sshd != null) {
                sshd.stop(true);
            }
            if (hg != null) {
                hg.close();
            }
            SafeFiles.deleteTree(dir);
            throw e;
        }
    }

    String url(String user, String path) {
        return "ssh://" + user + "@127.0.0.1:" + port + "/" + path;
    }

    List<String> sshConfig(Path script) {
        return List.of("--config", "ui.ssh=" + script);
    }

    /** Result of an ssh run: exit code, standard output and standard error. */
    record Raw(int exit, byte[] out, String err) {}

    /** Runs ssh directly (through the wrapper), feeds it standard input and collects standard output, standard error and the exit code. */
    Raw rawSsh(Path script, String user, String command, byte[] stdin) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(script.toString(), "-p", String.valueOf(port), user + "@127.0.0.1", command);
        pb.environment().put("HOME", dir.toString());
        Path errFile = Files.createTempFile(dir, "e", ".txt");
        pb.redirectError(errFile.toFile());
        Process p = pb.start();
        try (OutputStream o = p.getOutputStream()) {
            o.write(stdin);
        } catch (IOException e) {
            // the server may have finished first
        }
        byte[] out = p.getInputStream().readAllBytes();
        if (!p.waitFor(60, TimeUnit.SECONDS)) {
            p.destroyForcibly();
        }
        return new Raw(p.exitValue(), out, Files.readString(errFile, StandardCharsets.ISO_8859_1));
    }

    @Override
    public void close() throws IOException {
        try {
            sshd.stop(true);
        } finally {
            try {
                hg.close();
            } finally {
                SafeFiles.deleteTree(dir);
            }
        }
    }
}
