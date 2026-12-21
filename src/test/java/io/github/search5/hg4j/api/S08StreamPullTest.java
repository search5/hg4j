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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgFormatException;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.PartParam;
import io.github.search5.hg4j.model.PullResult;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * Exchange tests for stream receiving (S08 section 10, R-88, R-89) against real hg's {@code hg serve}: when enabled, revlog files
 * arrive byte for byte; it is off by default; when it does not apply, the pull falls back to a plain pull; and real hg verifies
 * the received repository. A malformed stream (unknown requirement, a name outside the repository, a count mismatch, a cut
 * midway, a size cap, a deadline) leaves no trace in the repository.
 */
class S08StreamPullTest {
    private static RepoBundle repos;
    private Path work;
    private final List<AutoCloseable> closers = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(TestHg.available(), "hg 가 없다");
        synchronized (S08StreamPullTest.class) {
            if (repos == null) {
                repos = Vectors.bundle("S08", "repos.tar.xz");
            }
        }
        work = SafeFiles.newTempDir("s08stream-");
    }

    @AfterEach
    void tearDown() throws Exception {
        for (AutoCloseable c : closers) {
            c.close();
        }
        SafeFiles.deleteTree(work);
    }

    // ---- helpers

    private Path copy(String name, String as) throws IOException {
        Path src = repos.master().resolve(name);
        Path dst = work.resolve(as);
        try (Stream<Path> s = Files.walk(src)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Path d = dst.resolve(src.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(d);
                } else {
                    Files.createDirectories(d.getParent());
                    Files.copy(p, d);
                }
            }
        }
        return dst;
    }

    private RemoteFixtures.Proxy remote(Path srcRepo, List<String> config, Map<String, Object> proxyOpts) throws Exception {
        RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, srcRepo, config);
        closers.add(serve);
        RemoteFixtures.Proxy proxy = new RemoteFixtures.Proxy(serve.port, proxyOpts, Map.of());
        closers.add(proxy);
        return proxy;
    }

    private static String url(RemoteFixtures.Proxy p) {
        return "http://127.0.0.1:" + p.port + "/";
    }

    private static HgEnvironment env(HgLimits limits) {
        HgEnvironment.Builder b = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build());
        if (limits != null) {
            b.limits(limits);
        }
        return b.build();
    }

    private static Hg open(Path repo) throws Exception {
        return Hg.open(repo, OpenOptions.defaults().environment(env(null)));
    }

    private static String hg(Path repo, String... args) throws Exception {
        List<String> a = new ArrayList<>(List.of("-R", repo.toString()));
        a.addAll(List.of(args));
        TestHg.Out o = TestHg.run(repo.getParent(), a.toArray(new String[0]));
        assertThat(o.rc()).as(o.out()).isZero();
        return o.out();
    }

    private static List<String> getbundleArgNames(RemoteFixtures.Proxy p) {
        List<String> out = new ArrayList<>();
        for (RemoteFixtures.Entry e : p.log) {
            if (e.cmd().equals("getbundle")) {
                e.args().forEach(kv -> out.add(kv[0] + "=" + kv[1]));
            }
        }
        return out;
    }

    private static List<String> cmds(RemoteFixtures.Proxy p) {
        List<String> out = new ArrayList<>();
        for (RemoteFixtures.Entry e : p.log) {
            if (!e.cmd().isEmpty()) {
                out.add(e.cmd());
            }
        }
        return out;
    }

    private static Map<String, String> hgTree(Path repo) throws Exception {
        Map<String, String> out = new TreeMap<>();
        Path hg = repo.resolve(".hg");
        try (Stream<Path> s = Files.walk(hg)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = hg.relativize(p).toString();
                if (rel.startsWith("cache") || rel.startsWith("wcache") || rel.contains("lock")) {
                    continue;
                }
                out.put(rel, Files.isDirectory(p) ? "dir" : HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(p))));
            }
        }
        return out;
    }

    /** The source's revlog files exist byte for byte in the received repository. */
    private static int assertSameStoreFiles(Path src, Path dst) throws Exception {
        Path ss = src.resolve(".hg/store");
        int n = 0;
        try (Stream<Path> s = Files.walk(ss)) {
            for (Path p : (Iterable<Path>) s.filter(Files::isRegularFile)::iterator) {
                String rel = ss.relativize(p).toString();
                if (!(rel.startsWith("data/") || rel.startsWith("00changelog.") || rel.startsWith("00manifest."))) {
                    continue;
                }
                assertThat(Files.readAllBytes(dst.resolve(".hg/store").resolve(rel))).as(rel).isEqualTo(Files.readAllBytes(p));
                n++;
            }
        }
        assertThat(n).isGreaterThan(3);
        return n;
    }

    private static List<String> sortedLines(Path f) throws IOException {
        List<String> l = new ArrayList<>(Files.readAllLines(f, StandardCharsets.ISO_8859_1));
        l.sort(null);
        return l;
    }

    private void assertNoLeftovers(Path repo) throws IOException {
        try (Stream<Path> s = Files.walk(repo.resolve(".hg"))) {
            assertThat(s.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("pull-") || n.startsWith("stream") || n.equals("journal")
                    || n.endsWith(".tmp") || n.startsWith("journal.")).toList()).isEmpty();
        }
    }

    // ---- when enabled, the data is received as a stream

    @Test
    void streamIsReceivedAsRevlogFilesByteForByte() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("empty", "dst");
        RemoteFixtures.Proxy proxy = remote(src, List.of(), Map.of());
        try (Hg h = open(dst)) {
            PullResult r = h.pull().setSource(url(proxy)).setStream(true).setTimeout(Duration.ofSeconds(60)).call();
            assertThat(r.newNodes()).hasSize(5);
            assertThat(r.bookmarkMoves()).extracting(m -> m.name()).containsExactlyInAnyOrder("main", "side");
        }
        assertThat(cmds(proxy).stream().filter(c -> Set.of("getbundle", "stream_out", "changegroup").contains(c)).toList())
                .containsExactly("getbundle");
        assertThat(getbundleArgNames(proxy)).contains("stream=1", "cg=0", "bookmarks=1").noneMatch(a -> a.startsWith("phases="));
        assertSameStoreFiles(src, dst);
        assertThat(sortedLines(dst.resolve(".hg/store/fncache"))).isEqualTo(sortedLines(src.resolve(".hg/store/fncache")));
        assertThat(hg(dst, "verify", "-q")).isEmpty();
        // everything received from a publishing server is public (even if the server-side repository files contain drafts)
        assertThat(hg(dst, "log", "-T", "{phase}\n", "-r", "all()")).isEqualTo("public\n".repeat(5));
        assertThat(hg(dst, "bookmarks")).isEqualTo(hg(src, "bookmarks"));
        assertNoLeftovers(dst);
        // one transaction: rollback restores everything, bookmarks included, to the state before the operation (an empty repository) (R-89)
        TestHg.Out rb = TestHg.run(work, "-R", dst.toString(), "--config", "ui.rollback=1", "rollback", "-f");
        assertThat(rb.rc()).as(rb.out()).isZero();
        assertThat(hg(dst, "log", "-T", "{node}\n")).isEmpty();
        assertThat(hg(dst, "bookmarks")).contains("no bookmarks set");
    }

    @Test
    void streamIsOffByDefaultEvenForARemoteThatPrefersIt() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("empty", "dst");
        RemoteFixtures.Proxy proxy = remote(src, List.of("server.preferuncompressed=true"), Map.of());
        try (Hg h = open(dst)) {
            assertThat(h.pull().setSource(url(proxy)).call().newNodes()).hasSize(5);
        }
        assertThat(getbundleArgNames(proxy)).noneMatch(a -> a.startsWith("stream=")).contains("cg=1");
        assertThat(hg(dst, "verify", "-q")).isEmpty();
        try (Hg h = open(copy("empty", "dst2"))) {
            h.pull().setSource(url(proxy)).setStream(false).call();
        }
        assertThat(getbundleArgNames(proxy).stream().filter(a -> a.startsWith("stream=")).toList()).isEmpty();
    }

    @Test
    void whenStreamDoesNotFitTheCommandPullsNormally() throws Exception {
        Path src = copy("src", "src");
        RemoteFixtures.Proxy proxy = remote(src, List.of(), Map.of());
        // non-empty repository
        Path part = copy("part", "dstPart");
        try (Hg h = open(part)) {
            assertThat(h.pull().setSource(url(proxy)).setStream(true).call().newNodes()).isNotEmpty();
        }
        assertThat(hg(part, "verify", "-q")).isEmpty();
        // a pull with selected revisions, and receiving as secret
        Path d2 = copy("empty", "d2");
        try (Hg h = open(d2)) {
            h.pull().setSource(url(proxy)).setStream(true).setBranches(List.of("default")).call();
        }
        Path d3 = copy("empty", "d3");
        try (Hg h = open(d3)) {
            h.pull().setSource(url(proxy)).setStream(true).setNewAsSecret(true).call();
        }
        assertThat(getbundleArgNames(proxy)).noneMatch(a -> a.startsWith("stream="));
        assertThat(hg(d3, "log", "-T", "{phase}\n", "-r", "0")).isEqualTo("secret\n");
        assertThat(hg(d2, "verify", "-q")).isEmpty();
    }

    @Test
    void differentFormatAndABigFileAreReceivedAndRequirementsFollowTheStream() throws Exception {
        Path old = work.resolve("old");
        assertThat(TestHg.run(work, "init", old.toString(), "--config", "format.usegeneraldelta=0", "--config", "format.sparse-revlog=0",
                "--config", "format.use-persistent-nodemap=false").rc()).isZero();
        byte[] big = new byte[3 << 20];
        new java.util.Random(7).nextBytes(big);
        Files.write(old.resolve("big.bin"), big);
        Files.createDirectories(old.resolve("Dir.d/Sub.i"));
        Files.writeString(old.resolve("Dir.d/Sub.i/File.D"), "one\n");
        assertThat(TestHg.run(old, "-R", old.toString(), "ci", "-qAm", "one", "-d", "0 0").rc()).isZero();
        big[100] ^= 1;
        Files.write(old.resolve("big.bin"), big);
        Files.writeString(old.resolve("Dir.d/Sub.i/File.D"), "one\ntwo\n");
        assertThat(TestHg.run(old, "-R", old.toString(), "ci", "-qm", "two", "-d", "1 0").rc()).isZero();
        Path dst = copy("empty", "dst");
        assertThat(sortedLines(dst.resolve(".hg/store/requires"))).contains("generaldelta", "sparserevlog");
        RemoteFixtures.Proxy proxy = remote(old, List.of(), Map.of());
        try (Hg h = open(dst)) {
            assertThat(h.pull().setSource(url(proxy)).setStream(true).call().newNodes()).hasSize(2);
        }
        assertThat(sortedLines(dst.resolve(".hg/store/requires"))).doesNotContain("generaldelta", "sparserevlog").contains("revlogv1");
        assertSameStoreFiles(old, dst);
        assertThat(Files.exists(dst.resolve(".hg/store/data/big.bin.d"))).isTrue();
        assertThat(hg(dst, "verify", "-q")).isEmpty();
        assertThat(sortedLines(dst.resolve(".hg/store/fncache"))).isEqualTo(sortedLines(old.resolve(".hg/store/fncache")));
        // writing continues on the received repository: when the remote gains revisions, a plain pull fetches them incrementally
        Files.writeString(old.resolve("more"), "m\n");
        assertThat(TestHg.run(old, "-R", old.toString(), "ci", "-qAm", "three", "-d", "2 0").rc()).isZero();
        try (Hg h = open(dst)) {
            assertThat(h.pull().setSource(url(proxy)).setStream(true).call().newNodes()).hasSize(1);
        }
        assertThat(hg(dst, "verify", "-q")).isEmpty();
        assertThat(hg(dst, "log", "-T", "{rev} ")).isEqualTo("2 1 0 ");
    }

    @Test
    void v1StreamOutIsUsedWhenTheRemoteHasNoBundle2() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("empty", "dst");
        RemoteFixtures.Proxy proxy = remote(src, List.of(), Map.of("drop", List.of("bundle2", "getbundle", "known", "batch")));
        try (Hg h = open(dst)) {
            assertThat(h.pull().setSource(url(proxy)).setStream(true).call().newNodes()).hasSize(5);
        }
        assertThat(cmds(proxy)).contains("stream_out").doesNotContain("changegroup", "getbundle", "changegroupsubset");
        assertSameStoreFiles(src, dst);
        assertThat(hg(dst, "verify", "-q")).isEmpty();
        assertThat(hg(dst, "bookmarks")).isEqualTo(hg(src, "bookmarks"));
        assertThat(hg(dst, "log", "-T", "{phase}\n", "-r", "0")).isEqualTo("public\n");
        assertNoLeftovers(dst);
        // when disabled, a plain pull from the same remote
        Path d2 = copy("empty", "d2");
        try (Hg h = open(d2)) {
            h.pull().setSource(url(proxy)).call();
        }
        assertThat(cmds(proxy).stream().filter(c -> c.equals("stream_out")).count()).isEqualTo(1);
    }

    // ---- an untrusted stream: no trace is left

    private static byte[] craft(String requirements, long bytecount, long filecount, Object... nameData) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE);
        try (OutputStream p = w.beginPart("STREAM2", List.of(PartParam.mandatory("bytecount", Long.toString(bytecount)),
                PartParam.mandatory("filecount", Long.toString(filecount)), PartParam.mandatory("requirements", requirements)))) {
            for (int i = 0; i < nameData.length; i += 2) {
                byte[] name = ((String) nameData[i]).getBytes(StandardCharsets.ISO_8859_1);
                byte[] data = ((String) nameData[i + 1]).getBytes(StandardCharsets.ISO_8859_1);
                p.write('s');
                p.write(name.length);
                p.write(data.length);
                p.write(name);
                p.write(data);
            }
        }
        w.finish();
        w.close();
        return out.toByteArray();
    }

    private int seq;

    private void expectCleanRejection(Map<String, Object> proxyOpts, Class<? extends HgException> type) throws Exception {
        seq++;
        Path src = copy("src", "src" + seq);
        Path dst = copy("empty", "dst" + seq);
        Map<String, String> before = hgTree(dst);
        RemoteFixtures.Proxy proxy = remote(src, List.of(), proxyOpts);
        try (Hg h = open(dst)) {
            assertThatThrownBy(() -> h.pull().setSource(url(proxy)).setStream(true).setTimeout(Duration.ofSeconds(60)).call())
                    .isInstanceOf(type);
        }
        assertThat(hgTree(dst)).isEqualTo(before);
        assertNoLeftovers(dst);
        try (Stream<Path> s = Files.walk(work)) {
            assertThat(s.map(p -> p.getFileName().toString()).filter(n -> n.contains("evil")).toList()).isEmpty();
        }
    }

    @Test
    void anUnknownRequirementIsRejectedBeforeAnythingIsWritten() throws Exception {
        byte[] bundle = craft("revlogv1%2Cexp-nothing-we-know", 1, 1, "data/a.i", "x");
        expectCleanRejection(Map.of("replace", List.of("getbundle", bundle)), HgRepositoryException.class);
    }

    @Test
    void aNameThatEscapesTheStoreIsRejected() throws Exception {
        for (String name : new String[] {"../../evil.i", "/tmp/evil.i", "data/../../../evil.i", "data/a/../../evil.i"}) {
            byte[] bundle = craft("revlogv1", 1, 1, name, "x");
            expectCleanRejection(Map.of("replace", List.of("getbundle", bundle)), HgFormatException.class);
        }
    }

    @Test
    void wrongCountsAndTruncatedStreamsAreRejected() throws Exception {
        expectCleanRejection(Map.of("replace", List.of("getbundle", craft("revlogv1", 1, 2, "data/a.i", "x"))), HgFormatException.class);
        expectCleanRejection(Map.of("replace", List.of("getbundle", craft("revlogv1", 9, 1, "data/a.i", "x"))), HgFormatException.class);
        // cut off in the middle of the actual response
        for (int pct : new int[] {-10, -50, -95}) {
            expectCleanRejection(Map.of("truncate", List.of("getbundle", pct)), HgException.class);
        }
    }

    @Test
    void theReceiveLimitStopsAStreamAndLeavesNothing() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("empty", "dst");
        Map<String, String> before = hgTree(dst);
        RemoteFixtures.Proxy proxy = remote(src, List.of(), Map.of());
        try (Hg h = open(dst)) {
            assertThatThrownBy(() -> h.pull().setSource(url(proxy)).setStream(true).setMaxReceiveBytes(1500L).call())
                    .isInstanceOf(HgLimitException.class);
        }
        assertThat(hgTree(dst)).isEqualTo(before);
        assertNoLeftovers(dst);
    }

    @Test
    void theDeadlineEndsASlowStreamAndLeavesNothing() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("empty", "dst");
        Map<String, String> before = hgTree(dst);
        RemoteFixtures.Proxy proxy = remote(src, List.of(), Map.of("delay_ms", 20000, "delay_cmd", "getbundle"));
        long t0 = System.nanoTime();
        try (Hg h = Hg.open(dst, OpenOptions.defaults().environment(env(HgLimits.builder().readTimeout(Duration.ofSeconds(30)).build())))) {
            assertThatThrownBy(() -> h.pull().setSource(url(proxy)).setStream(true).setTimeout(Duration.ofSeconds(2)).call())
                    .isInstanceOfSatisfying(HgCancelledException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.TIMEOUT));
        }
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(15));
        assertThat(hgTree(dst)).isEqualTo(before);
        assertNoLeftovers(dst);
    }

    @Test
    void transactionHooksRunOnceAndNoChangegroupHooksRun() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("empty", "dst");
        Path log = work.resolve("hooks.log");
        Files.writeString(dst.resolve(".hg/hgrc"), "[hooks]\n"
                + "pretxnopen.t = echo pretxnopen $HG_SOURCE $HG_TXNNAME >> " + log + "\n"
                + "pretxnclose.t = echo pretxnclose $HG_SOURCE >> " + log + "\n"
                + "txnclose.t = echo txnclose $HG_SOURCE >> " + log + "\n"
                + "pretxnchangegroup.t = echo pretxnchangegroup >> " + log + "\n"
                + "changegroup.t = echo changegroup >> " + log + "\n"
                + "incoming.t = echo incoming >> " + log + "\n"
                + "pretxnclose-bookmark.t = echo bookmark $HG_BOOKMARK >> " + log + "\n");
        RemoteFixtures.Proxy proxy = remote(src, List.of(), Map.of());
        try (Hg h = open(dst)) {
            h.pull().setSource(url(proxy)).setStream(true).call();
        }
        List<String> lines = Files.readAllLines(log);
        assertThat(lines).contains("pretxnclose pull", "txnclose pull", "bookmark main", "bookmark side")
                .doesNotContain("changegroup", "incoming", "pretxnchangegroup");
        // HG_TXNNAME is pull + newline + the source URL (S03 8.3)
        assertThat(lines).anyMatch(l -> l.startsWith("pretxnopen pull http://"));
        assertThat(lines.stream().filter(l -> l.startsWith("pretxnopen")).count()).isEqualTo(1);
    }

    // ---- stream format of a clone bundle (R-88: only when requested explicitly)

    /** S04 E-55c: the {@code phaseroots} carried in the stream file of a clone bundle are placed regardless of the receiver's publishing setting. */
    @Test
    void aStreamCloneBundleWithPhaseRootsKeepsTheDraftPhase() throws Exception {
        Path src = copy("src", "src");
        Files.writeString(src.resolve(".hg/hgrc"), "[phases]\npublish=false\n", java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND);
        hg(src, "phase", "--draft", "--force", "-r", "all()");
        Path file = work.resolve("draft-stream.hg");
        hg(src, "bundle", "-q", "-a", "-t", "none-v2;stream=v2", file.toString());
        RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of());
        closers.add(serve);
        RemoteFixtures.Proxy proxy = new RemoteFixtures.Proxy(serve.port, Map.of(), Map.of("draft-stream.hg", Files.readAllBytes(file)));
        closers.add(proxy);
        Files.writeString(src.resolve(".hg/clonebundles.manifest"),
                url(proxy) + "static/draft-stream.hg BUNDLESPEC=none-v2%3Bstream%3Dv2\n", StandardCharsets.UTF_8);
        Path dst = copy("empty", "dst");
        try (Hg h = open(dst)) {
            PullResult r = h.pull().setSource(url(proxy)).setStream(true).call();
            assertThat(r.usedCloneBundle()).isTrue();
            assertThat(r.newNodes()).hasSize(5);
        }
        assertThat(hg(dst, "log", "-T", "{phase} ")).isEqualTo(hg(src, "log", "-T", "{phase} ")).contains("draft").doesNotContain("public");
        assertThat(Files.readString(dst.resolve(".hg/store/phaseroots"))).isEqualTo(Files.readString(src.resolve(".hg/store/phaseroots")));
        assertNoLeftovers(dst);
    }

    private RemoteFixtures.Proxy cloneBundleRemote(Path src) throws Exception {
        byte[] file = Files.readAllBytes(repos.master().resolve("cb-stream.hg"));
        RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of());
        closers.add(serve);
        RemoteFixtures.Proxy proxy = new RemoteFixtures.Proxy(serve.port, Map.of(), Map.of("cb-stream.hg", file));
        closers.add(proxy);
        Files.writeString(src.resolve(".hg/clonebundles.manifest"),
                url(proxy) + "static/cb-stream.hg BUNDLESPEC=none-v2%3Bstream%3Dv2\n", StandardCharsets.UTF_8);
        return proxy;
    }

    @Test
    void aStreamCloneBundleIsUsedOnlyWhenStreamIsOnAndAppliesInOneTransaction() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("empty", "dst");
        RemoteFixtures.Proxy proxy = cloneBundleRemote(src);
        try (Hg h = open(dst)) {
            PullResult r = h.pull().setSource(url(proxy)).setStream(true).call();
            assertThat(r.usedCloneBundle()).isTrue();
            assertThat(r.newNodes()).hasSize(5);
        }
        List<String> flow = new ArrayList<>();
        for (RemoteFixtures.Entry e : proxy.log) {
            flow.add(e.path().startsWith("/static/") ? "static" : e.cmd());
        }
        assertThat(flow.indexOf("static")).isGreaterThan(flow.indexOf("capabilities")).isLessThan(flow.lastIndexOf("getbundle"));
        assertSameStoreFiles(src, dst);
        assertThat(hg(dst, "verify", "-q")).isEmpty();
        assertThat(hg(dst, "bookmarks")).isEqualTo(hg(src, "bookmarks"));
        TestHg.Out rb = TestHg.run(work, "-R", dst.toString(), "--config", "ui.rollback=1", "rollback", "-f");
        assertThat(rb.rc()).as(rb.out()).isZero();
        assertThat(hg(dst, "log", "-T", "{node}\n")).isEmpty();
        // when disabled (the default), the entry is filtered out of the list and a plain pull is used
        Path off = copy("empty", "off");
        proxy.log.clear();
        try (Hg h = open(off)) {
            PullResult r = h.pull().setSource(url(proxy)).call();
            assertThat(r.usedCloneBundle()).isFalse();
            assertThat(r.newNodes()).hasSize(5);
        }
        assertThat(proxy.log.stream().map(RemoteFixtures.Entry::path).filter(x -> x.startsWith("/static/")).toList()).isEmpty();
    }

    @Test
    void aBadStreamCloneBundleLeavesNoTraceAndTheRemoteIsNotAskedAgain() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("empty", "dst");
        Map<String, String> before = hgTree(dst);
        byte[] bad = craft("revlogv1%2Cexp-nothing-we-know", 1, 1, "data/a.i", "x");
        RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of());
        closers.add(serve);
        RemoteFixtures.Proxy proxy = new RemoteFixtures.Proxy(serve.port, Map.of(), Map.of("cb-stream.hg", bad));
        closers.add(proxy);
        Files.writeString(src.resolve(".hg/clonebundles.manifest"),
                url(proxy) + "static/cb-stream.hg BUNDLESPEC=none-v2%3Bstream%3Dv2\n", StandardCharsets.UTF_8);
        try (Hg h = open(dst)) {
            assertThatThrownBy(() -> h.pull().setSource(url(proxy)).setStream(true).call()).isInstanceOf(HgRepositoryException.class);
        }
        assertThat(hgTree(dst)).isEqualTo(before);
        assertNoLeftovers(dst);
    }
}
