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

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.ssh.SshBridge;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.LfsServing;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Exchange tests that drive a real hg client (the standard 7.2 build with the largefiles and lfs extensions enabled)
 * against this server (HTTP through {@code MiniContainer}, SSH through {@code SshBridge}): largefiles and LFS files
 * are pushed, then cloned and pulled back (S09 section 12: clone/push/pull over HTTP, SSH push with {@code lfs.url},
 * largefiles push/clone over HTTP and SSH).
 *
 * <p>Each scenario checks that the client output contains no error or traceback and that the objects land in the
 * server repository. LFS objects do not travel over SSH (L-39), so the SSH LFS cases also open the same repository
 * over HTTP and hand that address to the client as {@code lfs.url}.
 *
 * <p>The environment variable {@code S09_HG=<path to hg>} switches the client to the Rust build.
 */
class S09ClientExchangeTest {
    private static final String SERVER_RC = "[web]\nallow-push = *\npush_ssl = false\n[format]\nuse-persistent-nodemap = false\n"
            + "[storage]\nrevlog.persistent-nodemap.slow-path = allow\n";

    private static S06Scenes.Run hg(Path home, Path cwd, List<String> extra, String... args) throws Exception {
        List<String> a = new ArrayList<>(List.of("--traceback", "--config", "format.use-persistent-nodemap=false", "--config",
                "storage.revlog.persistent-nodemap.slow-path=allow", "--config", "extensions.largefiles=", "--config", "extensions.lfs=",
                "--config", "lfs.track=size('>100')"));
        a.addAll(extra);
        a.addAll(Arrays.asList(args));
        return S06Scenes.hg(System.getenv("S09_HG") != null ? System.getenv("S09_HG") : S06Scenes.HG, home, cwd, a, 300);
    }

    private static S06Scenes.Run ok(S06Scenes.Run r, String what) {
        assertThat(r.code()).as(what + "\n" + r.out() + r.err()).isZero();
        assertThat(r.out() + r.err()).as(what).doesNotContain("Traceback").doesNotContain("abort:");
        return r;
    }

    private static byte[] random(int n, long seed) {
        byte[] b = new byte[n];
        new Random(seed).nextBytes(b);
        return b;
    }

    /** Creates the server repository with a real {@code hg init} and writes its hgrc. */
    private static Path serverRepo(Path work, String extraRc) throws Exception {
        Path repo = work.resolve("srv");
        ok(S06Scenes.hg(S06Scenes.HG, work, null, List.of("--config", "format.use-persistent-nodemap=false", "init", repo.toString()), 60), "init");
        Files.writeString(repo.resolve(".hg/hgrc"), SERVER_RC + extraRc);
        return repo;
    }

    private interface Remote extends AutoCloseable {
        String url();

        int port();

        List<String> config();

        @Override
        void close();
    }

    private static Remote http(Hg hg, HgServerPolicy policy, LfsServing lfs) throws Exception {
        MiniContainer c = new MiniContainer((req, res) -> HgHttpServer.builder(hg, policy).enforceWebPermissions(true).lfsServing(lfs)
                .remoteUser(r -> "alice").build().service(req, res));
        return new Remote() {
            public String url() {
                return "http://127.0.0.1:" + c.port() + "/";
            }

            public int port() {
                return c.port();
            }

            public List<String> config() {
                return List.of();
            }

            public void close() {
                c.close();
            }
        };
    }

    private static Remote ssh(Hg hg, Path work, HgServerPolicy policy, LfsServing lfs) throws Exception {
        SshBridge b = new SshBridge(hg, java.util.Map.of(), work, true, policy).lfsServing(lfs);
        return new Remote() {
            public String url() {
                return "ssh://u@h/repo";
            }

            public int port() {
                return -1;
            }

            public List<String> config() {
                return List.of("--config", "ui.ssh=" + b.uiSsh(), "--config", "ui.remotecmd=hg");
            }

            public void close() {
                b.close();
            }
        };
    }

    private static HgServerPolicy policy() {
        return HgServerPolicy.builder().hooks(HgHooks.builder().build()).build();
    }

