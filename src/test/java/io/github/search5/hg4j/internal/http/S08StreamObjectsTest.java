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
 * Automatic fetching of LFS and largefiles objects after a stream clone (S08 R-90, R-90b, R-93): the revisions laid down by the stream are scanned in the same way as in a normal pull
 * to fetch objects; a pull is not cancelled when an object cannot be fetched (it is recorded in a list), objects over the limit are recorded in the list, cancellation and deadlines stop everything, and the result equals that of a normal pull.
 * The server is this library's {@code HgHttpServer} (built-in LFS serving); expected contents are read with a real hg.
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

    // ---- objects are fetched (R-90, R-93)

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
        assertThat(Files.exists(dst.resolve("data.bin"))).isFalse(); // there is no working copy
        // a real hg reads it: verify covers the objects too and the contents match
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
        assertThat(objectFiles(normal)).hasSize(3); // two LFS objects and one largefile (checks that the test setup is right)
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

    // ---- a failed fetch does not cancel the pull (R-90, R-93)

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
        // the objects that could be fetched were fetched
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
        Files.write(S09Support.objectFile(srv, oid(lfsOld)), random(5000, 9)); // longer than the size recorded in the pointer (2000) and with a different hash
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

    // ---- limit (objects over it are recorded in the list), cancellation and deadline (they stop everything)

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
        // an object over the limit is not kept in the repository, and both paths report the same objects as not fetched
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
        // when an object request arrives, the server stalls so that the deadline is exceeded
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
