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
 * (환경 변수 {@code S09_HG=<hg 실행 파일>} 로 클라이언트를 Rust 판으로 바꿀 수 있다.)
 * 실제 hg 클라이언트(표준 7.2; largefiles 와 lfs 확장을 켠 것)가 우리 서버(HTTP: {@code MiniContainer}, SSH: {@code SshBridge})에
 * largefile 과 LFS 파일을 push 하고 clone, pull 로 내려받는 교환 시험(S09 12절: "실제 두 판 클라이언트의 clone/push/pull(HTTP), SSH
 * push(lfs.url 지정), largefiles push/clone(HTTP, SSH)"). 클라이언트 출력에 오류와 역추적이 없고 서버 저장소에 객체가 놓이는지 본다.
 * SSH 로는 LFS 객체가 가지 않으므로(L-39) SSH 의 LFS 는 같은 저장소를 HTTP 로도 열어 {@code lfs.url} 로 준다.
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

    /** 서버 저장소: 실제 hg 로 init 하고 hgrc 를 쓴다. */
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

                // 복사 정보가 있는 LFS 개정과 \1\n 으로 시작하는 내용: node 를 객체 내용과 머리에서 다시 계산해도 받는다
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

    /** 객체를 올리지 않고(lfs.url=null://) LFS 개정만 push 한다: 서버는 거절하고 LFS 처리를 끄면 받는다(L-43, D-7). */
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

    /** 사용자 캐시를 켠 서버: 캐시에만 있는 객체를 가리키는 push 는 받아들이고 객체를 저장소에 링크한다(L-43, G-6). */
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
     * 모순 후보 C2(S09 L-5 대 L-43): 캐시에 같은 길이의 손상 객체(이름과 내용이 다름)만 있을 때 push 는 거절되고, 손상 객체가 저장소에
     * (하드 링크로) 남지 않는다. L-43 의 "객체 해시를 다시 계산하지 않는다" 는 PUT 으로 놓인 저장소의 객체를 말하며 캐시에서 가져오는
     * 객체는 저장소에 들이기 전에 해시를 확인한다(L-5: 캐시의 객체는 저장소의 객체와 같게 취급).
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

    /** 객체가 빠진 저장소(8.5): 서버는 changeset 교환에는 응하고 batch 는 404 로 알리며 upload 로 채울 수 있다. */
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

    /** 포인터의 oid 만 같은 길이의 다른 객체로 바꾼 개정은 node 와 맞지 않으므로 거절한다(L-43 의 마지막 항목; 정답 없음). */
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
                // 압축하지 않은 저장(zlib 수준 0)이어야 포인터 글의 oid 를 제자리에서 바꿀 수 있다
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
                // 바꾼 객체를 서버에 올려 둔다(존재와 길이 검사는 통과한다)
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

    /** 남은 journal 이 있는 저장소: 객체 PUT 과 batch 는 되지만 changeset 을 받는 push 는 거절된다(L-6). */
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
