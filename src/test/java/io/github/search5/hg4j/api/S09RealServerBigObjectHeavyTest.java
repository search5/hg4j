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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.SshHostVerification;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Receives a largefile and an LFS object larger than the heap limit (-Xmx256m) from a real {@code hg serve}. hg runs under
 * {@code ulimit -v 4000000} with HOME and caches placed in the test folder.
 */
@Tag("heavy")
class S09RealServerBigObjectHeavyTest {
    private static final String HG = "/usr/bin/hg";
    private static final int MIB = 300;

    private static void hg(Path cwd, Path home, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$@\"", "hg", HG, "--config",
                "extensions.largefiles=", "--config", "extensions.lfs=", "--config", "largefiles.usercache=" + home.resolve("lfuc"),
                "--config", "lfs.usercache=" + home.resolve("lfsuc"), "--config", "lfs.track=size('>100')", "--config", "ui.username=t"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(cwd.toFile()).redirectErrorStream(true)
                .redirectOutput(home.resolve("hg.log").toFile());
        pb.environment().clear();
        pb.environment().putAll(Map.of("PATH", "/usr/bin:/bin", "HGRCPATH", "", "HGPLAIN", "1", "LC_ALL", "C.UTF-8", "HOME",
                home.toString(), "XDG_CACHE_HOME", home.resolve("xdg").toString()));
        Process p = pb.start();
        assertThat(p.waitFor(600, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).as(Files.readString(home.resolve("hg.log"))).isZero();
    }

    private static void randomFile(Path p, long seed) throws Exception {
        Random r = new Random(seed);
        byte[] b = new byte[1 << 20];
        try (OutputStream o = Files.newOutputStream(p)) {
            for (int i = 0; i < MIB; i++) {
                r.nextBytes(b);
                o.write(b);
            }
        }
    }

    private static String digest(String alg, Path p) throws Exception {
        MessageDigest d = MessageDigest.getInstance(alg);
        try (InputStream in = new DigestInputStream(Files.newInputStream(p), d)) {
            in.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(d.digest());
    }

    @Test
    void objectsLargerThanTheHeapAreReceivedFromARealHgServer() throws Exception {
        assumeThat(Files.isExecutable(Path.of(HG))).isTrue();
        assertThat(Runtime.getRuntime().maxMemory()).isLessThan(MIB * (1L << 20));
        Path work = SafeFiles.newTempDir("big-obj-");
        try {
            Path home = Files.createDirectories(work.resolve("home"));
            Files.createDirectories(home.resolve("xdg"));
            Path srv = work.resolve("srv");
            hg(work, home, "init", srv.toString());
            Files.writeString(srv.resolve(".hg/hgrc"), "[extensions]\nlargefiles =\nlfs =\n[largefiles]\nusercache = "
                    + home.resolve("lfuc") + "\n[lfs]\nusercache = " + home.resolve("lfsuc") + "\n");
            randomFile(srv.resolve("big.bin"), 1);
            randomFile(srv.resolve("data.lfs"), 2);
            String sha1 = digest("SHA-1", srv.resolve("big.bin"));
            String oid = digest("SHA-256", srv.resolve("data.lfs"));
            hg(srv, home, "add", "--large", "big.bin");
            hg(srv, home, "add", "--normal", "data.lfs"); // a big file would be added by largefiles as a largefile, hence --normal
            hg(srv, home, "commit", "-m", "one", "-d", "0 0");
            assertThat(srv.resolve(".hg/store/lfs/objects").resolve(oid.substring(0, 2)).resolve(oid.substring(2))).exists();
            SafeFiles.deleteTree(home.resolve("lfuc"));
            SafeFiles.deleteTree(home.resolve("lfsuc"));
            Files.delete(srv.resolve("big.bin"));
            Files.delete(srv.resolve("data.lfs"));
            Path target = work.resolve("t");
            Hg.init().setDirectory(target).call().close();
            HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
            try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, srv, List.of());
                    Hg h = Hg.open(target, OpenOptions.defaults().environment(env))) {
                long started = System.nanoTime();
                var r = h.pull().setSource("http://127.0.0.1:" + serve.port + "/").setFetchObjects(true)
                        .setTimeout(Duration.ofMinutes(10)).call();
                assertThat(r.unfetchedObjects()).isEmpty();
                System.out.println("292: pull of " + MIB + " MiB largefile + LFS from hg serve: "
                        + (System.nanoTime() - started) / 1_000_000 + " ms");
            }
            Path overSsh = work.resolve("t-ssh");
            Hg.init().setDirectory(overSsh).call().close();
            try (RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(work);
                    RemoteFixtures.HgServe lfs = new RemoteFixtures.HgServe(work, srv, List.of());
                    Hg h = Hg.open(overSsh, OpenOptions.defaults().environment(env))) {
                long started = System.nanoTime();
                var r = h.pull().setSource("ssh://u@127.0.0.1:" + ssh.port + "/" + work.relativize(srv))
                        .setCredentials(Credentials.sshKey("u", ssh.clientKeyFile, null,
                                new SshHostVerification.PinnedFingerprints(Set.of(ssh.hostFingerprint))))
                        .setLfsUrl("http://127.0.0.1:" + lfs.port + "/.git/info/lfs").setFetchObjects(true)
                        .setTimeout(Duration.ofMinutes(10)).call();
                assertThat(r.unfetchedObjects()).isEmpty();
                System.out.println("292: same over ssh: " + (System.nanoTime() - started) / 1_000_000 + " ms");
            }
            assertThat(digest("SHA-1", overSsh.resolve(".hg/largefiles").resolve(sha1))).isEqualTo(sha1);
            assertThat(digest("SHA-1", target.resolve(".hg/largefiles").resolve(sha1))).isEqualTo(sha1);
            assertThat(digest("SHA-256", target.resolve(".hg/store/lfs/objects").resolve(oid.substring(0, 2)).resolve(oid.substring(2))))
                    .isEqualTo(oid);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
