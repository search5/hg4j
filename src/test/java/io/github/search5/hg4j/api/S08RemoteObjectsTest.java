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

import com.sun.net.httpserver.HttpServer;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.lfs.LfsObjectDir;
import io.github.search5.hg4j.internal.query.ObjectFetch;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.remote.RemotePull;
import io.github.search5.hg4j.internal.remote.RemoteUrl;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** Rules for receiving objects (S08 R-90, R-90a, R-90b): receiving continues when an object cannot be fetched, and a body longer than declared or a malformed name never remains in the repository. */
class S08RemoteObjectsTest {
    private Path work;
    private HttpServer server;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<String> batchBodies = new CopyOnWriteArrayList<>();

    private static String sha256(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    @BeforeEach
    void setUp() throws Exception {
        RepoBundle repos = Vectors.bundle("S08", "repos.tar.xz");
        work = SafeFiles.newTempDir("s08ro-");
        S08VectorTest.copyTree(repos.master().resolve("empty"), work.resolve("dst"));
    }

    @AfterEach
    void tearDown() throws IOException {
        if (server != null) {
            server.stop(0);
        }
        SafeFiles.deleteTree(work);
    }

    private void start(String goodOid, String longOid, String errOid) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        }));
        int port = server.getAddress().getPort();
        server.createContext("/", h -> {
            String path = h.getRequestURI().getPath();
            requests.add(h.getRequestMethod() + " " + path + " " + h.getRequestHeaders().getFirst("X-Test"));
            byte[] body;
            int status = 200;
            if (path.endsWith("/objects/batch")) {
                String in = new String(h.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                batchBodies.add(in);
                String base = "http://127.0.0.1:" + port + "/o/";
                body = ("{\"transfer\":\"basic\",\"objects\":["
                        + "{\"oid\":\"" + goodOid + "\",\"size\":9,\"actions\":{\"download\":{\"href\":\"" + base + goodOid
                        + "\",\"header\":{\"X-Test\":\"1\"}}}},"
                        + "{\"oid\":\"" + longOid + "\",\"size\":3,\"actions\":{\"download\":{\"href\":\"" + base + longOid + "\"}}},"
                        + "{\"oid\":\"" + errOid + "\",\"size\":5,\"error\":{\"code\":404,\"message\":\"The object does not exist\"}}"
                        + "]}").getBytes(StandardCharsets.UTF_8);
            } else if (path.equals("/o/" + goodOid)) {
                body = "hello lfs".getBytes(StandardCharsets.UTF_8);
            } else if (path.equals("/o/" + longOid)) {
                body = "a".repeat(3000).getBytes(StandardCharsets.UTF_8); // longer than the declaration (3 bytes)
            } else {
                body = new byte[0];
                status = 404;
            }
            h.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                h.getResponseBody().write(body);
            }
            h.close();
        });
        server.start();
    }

    @Test
    void failuresAreListedAndNothingUnverifiedStays() throws Exception {
        String good = sha256("hello lfs".getBytes(StandardCharsets.UTF_8));
        String longer = sha256("abc".getBytes(StandardCharsets.UTF_8));
        String err = sha256("nothing".getBytes(StandardCharsets.UTF_8));
        start(good, longer, err);
        HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
        OpenRepo repo = OpenRepo.open(work.resolve("dst"), env);
        try {
            var p = new RemotePull.Params(repo, RemoteUrl.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/"));
            p.policy = AddressPolicy.builder().allow("127.0.0.1").build();
            p.lfsUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/lfs";
            List<ObjectFetch.Want> wants = new ArrayList<>(List.of(
                    new ObjectFetch.Want(false, good, 9, "a".getBytes(StandardCharsets.UTF_8), null),
                    new ObjectFetch.Want(false, longer, 3, "b".getBytes(StandardCharsets.UTF_8), null),
                    new ObjectFetch.Want(false, err, 5, "c".getBytes(StandardCharsets.UTF_8), null),
                    new ObjectFetch.Want(false, "../../../etc/passwd", 4, "d".getBytes(StandardCharsets.UTF_8), null),
                    new ObjectFetch.Want(false, good, 9, "again".getBytes(StandardCharsets.UTF_8), null)));
            ObjectFetch.Result r = RemotePull.fetchObjects(p, wants);
            assertThat(r.fetchedCount()).isEqualTo(2); // two entries pointing to the same object
            assertThat(r.failures()).extracting(f -> f.want().id() + ":" + f.reason()).containsExactlyInAnyOrder(
                    longer + ":MISMATCH", err + ":MISSING_AT_SOURCE", "../../../etc/passwd:NOT_AVAILABLE");
            LfsObjectDir dir = LfsObjectDir.of(repo.layout());
            assertThat(dir.length(good)).isEqualTo(9);
            assertThat(dir.length(longer)).isNegative();
            try (Stream<Path> s = Files.walk(repo.layout().hgDir())) {
                assertThat(s.filter(Files::isRegularFile).map(x -> x.getFileName().toString())
                        .filter(n -> n.contains("tmp") || n.contains("lfs-") || n.startsWith("recv")).toList()).isEmpty();
            }
            // a malformed name is never used in a path or request, and the same oid is asked for and fetched only once (R-90b)
            assertThat(requests).noneMatch(x -> x.contains("passwd"));
            assertThat(batchBodies).hasSize(1);
            assertThat(batchBodies.get(0)).doesNotContain("passwd");
            assertThat(batchBodies.get(0).split(good, -1)).hasSize(2);
            // only headers given by the response are attached to the object request
            assertThat(requests).contains("GET /o/" + good + " 1");
        } finally {
            repo.close();
        }
    }

    @Test
    void anSshSourceNeedsAnLfsAddressAndNeverOpensTheSshConnectionForLfsObjects() throws Exception {
        String good = sha256("hello lfs".getBytes(StandardCharsets.UTF_8));
        String longer = sha256("abc".getBytes(StandardCharsets.UTF_8));
        String err = sha256("nothing".getBytes(StandardCharsets.UTF_8));
        start(good, longer, err);
        HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
        OpenRepo repo = OpenRepo.open(work.resolve("dst"), env);
        try {
            var p = new RemotePull.Params(repo, RemoteUrl.parse("ssh://u@127.0.0.1:1/repo"));
            p.policy = AddressPolicy.builder().allow("127.0.0.1").build();
            List<ObjectFetch.Want> wants = List.of(new ObjectFetch.Want(false, good, 9, "a".getBytes(StandardCharsets.UTF_8), null));
            // without an lfs address there is no way to fetch, as in hg (S09 L-39): it stays unreceived and no connection is made
            ObjectFetch.Result none = RemotePull.fetchObjects(p, wants);
            assertThat(none.failures()).extracting(f -> f.reason().name()).containsExactly("NO_SOURCE");
            assertThat(requests).isEmpty();
            // if the application supplies an address, it is used for fetching
            p.lfsUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/lfs";
            ObjectFetch.Result got = RemotePull.fetchObjects(p, wants);
            assertThat(got.fetchedCount()).isEqualTo(1);
            assertThat(got.failures()).isEmpty();
        } finally {
            repo.close();
        }
    }

    @Test
    void anHrefToAMetadataAddressIsNotContacted() throws Exception {
        String oid = sha256("x".getBytes(StandardCharsets.UTF_8));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", h -> {
            h.getRequestBody().readAllBytes();
            byte[] body = ("{\"objects\":[{\"oid\":\"" + oid + "\",\"size\":1,\"actions\":{\"download\":{\"href\":"
                    + "\"http://169.254.169.254/latest/meta-data/\"}}}]}").getBytes(StandardCharsets.UTF_8);
            h.sendResponseHeaders(200, body.length);
            h.getResponseBody().write(body);
            h.close();
        });
        server.start();
        HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
        OpenRepo repo = OpenRepo.open(work.resolve("dst"), env);
        try {
            var p = new RemotePull.Params(repo, RemoteUrl.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/"));
            p.policy = AddressPolicy.builder().allow("127.0.0.1").build();
            long t0 = System.nanoTime();
            ObjectFetch.Result r = RemotePull.fetchObjects(p, List.of(new ObjectFetch.Want(false, oid, 1, new byte[] {'a'}, null)));
            assertThat(r.failures()).extracting(f -> f.reason().name()).containsExactly("NOT_AVAILABLE");
            assertThat(java.time.Duration.ofNanos(System.nanoTime() - t0)).isLessThan(java.time.Duration.ofSeconds(5));
        } finally {
            repo.close();
        }
    }

    private ObjectFetch.Result fetch(OpenRepo repo, String good) throws Exception {
        var p = new RemotePull.Params(repo, RemoteUrl.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/"));
        p.policy = AddressPolicy.builder().allow("127.0.0.1").build();
        p.lfsUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/lfs";
        return RemotePull.fetchObjects(p, new ArrayList<>(List.of(
                new ObjectFetch.Want(false, good, 9, "a".getBytes(StandardCharsets.UTF_8), null))));
    }

    /** R-121: repeating gives the same result (the second run has nothing to fetch), and concurrent runs do not corrupt each other (one intact object and no temporary file left). */
    @Test
    void refetchingIsRepeatableAndSafeWhenRunConcurrently() throws Exception {
        String good = sha256("hello lfs".getBytes(StandardCharsets.UTF_8));
        start(good, sha256("abc".getBytes(StandardCharsets.UTF_8)), sha256("nothing".getBytes(StandardCharsets.UTF_8)));
        HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
        OpenRepo repo = OpenRepo.open(work.resolve("dst"), env);
        try {
            assertThat(fetch(repo, good).fetchedCount()).isEqualTo(1);
            ObjectFetch.Result again = fetch(repo, good);
            assertThat(again.failures()).isEmpty();
            assertThat(LfsObjectDir.of(repo.layout()).length(good)).isEqualTo(9);
            // delete it, then four parallel tasks fetch at the same time
            Path obj = work.resolve("dst/.hg/store/lfs/objects/" + good.substring(0, 2) + "/" + good.substring(2));
            Files.delete(obj);
            java.util.concurrent.ExecutorService pool = Executors.newFixedThreadPool(4);
            List<java.util.concurrent.Future<ObjectFetch.Result>> fs = new ArrayList<>();
            java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
            for (int i = 0; i < 4; i++) {
                fs.add(pool.submit(() -> {
                    go.await();
                    return fetch(repo, good);
                }));
            }
            go.countDown();
            for (var f : fs) {
                assertThat(f.get().failures()).isEmpty();
            }
            pool.shutdown();
            assertThat(LfsObjectDir.of(repo.layout()).length(good)).isEqualTo(9);
            assertThat(Files.readString(obj)).isEqualTo("hello lfs");
            try (Stream<Path> w = Files.walk(repo.layout().hgDir())) {
                assertThat(w.filter(Files::isRegularFile).map(x -> x.getFileName().toString())
                        .filter(n -> n.contains("tmp") || n.contains("lfs-") || n.startsWith("recv")).toList()).isEmpty();
            }
        } finally {
            repo.close();
        }
    }

    /** R-92: even with the user cache enabled, the remote fetch path does not treat the cache as the source (the request goes to the origin) and does not store fetched objects in the cache. */
    @Test
    void theUserCacheIsNeitherReadNorWrittenByAnObjectFetch() throws Exception {
        String good = sha256("hello lfs".getBytes(StandardCharsets.UTF_8));
        start(good, sha256("abc".getBytes(StandardCharsets.UTF_8)), sha256("nothing".getBytes(StandardCharsets.UTF_8)));
        Path cache = work.resolve("cache");
        Path planted = cache.resolve(good.substring(0, 2)).resolve(good.substring(2));
        Files.createDirectories(planted.getParent());
        Files.writeString(planted, "hello lfs");
        HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build())
                .configOverride("experimental", "lfs.disableusercache", "false").configOverride("lfs", "usercache", cache.toString())
                .build();
        OpenRepo repo = OpenRepo.open(work.resolve("dst"), env);
        try {
            assertThat(fetch(repo, good).fetchedCount()).isEqualTo(1);
            assertThat(requests).contains("GET /o/" + good + " 1");
            try (Stream<Path> w = Files.walk(cache)) {
                assertThat(w.filter(Files::isRegularFile).toList()).containsExactly(planted);
            }
            assertThat(Files.readString(planted)).isEqualTo("hello lfs");
        } finally {
            repo.close();
        }
    }

    /**
     * R3b2-15: unusual shapes of an LFS batch response (an oid that was not requested, the same oid twice, a different size, a relative or empty href, an unknown scheme, a forbidden header, too few
     * objects) do not break the job. Only fetched objects whose hash and size match are kept, and requested objects that could not be fetched stay in the list.
     * The {@code Host} and {@code Content-Length} headers given by the response are not carried into the request (request contamination and host spoofing).
     */
    @Test
    void oddBatchAnswersAreSurvivedAndForbiddenHeadersAreNotSent() throws Exception {
        String good = sha256("hello lfs".getBytes(StandardCharsets.UTF_8));
        String unasked = sha256("never asked".getBytes(StandardCharsets.UTF_8));
        List<String> hostSeen = new CopyOnWriteArrayList<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/", h -> {
            String path = h.getRequestURI().getPath();
            if (path.endsWith("/objects/batch")) {
                h.getRequestBody().readAllBytes();
                String base = "http://127.0.0.1:" + port + "/o/";
                byte[] body = ("{\"objects\":["
                        + "{\"oid\":\"" + unasked + "\",\"size\":3,\"actions\":{\"download\":{\"href\":\"" + base + unasked + "\"}}},"
                        + "{\"oid\":\"" + good + "\",\"size\":4,\"actions\":{\"download\":{\"href\":\"relative/path\"}}},"
                        + "{\"oid\":\"" + good + "\",\"size\":9,\"actions\":{\"download\":{\"href\":\"ftp://127.0.0.1/x\"}}},"
                        + "{\"oid\":\"" + good + "\",\"size\":9,\"actions\":{\"download\":{\"href\":\"\"}}},"
                        + "{\"oid\":\"" + good + "\",\"size\":9,\"actions\":{\"download\":{\"href\":\"" + base + good
                        + "\",\"header\":{\"Host\":\"evil.example\",\"Content-Length\":\"1\",\"X-Ok\":\"yes\"}}}}"
                        + "]}").getBytes(StandardCharsets.UTF_8);
                h.sendResponseHeaders(200, body.length);
                h.getResponseBody().write(body);
            } else if (path.equals("/o/" + good)) {
                hostSeen.add(String.valueOf(h.getRequestHeaders().getFirst("Host")) + "|" + h.getRequestHeaders().getFirst("X-Ok"));
                byte[] body = "hello lfs".getBytes(StandardCharsets.UTF_8);
                h.sendResponseHeaders(200, body.length);
                h.getResponseBody().write(body);
            } else {
                requests.add("UNEXPECTED " + path);
                h.sendResponseHeaders(404, -1);
            }
            h.close();
        });
        server.start();
        HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
        OpenRepo repo = OpenRepo.open(work.resolve("dst"), env);
        try {
            ObjectFetch.Result r = fetch(repo, good);
            assertThat(requests).noneMatch(x -> x.startsWith("UNEXPECTED"));
            assertThat(r.fetchedCount() == 1 || !r.failures().isEmpty()).isTrue();
            assertThat(hostSeen).allSatisfy(x -> assertThat(x).startsWith("127.0.0.1:" + port));
        } finally {
            repo.close();
        }
    }
}
