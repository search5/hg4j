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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.lfs.LfsFixture;
import io.github.search5.hg4j.internal.lfs.LfsPointer;
import io.github.search5.hg4j.model.FetchObjectsResult;
import io.github.search5.hg4j.model.FileDiff;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.model.SignResult;
import io.github.search5.hg4j.model.TreeMergeResult;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/** Effects of public setters that previously had no effect test. */
class SetterEffectRestTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
    private static final byte[] DATA = "hello lfs".getBytes(StandardCharsets.UTF_8);
    private static final HgProgressMonitor CANCELLED = new HgProgressMonitor() {
        @Override
        public void beginTask(String title, long totalWork) {
        }

        @Override
        public void update(long completed) {
        }

        @Override
        public void endTask() {
        }

        @Override
        public boolean isCancelled() {
            return true;
        }
    };

    private Path work;
    private HttpServer server;
    private ExecutorService executor;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    void setUp() throws IOException {
        work = SafeFiles.newTempDir("seteff2");
    }

    @AfterEach
    void tearDown() throws IOException {
        release.countDown();
        if (server != null) {
            server.stop(0);
            executor.shutdownNow();
        }
        SafeFiles.deleteTree(work);
    }

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .addressPolicy(AddressPolicy.builder().allow("127.0.0.1").allowLocalSources(true).build()).build());
    }

    private static String oid() throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(DATA));
    }

    private Hg pointerRepo() throws Exception {
        return Hg.open(LfsFixture.pointerRepo(work, "r", LfsPointer.of(oid(), DATA.length, new TreeMap<>())), options());
    }

    /** Server that answers LFS batch requests and serves objects. With {@code auth} the batch endpoint accepts only that Basic credential; with {@code stall} it never answers the batch request. */
    private String serve(String auth, boolean stall) throws Exception {
        String oid = oid();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        });
        server.setExecutor(executor);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/", h -> {
            h.getRequestBody().readAllBytes();
            String path = h.getRequestURI().getPath();
            requests.add(path);
            if (stall) {
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                h.close();
                return;
            }
            if (digestOnly && path.endsWith("/objects/batch")) {
                String sent = String.valueOf(h.getRequestHeaders().getFirst("Authorization"));
                authorizations.add(sent);
                if (!digestMatches(sent, h.getRequestMethod())) {
                    h.getResponseHeaders().add("WWW-Authenticate", "Digest realm=\"r\", nonce=\"abc\", qop=\"auth\", algorithm=MD5");
                    h.sendResponseHeaders(401, -1);
                    h.close();
                    return;
                }
            }
            // credentials are attached only to batch requests of the same origin, never to href requests (S08 section 11)
            if (auth != null && path.endsWith("/objects/batch") && !("Basic " + Base64.getEncoder().encodeToString(auth.getBytes(StandardCharsets.UTF_8)))
                    .equals(h.getRequestHeaders().getFirst("Authorization"))) {
                h.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"r\"");
                h.sendResponseHeaders(401, -1);
                h.close();
                return;
            }
            byte[] body = path.endsWith("/objects/batch")
                    ? ("{\"transfer\":\"basic\",\"objects\":[{\"oid\":\"" + oid + "\",\"size\":" + DATA.length
                            + ",\"actions\":{\"download\":{\"href\":\"" + base + "/o\"}}}]}").getBytes(StandardCharsets.UTF_8)
                    : DATA;
            h.sendResponseHeaders(200, body.length);
            h.getResponseBody().write(body);
            h.close();
        });
        server.start();
        return base;
    }

    @Test
    void fetchObjectsUsesTheGivenLfsUrl() throws Exception {
        String base = serve(null, false);
        try (Hg hg = pointerRepo()) {
            FetchObjectsResult r = hg.fetchObjects().setSource(base + "/repo").setLfsUrl(base + "/elsewhere").call();
            assertThat(r.fetchedCount()).isEqualTo(1);
            assertThat(requests).contains("/elsewhere/objects/batch");
        }
    }

    @Test
    void fetchObjectsCredentialsAreSentWhenAsked() throws Exception {
        String base = serve("u:secret", false);
        try (Hg hg = pointerRepo()) {
            assertThatThrownBy(() -> {
                FetchObjectsResult r = hg.fetchObjects().setSource(base + "/repo").call();
                assertThat(r.unfetchedObjects()).isEmpty();
            }).isInstanceOfAny(HgException.class, AssertionError.class);
            assertThat(hg.fetchObjects().setSource(base + "/repo")
                    .setCredentials(Credentials.password("u", "secret".toCharArray())).call().fetchedCount()).isEqualTo(1);
        }
    }

    private boolean digestOnly;
    private final List<String> authorizations = new CopyOnWriteArrayList<>();

    private static boolean digestMatches(String header, String method) {
        java.util.Map<String, String> m = new java.util.HashMap<>();
        var found = java.util.regex.Pattern.compile("(\\w+)=\"?([^\",]*)\"?").matcher(header);
        while (found.find()) {
            m.put(found.group(1), found.group(2));
        }
        if (!header.startsWith("Digest ")) {
            return false;
        }
        return md5(md5("u:r:secret") + ":abc:" + m.get("nc") + ":" + m.get("cnonce") + ":auth:" + md5(method + ":" + m.get("uri")))
                .equals(m.get("response"));
    }

    private static String md5(String x) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(x.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    /** Even against an LFS server that demands only Digest, the object connection answers with Digest and never sends the password as Basic (S08 R-21). */
    @Test
    void fetchObjectsAnswersADigestChallenge() throws Exception {
        digestOnly = true;
        String base = serve(null, false);
        try (Hg hg = pointerRepo()) {
            assertThat(hg.fetchObjects().setSource(base + "/repo")
                    .setCredentials(Credentials.password("u", "secret".toCharArray())).call().fetchedCount()).isEqualTo(1);
            assertThat(authorizations).noneMatch(a -> a.startsWith("Basic "));
        }
    }

    @Test
    void fetchObjectsAsksTheCredentialsProvider() throws Exception {
        String base = serve("u:secret", false);
        List<String> asked = new CopyOnWriteArrayList<>();
        try (Hg hg = pointerRepo()) {
            assertThat(hg.fetchObjects().setSource(base + "/repo")
                    .setCredentialsProvider(address -> {
                        asked.add(address.path());
                        return Credentials.password("u", "secret".toCharArray());
                    }).call().fetchedCount()).isEqualTo(1);
            assertThat(asked).containsExactly("/repo");
        }
    }

    @Test
    void fetchObjectsStopsAtTheReceiveLimit() throws Exception {
        String base = serve(null, false);
        try (Hg hg = pointerRepo()) {
            assertThatThrownBy(() -> hg.fetchObjects().setSource(base + "/repo").setMaxReceiveBytes(3L).call())
                    .isInstanceOf(HgLimitException.class);
        }
    }

    private static void assertStops(org.assertj.core.api.ThrowableAssert.ThrowingCallable c, HgErrorKind kind) {
        assertThatThrownBy(c).isInstanceOfSatisfying(HgCancelledException.class, e -> assertThat(e.kind()).isEqualTo(kind));
    }

    @Test
    void fetchObjectsFromAServerHonoursTheTimeout() throws Exception {
        String base = serve(null, true);
        try (Hg hg = pointerRepo()) {
            assertStops(() -> hg.fetchObjects().setSource(base + "/repo").setTimeout(Duration.ofMillis(500)).call(),
                    HgErrorKind.TIMEOUT);
        }
    }

    @Test
    void fetchObjectsFromAServerHonoursTheCancelRequest() throws Exception {
        String base = serve(null, true);
        try (Hg hg = pointerRepo()) {
            assertStops(() -> hg.fetchObjects().setSource(base + "/repo").setProgressMonitor(CANCELLED)
                    .setTimeout(Duration.ofSeconds(10)).call(), HgErrorKind.CANCELLED);
        }
    }

    @Test
    void fetchObjectsFromALocalPathHonoursTimeoutAndCancel() throws Exception {
        Path source = LfsFixture.pointerRepo(work, "src", LfsPointer.of(oid(), DATA.length, new TreeMap<>()));
        try (Hg hg = pointerRepo()) {
            assertStops(() -> hg.fetchObjects().setSource(source.toString()).setProgressMonitor(CANCELLED).call(),
                    HgErrorKind.CANCELLED);
            assertStops(() -> hg.fetchObjects().setSource(source.toString()).setTimeout(Duration.ofNanos(1)).call(),
                    HgErrorKind.TIMEOUT);
        }
    }

    // ------------------------------------------------------------------ repository commands

    private static Hg init(Path dir) throws Exception {
        return Hg.init().setDirectory(dir).setOptions(options()).call();
    }

    private static NodeId commit(Hg hg, ParentSpec parent, String path, String body) throws Exception {
        return hg.commit().setParent(parent).setUser(USER).setMessage(path + body).setDate(WHEN)
                .addChange(new FileChange.Put(path, FileContent.of(body.getBytes(StandardCharsets.UTF_8)), null)).call().node();
    }

    private static String cat(Hg hg, NodeId node, String path) throws Exception {
        return new String(hg.cat().setRevision(node).setPath(path).call(), StandardCharsets.UTF_8);
    }

    @Test
    void commitExpectedParentRejectsAMovedParent() throws Exception {
        try (Hg hg = init(work.resolve("r"))) {
            NodeId c1 = commit(hg, new ParentSpec.Root(), "a", "1\n");
            NodeId c2 = commit(hg, new ParentSpec.Node(c1), "a", "2\n");
            assertThatThrownBy(() -> hg.commit().setParent(new ParentSpec.Node(c2)).setExpectedParent(c1).setUser(USER)
                    .setMessage("m").setAllowEmpty(true).call())
                    .isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONCURRENT));
            assertThat(hg.commit().setParent(new ParentSpec.Node(c2)).setExpectedParent(c2).setUser(USER).setMessage("m")
                    .setAllowEmpty(true).call().node()).isNotNull();
        }
    }

    @Test
    void diffOtherRepositoryResolvesTheTargetThere() throws Exception {
        try (Hg a = init(work.resolve("a")); Hg b = init(work.resolve("b"))) {
            NodeId base = commit(a, new ParentSpec.Root(), "f", "1\n");
            assertThat(commit(b, new ParentSpec.Root(), "f", "1\n")).isEqualTo(base);
            NodeId forked = commit(b, new ParentSpec.Node(base), "g", "2\n");
            List<String> paths = new ArrayList<>();
            try (var s = a.diff().setFrom(base).setTo(forked).setOtherRepository(b).call()) {
                for (FileDiff f : s) {
                    paths.add(f.path());
                }
            }
            assertThat(paths).containsExactly("g");
        }
    }

    @Test
    void mergeAndSquashBaseBranchExtraAndTreeMergeBase() throws Exception {
        try (Hg hg = init(work.resolve("r"))) {
            NodeId root = commit(hg, new ParentSpec.Root(), "f", "1\n");
            NodeId ours = commit(hg, new ParentSpec.Node(root), "f", "ours\n");
            NodeId theirs = commit(hg, new ParentSpec.Node(root), "f", "theirs\n");
            // without a base the merge conflicts; with ours as the base only the change from theirs remains and there is no conflict
            assertThat(hg.treeMerge().setOurs(ours).setTheirs(theirs).call().conflicts()).hasSize(1);
            TreeMergeResult based = hg.treeMerge().setOurs(ours).setTheirs(theirs).setBase(ours).call();
            assertThat(based.conflicts()).isEmpty();
            assertThat(based.additions()).extracting(x -> x.path()).containsExactly("f");

            assertThat(hg.merge().setP1(ours).setP2(theirs).setUser(USER).setMessage("m").setDryRun(true).call())
                    .isInstanceOf(MergeOutcome.Conflicted.class);
            MergeOutcome.Created m = (MergeOutcome.Created) hg.merge().setP1(ours).setP2(theirs).setBase(ours).setUser(USER)
                    .setMessage("m").setDate(WHEN).call();
            assertThat(cat(hg, m.node(), "f")).isEqualTo("theirs\n");

            MergeOutcome.Created s = (MergeOutcome.Created) hg.squash().setP1(ours).setP2(theirs).setBase(ours).setUser(USER)
                    .setMessage("s").setDate(WHEN).setBranch(new BranchName("sq")).addExtra("k", new byte[] {'v'}).call();
            assertThat(cat(hg, s.node(), "f")).isEqualTo("theirs\n");
            try (var cur = hg.log().setStart(s.node()).setMaxCount(1).call()) {
                var c = cur.iterator().next();
                assertThat(c.branch()).isEqualTo(new BranchName("sq"));
                assertThat(c.extra()).containsEntry("k", "v");
                assertThat(c.parent1()).isEqualTo(ours);
            }
        }
    }

    // S12 S-16, D-10: .hgsigs appended to by both sides conflicts by default; when the request selects union the order is ancestor, ours, theirs, and the merge commit joins the two filelog heads
    @Test
    void unionHgsigsKeepsBothSidesInEveryMergingCommand() throws Exception {
        try (Hg hg = init(work.resolve("r"))) {
            NodeId root = commit(hg, new ParentSpec.Root(), ".hgsigs", "base\n");
            NodeId ours = commit(hg, new ParentSpec.Node(root), ".hgsigs", "base\nours\n");
            NodeId theirs = commit(hg, new ParentSpec.Node(root), ".hgsigs", "base\ntheirs\n");
            assertThat(hg.treeMerge().setOurs(ours).setTheirs(theirs).call().conflicts()).hasSize(1);
            assertThat(hg.treeMerge().setOurs(ours).setTheirs(theirs).setUnionHgsigs(true).call().conflicts()).isEmpty();
            MergeOutcome.Created m = (MergeOutcome.Created) hg.merge().setP1(ours).setP2(theirs).setUnionHgsigs(true)
                    .setUser(USER).setMessage("m").setDate(WHEN).call();
            assertThat(cat(hg, m.node(), ".hgsigs")).isEqualTo("base\nours\ntheirs\n");
            if (io.github.search5.hg4j.internal.TestHg.available()) {
                // revision 3 of the filelog (the merge) has two parents
                String index = io.github.search5.hg4j.internal.TestHg.run(work.resolve("r"), "debugindex", ".hgsigs").out();
                assertThat(index.lines().filter(l -> l.strip().startsWith("3 ")).findFirst().orElseThrow())
                        .doesNotContain("000000000000");
            }
            MergeOutcome.Created s = (MergeOutcome.Created) hg.squash().setP1(ours).setP2(theirs).setUnionHgsigs(true)
                    .setUser(USER).setMessage("s").setDate(WHEN).call();
            assertThat(cat(hg, s.node(), ".hgsigs")).isEqualTo("base\nours\ntheirs\n");
            var g = (io.github.search5.hg4j.model.GraftOutcome.Applied) hg.graft().setDestination(ours)
                    .setSources(List.of(theirs)).setUnionHgsigs(true).setUser(USER).call();
            assertThat(cat(hg, g.steps().get(0).result(), ".hgsigs")).isEqualTo("base\nours\ntheirs\n");
        }
    }

    @Test
    void tagTimeoutStopsBeforeWriting() throws Exception {
        try (Hg hg = init(work.resolve("r"))) {
            NodeId c1 = commit(hg, new ParentSpec.Root(), "a", "1\n");
            assertStops(() -> hg.tag().setParent(new ParentSpec.Node(c1)).setNames(List.of("v")).setTarget(c1).setUser(USER)
                    .setTimeout(Duration.ofNanos(1)).call(), HgErrorKind.TIMEOUT);
            assertThat(work.resolve("r/.hg/store/data/~2ehgtags.i")).doesNotExist();
        }
    }

    @Test
    void signPhaseTimeoutAndCancel() throws Exception {
        Map<?, ?> v = null;
        for (Object o : (List<?>) Vectors.json("S12", "sign.json.xz")) {
            if ("first".equals(((Map<?, ?>) o).get("id"))) {
                v = (Map<?, ?>) o;
            }
        }
        Path root = Vectors.bundle("S12", "repos.tar.xz").freshCopy((String) v.get("repo"));
        try (Hg hg = Hg.open(root.resolve((String) v.get("repo")), options())) {
            NodeId parent = NodeId.fromHex((String) v.get("parent"));
            NodeId target = NodeId.fromHex((String) ((List<?>) v.get("targets")).get(0));
            byte[] sig = Base64.getDecoder().decode((String) ((List<?>) v.get("sigs")).get(0));
            assertStops(() -> hg.sign().setParent(new ParentSpec.Node(parent)).setUser(USER).setTargets(List.of(target))
                    .setSignatures(List.of(sig)).setTimeout(Duration.ofNanos(1)).call(), HgErrorKind.TIMEOUT);
            assertStops(() -> hg.sign().setParent(new ParentSpec.Node(parent)).setUser(USER).setTargets(List.of(target))
                    .setSignatures(List.of(sig)).setProgressMonitor(CANCELLED).call(), HgErrorKind.CANCELLED);
            SignResult r = hg.sign().setParent(new ParentSpec.Node(parent)).setUser(USER).setDate(WHEN)
                    .setTargets(List.of(target)).setSignatures(List.of(sig)).setPhase(Phase.SECRET).call();
            try (var cur = hg.includingSecret().log().setStart(r.node()).setMaxCount(1).call()) {
                assertThat(cur.iterator().next().phase()).isEqualTo(Phase.SECRET);
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    // ------------------------------------------------------------------ request hooks

    private static HgHooks rejectTransaction(List<String> calls) {
        return HgHooks.builder().onPreTransaction(ctx -> {
            calls.add(ctx.operation().name());
            return false;
        }).build();
    }

    private static void assertHook(org.assertj.core.api.ThrowableAssert.ThrowingCallable c) {
        assertThatThrownBy(c).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.HOOK));
    }

    @Test
    void requestHooksGuardPhaseRebuildPullAndUnbundle() throws Exception {
        try (Hg hg = init(work.resolve("r")); Hg other = init(work.resolve("o"))) {
            NodeId c1 = commit(hg, new ParentSpec.Root(), "a", "1\n");
            Path bundle = work.resolve("b.hg");
            hg.bundle().setOutput(bundle).setAll(true).call();
            List<String> calls = new ArrayList<>();
            HgHooks h = rejectTransaction(calls);
            assertHook(() -> hg.phase().setRevisions(List.of(c1)).setPhase(Phase.PUBLIC).setHooks(h).call());
            Files.writeString(work.resolve("r/.hg/store/fncache"), "");
            assertHook(() -> hg.rebuildFncache().setHooks(h).call());
            assertHook(() -> other.pull().setSource(work.resolve("r").toString()).setHooks(h).call());
            assertHook(() -> other.unbundle().setSource(bundle).setHooks(h).call());
            assertThat(calls).hasSize(4);
            assertThat(work.resolve("o/.hg/store/00changelog.i")).doesNotExist();
        }
    }

    @Test
    void requestHooksReachTheSourceHooksOfBundleAndFork() throws Exception {
        Path dir = work.resolve("r");
        try (Hg hg = init(dir)) {
            commit(hg, new ParentSpec.Root(), "a", "1\n");
        }
        Files.writeString(dir.resolve(".hg/hgrc"), "[hooks]\npreoutgoing.g = java:guard\n");
        List<String> calls = new ArrayList<>();
        HgHooks h = HgHooks.builder().named("guard", ctx -> {
            calls.add("g");
            return false;
        }).build();
        try (Hg hg = Hg.open(dir, options())) {
            Path out = work.resolve("b.hg");
            assertHook(() -> hg.bundle().setOutput(out).setAll(true).setHooks(h).call());
            assertThat(out).doesNotExist();
            Path fork = work.resolve("f");
            assertHook(() -> hg.fork().setDestination(fork).setHooks(h).call());
            assertThat(fork).doesNotExist();
            assertThat(calls).hasSize(2);
        }
    }

    /** The request hooks of the remaining write commands also reject before anything is written. */
    @Test
    void requestHooksGuardBookmarkCommitTagAndTheMergingCommands() throws Exception {
        try (Hg hg = init(work.resolve("r"))) {
            NodeId base = commit(hg, new ParentSpec.Root(), "a", "1\n");
            NodeId ours = commit(hg, new ParentSpec.Node(base), "b", "2\n");
            NodeId theirs = commit(hg, new ParentSpec.Node(base), "c", "3\n");
            byte[] before = Files.readAllBytes(work.resolve("r/.hg/store/00changelog.i"));
            List<String> calls = new ArrayList<>();
            HgHooks h = rejectTransaction(calls);
            assertHook(() -> hg.bookmark().setName("m").setTarget(base).setHooks(h).call());
            assertHook(() -> hg.commit().setParent(new ParentSpec.Node(ours)).setUser(USER).setMessage("m").setDate(WHEN)
                    .addChange(new FileChange.Put(io.github.search5.hg4j.RepoPath.of("d"), FileContent.of(new byte[] {'d'}), null)).setHooks(h).call());
            assertHook(() -> hg.tag().setParent(new ParentSpec.Node(ours)).setNames(List.of("v")).setTarget(base).setUser(USER)
                    .setHooks(h).call());
            assertHook(() -> hg.merge().setP1(ours).setP2(theirs).setUser(USER).setMessage("m").setDate(WHEN).setHooks(h).call());
            assertHook(() -> hg.squash().setP1(ours).setP2(theirs).setUser(USER).setMessage("m").setDate(WHEN).setHooks(h).call());
            assertHook(() -> hg.graft().setDestination(ours).setSources(List.of(theirs)).setUser(USER).setDate(WHEN).setHooks(h).call());
            assertThat(calls).hasSize(6);
            assertThat(Files.readAllBytes(work.resolve("r/.hg/store/00changelog.i"))).isEqualTo(before);
            assertThat(work.resolve("r/.hg/bookmarks")).doesNotExist();
        }
    }
}