    private static void largefilesRoundTrip(boolean overHttp) throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        Path work = SafeFiles.newTempDir("s09ex-");
        try {
            Path srv = serverRepo(work, "[extensions]\nlargefiles =\n");
            Path home = Files.createDirectories(work.resolve("home"));
            byte[] v1 = random(3 << 20, 1);
            byte[] v2 = random(2 << 20, 2);
            try (Hg hg = Hg.open(srv); Remote remote = overHttp ? http(hg, policy(), LfsServing.FOLLOW_CONFIG) : ssh(hg, work, policy(), LfsServing.FOLLOW_CONFIG)) {
                String url = remote.url();
                List<String> cfg = remote.config();
                Path a = work.resolve("a");
                ok(hg(home, work, cfg, "init", a.toString()), "init a");
                Files.write(a.resolve("big.bin"), v1);
                Files.writeString(a.resolve("small.txt"), "small\n");
                ok(hg(home, a, cfg, "-R", a.toString(), "add", "--large", "big.bin"), "add large");
                ok(hg(home, a, cfg, "-R", a.toString(), "add", "small.txt"), "add");
                ok(hg(home, a, cfg, "-R", a.toString(), "commit", "-m", "one"), "commit");
                ok(hg(home, a, cfg, "-R", a.toString(), "push", url), "push");
                assertThat(Files.readAllBytes(srv.resolve(".hg/largefiles").resolve(S09Support.sha1(v1)))).isEqualTo(v1);
                assertThat(S09Support.requires(srv)).contains("largefiles");

                Path b = work.resolve("b");
                ok(hg(home, work, cfg, "clone", url, b.toString()), "clone");
                assertThat(Files.readAllBytes(b.resolve("big.bin"))).as("clone 으로 받은 largefile").isEqualTo(v1);

                Files.write(a.resolve("big.bin"), v2);
                ok(hg(home, a, cfg, "-R", a.toString(), "commit", "-m", "two"), "commit two");
                ok(hg(home, a, cfg, "-R", a.toString(), "push", url), "push two");
                assertThat(Files.readAllBytes(srv.resolve(".hg/largefiles").resolve(S09Support.sha1(v2)))).isEqualTo(v2);
                ok(hg(home, b, cfg, "-R", b.toString(), "pull", "-u", url), "pull -u");
                assertThat(Files.readAllBytes(b.resolve("big.bin"))).as("pull 로 받은 largefile").isEqualTo(v2);
            }
            S06Scenes.Run v = S06Scenes.hg(S06Scenes.HG, home, null, List.of("-R", srv.toString(), "verify", "-q", "--config", "extensions.largefiles="), 120);
            assertThat(v.code()).as(v.out() + v.err()).isZero();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void largefilesPushCloneAndPullOverHttp() throws Exception {
        largefilesRoundTrip(true);
    }

    @Test
    void largefilesPushCloneAndPullOverSsh() throws Exception {
        largefilesRoundTrip(false);
    }

    private static void lfsRoundTrip(boolean sshForChangesets) throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        Path work = SafeFiles.newTempDir("s09lfs-");
        try {
            Path srv = serverRepo(work, "[extensions]\nlfs =\n");
            Path home = Files.createDirectories(work.resolve("home"));
            byte[] v1 = random(1 << 20, 11);
            byte[] v2 = random(300_000, 12);
            try (Hg hg = Hg.open(srv); Remote web = http(hg, policy(), LfsServing.FOLLOW_CONFIG);
                    Remote main = sshForChangesets ? ssh(hg, work, policy(), LfsServing.FOLLOW_CONFIG) : web) {
                String url = main.url();
                List<String> cfg = new ArrayList<>(main.config());
                if (sshForChangesets) {
                    cfg.addAll(List.of("--config", "lfs.url=" + web.url() + ".git/info/lfs"));
                }
                Path a = work.resolve("a");
                ok(hg(home, work, cfg, "init", a.toString()), "init a");
                Files.write(a.resolve("data.bin"), v1);
                Files.writeString(a.resolve("note.txt"), "tiny\n");
                ok(hg(home, a, cfg, "-R", a.toString(), "add", "data.bin", "note.txt"), "add");
                ok(hg(home, a, cfg, "-R", a.toString(), "commit", "-m", "one"), "commit");
                ok(hg(home, a, cfg, "-R", a.toString(), "push", url), "push");
                assertThat(Files.readAllBytes(S09Support.objectFile(srv, S09Support.oid(v1)))).isEqualTo(v1);
                assertThat(S09Support.requires(srv)).contains("lfs");

                Path b = work.resolve("b");
                ok(hg(home, work, cfg, "clone", url, b.toString()), "clone");
                assertThat(Files.readAllBytes(b.resolve("data.bin"))).as("clone 으로 받은 LFS 파일").isEqualTo(v1);

                Files.write(a.resolve("data.bin"), v2);
                ok(hg(home, a, cfg, "-R", a.toString(), "commit", "-m", "two"), "commit two");
                ok(hg(home, a, cfg, "-R", a.toString(), "push", url), "push two");
                ok(hg(home, b, cfg, "-R", b.toString(), "pull", "-u", url), "pull -u");
                assertThat(Files.readAllBytes(b.resolve("data.bin"))).as("pull 로 받은 LFS 파일").isEqualTo(v2);

                // A LFS revision carrying copy metadata, and content starting with \1\n: the server still accepts it when the node is recomputed from the object content and header
                ok(hg(home, a, cfg, "-R", a.toString(), "copy", "data.bin", "copied.bin"), "copy");
                byte[] odd = new byte[400];
                java.util.Arrays.fill(odd, (byte) 'z');
                odd[0] = 1;
                odd[1] = '\n';
                Files.write(a.resolve("odd.bin"), odd);
                ok(hg(home, a, cfg, "-R", a.toString(), "add", "odd.bin"), "add odd");
                ok(hg(home, a, cfg, "-R", a.toString(), "commit", "-m", "copy and odd"), "commit copy");
                ok(hg(home, a, cfg, "-R", a.toString(), "push", url), "push copy");
                ok(hg(home, b, cfg, "-R", b.toString(), "pull", "-u", url), "pull copy");
                assertThat(Files.readAllBytes(b.resolve("copied.bin"))).isEqualTo(v2);
                assertThat(Files.readAllBytes(b.resolve("odd.bin"))).isEqualTo(odd);
            }
            S06Scenes.Run v = S06Scenes.hg(S06Scenes.HG, home, null, List.of("-R", srv.toString(), "verify", "-q"), 120);
            assertThat(v.code()).as(v.out() + v.err()).isZero();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void lfsPushCloneAndPullOverHttp() throws Exception {
        lfsRoundTrip(false);
    }

    @Test
    void lfsPushOverSshWithAnHttpLfsUrl() throws Exception {
        lfsRoundTrip(true);
    }

    /** Pushes only the LFS revision without uploading the object ({@code lfs.url=null://}): the server rejects it, but accepts it once LFS handling is switched off (L-43, D-7). */
    private static void missingObjectPush(boolean overHttp, LfsServing serving, boolean expectAccepted) throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        Path work = SafeFiles.newTempDir("s09miss-");
        try {
            Path srv = serverRepo(work, "[extensions]\nlfs =\n");
            Path home = Files.createDirectories(work.resolve("home"));
            try (Hg hg = Hg.open(srv); Remote remote = overHttp ? http(hg, policy(), serving) : ssh(hg, work, policy(), serving)) {
                List<String> cfg = new ArrayList<>(remote.config());
                cfg.addAll(List.of("--config", "lfs.url=null://"));
                Path a = work.resolve("a");
                ok(hg(home, work, cfg, "init", a.toString()), "init a");
                Files.write(a.resolve("data.bin"), random(5000, 3));
                ok(hg(home, a, cfg, "-R", a.toString(), "add", "data.bin"), "add");
                ok(hg(home, a, cfg, "-R", a.toString(), "commit", "-m", "one"), "commit");
                S06Scenes.Run r = hg(home, a, cfg, "-R", a.toString(), "push", remote.url());
                List<String> log = S09Support.log(work, srv);
                if (expectAccepted) {
                    assertThat(r.code()).as(r.out() + r.err()).isZero();
                    assertThat(log).hasSize(1);
                } else {
                    assertThat(r.code()).as(r.out() + r.err()).isNotZero();
                    assertThat(log).isEmpty();
                    assertThat(r.out() + r.err()).doesNotContain(srv.toString());
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void aPushWithoutItsLfsObjectsIsRejectedOverHttpAndSsh() throws Exception {
        missingObjectPush(true, LfsServing.FOLLOW_CONFIG, false);
        missingObjectPush(false, LfsServing.FOLLOW_CONFIG, false);
    }

    @Test
    void theApplicationCanTurnTheLfsCheckOffForBothTransports() throws Exception {
        missingObjectPush(true, LfsServing.DISABLED, true);
        missingObjectPush(false, LfsServing.DISABLED, true);
    }

    /** With the user cache enabled on the server, a push that references an object present only in the cache is accepted and the object is linked into the repository (L-43, G-6). */
    @Test
    void aPushWhoseObjectsAreOnlyInTheEnabledUserCacheIsAcceptedAndLinked() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        for (boolean overHttp : new boolean[] {true, false}) {
            Path work = SafeFiles.newTempDir("s09cache-");
            try {
                Path cacheDir = Files.createDirectories(work.resolve("cache"));
                Path lfsCache = Files.createDirectories(work.resolve("lfscache"));
                Path srv = serverRepo(work, "[extensions]\nlfs =\nlargefiles =\n[experimental]\nlfs.disableusercache = false\n[lfs]\nusercache = "
                        + lfsCache + "\n[largefiles]\nusercache = " + cacheDir + "\n");
                Path home = Files.createDirectories(work.resolve("home"));
                byte[] lfsData = random(5000, 21);
                byte[] largeData = random(4000, 22);
                String oid = S09Support.oid(lfsData);
                Path cached = Files.createDirectories(lfsCache.resolve(oid.substring(0, 2))).resolve(oid.substring(2));
                Files.write(cached, lfsData);
                Files.write(cacheDir.resolve(S09Support.sha1(largeData)), largeData);
                try (Hg hg = Hg.open(srv); Remote remote = overHttp ? http(hg, policy(), LfsServing.FOLLOW_CONFIG) : ssh(hg, work, policy(), LfsServing.FOLLOW_CONFIG)) {
                    List<String> cfg = new ArrayList<>(remote.config());
                    cfg.addAll(List.of("--config", "lfs.url=null://"));
                    Path a = work.resolve("a");
                    ok(hg(home, work, cfg, "init", a.toString()), "init a");
                    Files.write(a.resolve("data.bin"), lfsData);
                    Files.write(a.resolve("large.dat"), largeData);
                    ok(hg(home, a, cfg, "-R", a.toString(), "add", "data.bin"), "add");
                    ok(hg(home, a, cfg, "-R", a.toString(), "add", "--large", "large.dat"), "add large");
                    ok(hg(home, a, cfg, "-R", a.toString(), "commit", "-m", "one"), "commit");
                    ok(hg(home, a, cfg, "-R", a.toString(), "push", remote.url()), "push");
                }
                assertThat(S09Support.log(work, srv)).hasSize(1);
                assertThat(Files.isSameFile(S09Support.objectFile(srv, oid), cached)).as("LFS 객체가 저장소에 링크됨").isTrue();
                assertThat(Files.readAllBytes(srv.resolve(".hg/largefiles").resolve(S09Support.sha1(largeData)))).isEqualTo(largeData);
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    /**
     * Conflict candidate C2 (S09 L-5 versus L-43): when the cache holds only a corrupt object of the same length (its
     * name and content disagree), the push is rejected and the corrupt object is not left in the repository as a hard
     * link. The "object hash is not recomputed" rule of L-43 covers objects already stored in the repository through
     * PUT; an object taken from the cache has its hash verified before it enters the repository (L-5: cached objects
     * are treated like repository objects).
     */
    @Test
    void aCorruptObjectOnlyInTheUserCacheIsNeitherAcceptedNorLinked() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        Path work = SafeFiles.newTempDir("s09c2-");
        try {
            Path lfsCache = Files.createDirectories(work.resolve("lfscache"));
            Path srv = serverRepo(work, "[extensions]\nlfs =\n[experimental]\nlfs.disableusercache = false\n[lfs]\nusercache = " + lfsCache + "\n");
            Path home = Files.createDirectories(work.resolve("home"));
            byte[] good = random(5000, 51);
            byte[] bad = random(5000, 52);
            String oid = S09Support.oid(good);
            Path cached = Files.createDirectories(lfsCache.resolve(oid.substring(0, 2))).resolve(oid.substring(2));
            Files.write(cached, bad);
            try (Hg hg = Hg.open(srv); Remote web = http(hg, policy(), LfsServing.FOLLOW_CONFIG)) {
                List<String> cfg = List.of("--config", "lfs.url=null://");
                Path a = work.resolve("a");
                ok(hg(home, work, cfg, "init", a.toString()), "init a");
                Files.write(a.resolve("data.bin"), good);
                ok(hg(home, a, cfg, "-R", a.toString(), "add", "data.bin"), "add");
                ok(hg(home, a, cfg, "-R", a.toString(), "commit", "-m", "one"), "commit");
                S06Scenes.Run r = hg(home, a, cfg, "-R", a.toString(), "push", web.url());
                assertThat(r.code()).as(r.out() + r.err()).isNotZero();
                assertThat(S09Support.log(work, srv)).isEmpty();
                assertThat(S09Support.objectFile(srv, oid)).doesNotExist();
                assertThat(Files.readAllBytes(cached)).as("캐시 파일은 그대로").isEqualTo(bad);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** A repository with missing objects (8.5): the server still serves changeset exchange, answers batch with 404, and the objects can be filled in by upload. */
    @Test
    void aRepositoryWithMissingObjectsStillServesChangesetsAndAcceptsTheMissingUpload() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        Path work = SafeFiles.newTempDir("s09gone-");
        try {
            Path srv = serverRepo(work, "[extensions]\nlfs =\n");
            Path home = Files.createDirectories(work.resolve("home"));
            byte[] data = random(6000, 31);
            try (Hg hg = Hg.open(srv); Remote web = http(hg, policy(), LfsServing.FOLLOW_CONFIG)) {
                List<String> cfg = List.of();
                Path a = work.resolve("a");
                ok(hg(home, work, cfg, "init", a.toString()), "init a");
                Files.write(a.resolve("data.bin"), data);
                ok(hg(home, a, cfg, "-R", a.toString(), "add", "data.bin"), "add");
                ok(hg(home, a, cfg, "-R", a.toString(), "commit", "-m", "one"), "commit");
                ok(hg(home, a, cfg, "-R", a.toString(), "push", web.url()), "push");
                Files.delete(S09Support.objectFile(srv, S09Support.oid(data)));
                Path b = work.resolve("b");
                Path homeB = Files.createDirectories(work.resolve("homeB"));
                ok(hg(homeB, work, cfg, "clone", "-U", web.url(), b.toString()), "clone -U 는 객체 없이도 성공");
                S06Scenes.Run r = hg(homeB, b, cfg, "-R", b.toString(), "update");
                assertThat(r.code()).as("갱신은 객체를 못 받아 실패").isNotZero();
                assertThat(r.out() + r.err()).doesNotContain(srv.toString());
                String oid = S09Support.oid(data);
                RawHttp.Response batch = RawHttp.send(web.port(), "POST", "/.git/info/lfs/objects/batch", List.<String[]>of(
                        new String[] {"Accept", "application/vnd.git-lfs+json"}, new String[] {"Content-Type", "application/vnd.git-lfs+json"}),
                        ("{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + oid + "\",\"size\":6000}]}").getBytes());
                assertThat(batch.text()).contains("\"code\":404");
                assertThat(RawHttp.send(web.port(), "PUT", "/.hg/lfs/objects/" + oid, List.of(), data).status()).as("빠진 객체 채우기").isEqualTo(201);
                ok(hg(homeB, b, cfg, "-R", b.toString(), "update"), "객체를 채운 뒤 갱신");
                assertThat(Files.readAllBytes(b.resolve("data.bin"))).isEqualTo(data);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** A revision whose pointer oid was swapped for another object of the same length no longer matches its node and is rejected (last item of L-43; there is no reference answer). */
    @Test
    void aRevisionWhoseObjectDoesNotMatchItsNodeIsRejected() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        Path work = SafeFiles.newTempDir("s09node-");
        try {
            Path srv = serverRepo(work, "[extensions]\nlfs =\n");
            Path home = Files.createDirectories(work.resolve("home"));
            byte[] x = random(200, 41);
            byte[] y = random(200, 42);
            try (Hg hg = Hg.open(srv); Remote web = http(hg, policy(), LfsServing.FOLLOW_CONFIG)) {
                // The revlog must be stored uncompressed (zlib level 0) so the oid in the pointer text can be patched in place
                List<String> cfg = List.of("--config", "lfs.url=null://", "--config", "storage.revlog.zlib.level=0");
                Path a = work.resolve("a");
                ok(hg(home, work, cfg, "init", "--config", "format.revlog-compression=zlib", a.toString()), "init a");
                Files.write(a.resolve("data.bin"), x);
                ok(hg(home, a, cfg, "-R", a.toString(), "add", "data.bin"), "add");
                ok(hg(home, a, cfg, "-R", a.toString(), "commit", "-m", "one"), "commit");
                Path index = a.resolve(".hg/store/data/data.bin.i");
                byte[] raw = Files.readAllBytes(index);
                byte[] from = S09Support.oid(x).getBytes(StandardCharsets.US_ASCII);
                byte[] to = S09Support.oid(y).getBytes(StandardCharsets.US_ASCII);
                int at = indexOf(raw, from);
                assertThat(at).as("포인터 글이 압축 없이 저장됨").isPositive();
                System.arraycopy(to, 0, raw, at, to.length);
                Files.write(index, raw);
                // Upload the swapped object to the server so the existence and length checks pass
                assertThat(RawHttp.send(web.port(), "PUT", "/.hg/lfs/objects/" + S09Support.oid(y), List.of(), y).status()).isEqualTo(201);
                S06Scenes.Run r = hg(home, a, cfg, "-R", a.toString(), "push", web.url());
                assertThat(r.code()).as(r.out() + r.err()).isNotZero();
                assertThat(r.out() + r.err()).contains("integrity check failed").doesNotContain(srv.toString());
                assertThat(S09Support.log(work, srv)).isEmpty();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    /** A repository with a leftover journal: object PUT and batch still work, but a push that would accept changesets is rejected (L-6). */
    @Test
    void withALeftoverJournalObjectsAreAcceptedButTheChangesetPushIsRefused() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        Path work = SafeFiles.newTempDir("s09jrnl-");
        try {
            Path srv = serverRepo(work, "[extensions]\nlfs =\n");
            Path home = Files.createDirectories(work.resolve("home"));
            Files.writeString(srv.resolve(".hg/store/journal"), "leftover\n");
            byte[] data = random(5000, 51);
            try (Hg hg = Hg.open(srv); Remote web = http(hg, policy(), LfsServing.FOLLOW_CONFIG)) {
                List<String> cfg = List.of();
                Path a = work.resolve("a");
                ok(hg(home, work, cfg, "init", a.toString()), "init a");
                Files.write(a.resolve("data.bin"), data);
                ok(hg(home, a, cfg, "-R", a.toString(), "add", "data.bin"), "add");
                ok(hg(home, a, cfg, "-R", a.toString(), "commit", "-m", "one"), "commit");
                S06Scenes.Run r = hg(home, a, cfg, "-R", a.toString(), "push", web.url());
                assertThat(r.code()).as("changeset 을 받는 push 는 거절").isNotZero();
                assertThat(S09Support.log(work, srv)).isEmpty();
                assertThat(Files.readAllBytes(S09Support.objectFile(srv, S09Support.oid(data)))).as("객체 PUT 은 됐다").isEqualTo(data);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
