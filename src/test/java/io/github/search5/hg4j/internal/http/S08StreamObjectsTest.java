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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.PullResult;
import io.github.search5.hg4j.model.UnfetchedObject;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.LfsServing;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * stream 으로 받은 뒤의 LFS, largefiles 객체 자동 받기(S08 R-90, R-90b, R-93): stream 으로 놓은 개정을 보통 pull 과 같은 길로
 * 훑어 객체를 받고, 못 받아도 pull 은 취소하지 않으며(목록에 담음), 한도를 넘는 객체는 목록에 담고, 취소와 기한은 전체를 멈추고, 보통 pull 과 같은 결과를 낸다.
 * 서버는 이 라이브러리의 {@code HgHttpServer}(내장 LFS 서빙), 정답 읽기는 실제 hg.
 */
class S08StreamObjectsTest {
    private static final String RC = "[web]\nallow-push = *\npush_ssl = false\n[extensions]\nlfs =\nlargefiles =\n"
            + "[experimental]\nlfs.disableusercache = true\n[lfs]\ntrack = size('>100')\n[format]\nuse-persistent-nodemap = false\n"
            + "[storage]\nrevlog.persistent-nodemap.slow-path = allow\n";

    private Path work;
    private Path srv;
    private Path home;
    private Hg server;
    private MiniContainer container;
    private String url;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final AtomicBoolean objectRequested = new AtomicBoolean();
    private byte[] lfsOld;
    private byte[] lfsNew;
    private byte[] large;

    private static byte[] random(int n, long seed) {
        byte[] b = new byte[n];
        new Random(seed).nextBytes(b);
        return b;
    }

    private S06Scenes.Run hgIn(Path cwd, String... args) throws Exception {
        S06Scenes.Run r = S06Scenes.hg(S06Scenes.HG, home, cwd, List.of(args), 120);
        assertThat(r.code()).as(String.join(" ", args) + "\n" + r.out() + r.err()).isZero();
        return r;
    }

    @BeforeEach
    void setUp() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        assumeThat(TestHg.available()).isTrue();
        work = SafeFiles.newTempDir("s08so-");
        home = Files.createDirectories(work.resolve("home"));
        srv = work.resolve("srv");
        hgIn(work, "--config", "format.use-persistent-nodemap=false", "init", srv.toString());
        Files.writeString(srv.resolve(".hg/hgrc"), RC );
        lfsOld = random(2000, 1);
        lfsNew = random(300_000, 2);
        large = random(50_000, 3);
        Files.write(srv.resolve("data.bin"), lfsOld);
        Files.write(srv.resolve("big.dat"), large);
        Files.writeString(srv.resolve("small.txt"), "small\n");
        hgIn(srv, "add", "--large", "big.dat");
        hgIn(srv, "add", "data.bin", "small.txt");
        hgIn(srv, "commit", "-m", "one", "-d", "0 0");
        Files.write(srv.resolve("data.bin"), lfsNew);
        hgIn(srv, "commit", "-m", "two", "-d", "1 0");
        server = Hg.open(srv);
        HgServerPolicy policy = HgServerPolicy.builder().build();
        HgHttpServer http = HgHttpServer.builder(server, policy).lfsServing(LfsServing.ENABLED).build();
        container = new MiniContainer((req, res) -> {
            String q = req.getQueryString();
            StringBuilder line = new StringBuilder(req.getRequestURI() + (q == null ? "" : "?" + q));
            for (var names = req.getHeaderNames(); names.hasMoreElements();) {
                String n = names.nextElement();
                if (n.toLowerCase(java.util.Locale.ROOT).startsWith("x-hgarg")) {
                    line.append(' ').append(req.getHeader(n));
                }
            }
            requests.add(line.toString());
            if (req.getRequestURI().contains("/objects/") || q != null && q.contains("lfile")) {
                objectRequested.set(true);
            }
            http.service(req, res);
        });
        url = "http://127.0.0.1:" + container.port() + "/";
    }

    @AfterEach
    void tearDown() throws Exception {
        container.close();
        server.close();
        SafeFiles.deleteTree(work);
    }

    private Path newDst(String name) throws Exception {
        Path dst = work.resolve(name);
        hgIn(work, "--config", "format.use-persistent-nodemap=false", "init", dst.toString());
        return dst;
    }

    private static Hg open(Path dst) throws Exception {
        return Hg.open(dst, OpenOptions.defaults().environment(
                HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build()));
    }

    private String oid(byte[] content) {
        return S09Support.oid(content);
    }

    private static List<String> summary(List<UnfetchedObject> l) {
        List<String> out = new ArrayList<>();
        l.forEach(u -> out.add(u.kind() + ":" + u.id() + ":" + u.path() + ":" + u.reason()));
        out.sort(null);
        return out;
    }

    private long revisions(Path dst) throws Exception {
        String out = hgIn(dst, "-R", dst.toString(), "log", "-T", "x").out();
        return out.length();
    }

    private boolean streamRequested() {
        return requests.stream().anyMatch(r -> r.contains("stream_out") || r.contains("cmd=getbundle") && r.contains("stream=1"));
    }

    // ---- 받아진다(R-90, R-93)

    @Test
    void objectsArriveAfterAStreamWithoutAWorkingCopy() throws Exception {
        Path dst = newDst("dst");
        try (Hg h = open(dst)) {
            PullResult r = h.pull().setSource(url).setStream(true).call();
            assertThat(r.newNodes()).hasSize(2);
            assertThat(r.unfetchedObjects()).isEmpty();
        }
        assertThat(streamRequested()).isTrue();
        assertThat(Files.readAllBytes(S09Support.objectFile(dst, oid(lfsOld)))).isEqualTo(lfsOld);
        assertThat(Files.readAllBytes(S09Support.objectFile(dst, oid(lfsNew)))).isEqualTo(lfsNew);
        assertThat(Files.readAllBytes(dst.resolve(".hg/largefiles").resolve(S09Support.sha1(large)))).isEqualTo(large);
        assertThat(S09Support.requires(dst)).contains("lfs", "largefiles");
        assertThat(Files.exists(dst.resolve("data.bin"))).isFalse(); // 작업 사본이 없다
        // 실제 hg 가 읽는다: 객체까지 verify 하고 내용이 같다
        hgIn(dst, "-R", dst.toString(), "--config", "extensions.lfs=", "--config", "extensions.largefiles=", "verify", "-q", "--large", "--lfa");
        Path out = work.resolve("cat.out");
        hgIn(dst, "-R", dst.toString(), "cat", "-r", "1", "-o", out.toString(), "data.bin");
        assertThat(Files.readAllBytes(out)).isEqualTo(lfsNew);
    }

    @Test
    void aStreamPullAndANormalPullLeaveTheSameObjects() throws Exception {
        Path viaStream = newDst("stream");
        Path normal = newDst("normal");
        try (Hg h = open(viaStream); Hg n = open(normal)) {
            h.pull().setSource(url).setStream(true).call();
            var rr = n.pull().setSource(url).call();
            assertThat(rr.unfetchedObjects()).as(requests.toString()).isEmpty();
        }
        assertThat(streamRequested()).isTrue();
        assertThat(objectFiles(normal)).hasSize(3); // LFS 둘, largefile 하나(시험 장치가 맞는지)
        assertThat(objectFiles(viaStream)).isEqualTo(objectFiles(normal));
    }

    private static List<String> objectFiles(Path repo) throws Exception {
        List<String> out = new ArrayList<>();
        for (String d : new String[] {".hg/store/lfs/objects", ".hg/largefiles"}) {
            Path root = repo.resolve(d);
            if (Files.isDirectory(root)) {
                try (Stream<Path> s = Files.walk(root)) {
                    s.filter(Files::isRegularFile).forEach(p -> out.add(root.relativize(p) + ":" + p.toFile().length()));
                }
            }
        }
        out.sort(null);
        return out;
    }

    // ---- 못 받아도 취소하지 않는다(R-90, R-93)

    @Test
    void missingObjectsAreListedAndTheStreamStaysInstalled() throws Exception {
        Files.delete(S09Support.objectFile(srv, oid(lfsOld)));
        Files.delete(srv.resolve(".hg/largefiles").resolve(S09Support.sha1(large)));
        Path viaStream = newDst("stream");
        Path normal = newDst("normal");
        PullResult rs;
        PullResult rn;
        try (Hg h = open(viaStream); Hg n = open(normal)) {
            rs = h.pull().setSource(url).setStream(true).call();
            rn = n.pull().setSource(url).call();
        }
        assertThat(streamRequested()).isTrue();
        assertThat(rs.newNodes()).hasSize(2);
        assertThat(revisions(viaStream)).isEqualTo(2);
        assertThat(rs.unfetchedObjects()).hasSize(2);
        assertThat(rs.unfetchedObjects()).extracting(UnfetchedObject::id).contains(oid(lfsOld), S09Support.sha1(large));
        assertThat(summary(rs.unfetchedObjects())).isEqualTo(summary(rn.unfetchedObjects()));
        // 받을 수 있는 객체는 받았다
        assertThat(Files.readAllBytes(S09Support.objectFile(viaStream, oid(lfsNew)))).isEqualTo(lfsNew);
        assertThat(Files.exists(S09Support.objectFile(viaStream, oid(lfsOld)))).isFalse();
    }

    @Test
    void whenObjectFetchIsOffNothingIsRequestedOrStoredJustLikeANormalPull() throws Exception {
        Path viaStream = newDst("stream");
        Path normal = newDst("normal");
        PullResult rs;
        PullResult rn;
        try (Hg h = open(viaStream); Hg n = open(normal)) {
            rs = h.pull().setSource(url).setStream(true).setFetchObjects(false).call();
            rn = n.pull().setSource(url).setFetchObjects(false).call();
        }
        assertThat(streamRequested()).isTrue();
        assertThat(rs.newNodes()).hasSize(2);
        assertThat(summary(rs.unfetchedObjects())).isEqualTo(summary(rn.unfetchedObjects()));
        assertThat(requests).noneMatch(x -> x.contains("/objects/") || x.contains("lfile"));
        assertThat(objectFiles(viaStream)).isEmpty();
        assertThat(S09Support.requires(viaStream)).contains("lfs", "largefiles");
    }

    @Test
    void anObjectLongerThanItsPointerSaysIsNeverKept() throws Exception {
        Files.write(S09Support.objectFile(srv, oid(lfsOld)), random(5000, 9)); // 포인터의 크기(2000)보다 길고 해시도 다르다
        Path dst = newDst("dst");
        PullResult r;
        try (Hg h = open(dst)) {
            r = h.pull().setSource(url).setStream(true).call();
        }
        assertThat(r.newNodes()).hasSize(2);
        assertThat(r.unfetchedObjects()).extracting(UnfetchedObject::id).containsExactly(oid(lfsOld));
        assertThat(Files.exists(S09Support.objectFile(dst, oid(lfsOld)))).isFalse();
        try (Stream<Path> s = Files.walk(dst.resolve(".hg"))) {
            assertThat(s.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".tmp") || n.startsWith("recv")
                    || n.startsWith("stream") || n.startsWith("lfs-")).toList()).isEmpty();
        }
    }

    // ---- 한도(넘는 객체는 목록에 담는다), 취소와 기한(전체를 멈춘다)

    @Test
    void theReceiveLimitIsAppliedToObjectsTheSameWayAsInANormalPull() throws Exception {
        Path viaStream = newDst("stream");
        Path normal = newDst("normal");
        PullResult rs;
        PullResult rn;
        try (Hg h = open(viaStream); Hg n = open(normal)) {
            rn = n.pull().setSource(url).setMaxReceiveBytes(100_000L).call();
            rs = h.pull().setSource(url).setStream(true).setMaxReceiveBytes(100_000L).call();
        }
        assertThat(streamRequested()).isTrue();
        // 한도를 넘긴 객체는 저장소에 남지 않고, 두 길이 같은 것을 못 받은 것으로 알린다
        assertThat(rs.newNodes()).hasSize(2);
        assertThat(rs.unfetchedObjects()).extracting(UnfetchedObject::id).contains(oid(lfsNew));
        assertThat(Files.exists(S09Support.objectFile(viaStream, oid(lfsNew)))).isFalse();
        assertThat(summary(rs.unfetchedObjects())).isEqualTo(summary(rn.unfetchedObjects()));
        assertThat(objectFiles(viaStream)).isEqualTo(objectFiles(normal));
    }

    @Test
    void aCancelDuringObjectFetchStopsTheWholePull() throws Exception {
        Path dst = newDst("dst");
        HgProgressMonitor monitor = () -> objectRequested.get();
        try (Hg h = open(dst)) {
            assertThatThrownBy(() -> h.pull().setSource(url).setStream(true).setProgressMonitor(monitor).call())
                    .isInstanceOf(HgCancelledException.class);
        }
        assertThat(streamRequested()).isTrue();
        assertThat(revisions(dst)).isZero();
        assertThat(S09Support.requires(dst)).doesNotContain("lfs", "largefiles");
    }

    @Test
    void theDeadlineAppliesToObjectFetchAfterAStream() throws Exception {
        Path dst = newDst("dst");
        // 객체 요청이 오면 서버가 멈춰 마감을 넘기게 한다
        container.close();
        server.close();
        server = Hg.open(srv);
        HgHttpServer http = HgHttpServer.builder(server, HgServerPolicy.builder().build()).lfsServing(LfsServing.ENABLED).build();
        container = new MiniContainer((req, res) -> {
            String q = req.getQueryString();
            if (req.getRequestURI().contains("/objects/") || q != null && q.contains("lfile")) {
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            http.service(req, res);
        });
        String slow = "http://127.0.0.1:" + container.port() + "/";
        try (Hg h = open(dst)) {
            assertThatThrownBy(() -> h.pull().setSource(slow).setStream(true).setTimeout(java.time.Duration.ofSeconds(1)).call())
                    .isInstanceOf(HgCancelledException.class);
        }
        assertThat(revisions(dst)).isZero();
    }
}
