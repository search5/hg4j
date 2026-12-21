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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.BufferedOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Scale and interruption follow-ups for S08 remote pull: the hook's {@code HG_URL} carries no password; while a slow remote is
 * being received, another write to the same repository (a push by real hg) completes; when a large file transfer is cut off
 * midway, the repository and temporary files stay intact; and the draft roots (phaseroots) of a non-publishing remote follow
 * real hg through both paths (phase-heads in bundle2 and the old listkeys).
 */
class S08ScaleRulesTest {
    private Path work;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        work = SafeFiles.newTempDir("s08scale-");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private static HgEnvironment env() {
        return HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
    }

    private Path makeSrc(String name, int commits) throws Exception {
        Path src = work.resolve(name);
        assertThat(TestHg.run(work, "init", src.toString()).rc()).isZero();
        for (int i = 1; i <= commits; i++) {
            Files.writeString(src.resolve("f" + i), "x" + i + "\n");
            assertThat(TestHg.run(src, "add", "f" + i).rc()).isZero();
            // the time and user are pinned so the node is the same on every run: real hg also resolves the nonexistent number "4" as a hex prefix (observed 2026-12-04),
            // so on runs where the node starts with 4, #4 succeeded and the test was flaky
            assertThat(TestHg.run(src, "commit", "-m", "c" + i, "-d", "0 0", "-u", "t").rc()).isZero();
        }
        return src;
    }

    private static List<Path> stray(Path repo) throws Exception {
        try (Stream<Path> s = Files.walk(repo.resolve(".hg"))) {
            return s.filter(p -> {
                String n = p.getFileName().toString();
                return n.startsWith("recv-") || n.startsWith("pull-") || n.startsWith("unbundle-") || n.endsWith(".tmp")
                        || n.equals("journal");
            }).toList();
        }
    }

    // ---- the hook's HG_URL carries no password (real hg keeps it verbatim: a deliberate decision to be stricter than the original)
    @Test
    void theHookUrlCarriesNoPassword() throws Exception {
        Path src = makeSrc("src", 2);
        Path dst = work.resolve("dst");
        assertThat(TestHg.run(work, "init", dst.toString()).rc()).isZero();
        Path seen = work.resolve("hookurl.txt");
        Files.writeString(dst.resolve(".hg/hgrc"), "[hooks]\nincoming = echo \"$HG_URL\" > " + seen + "\n"
                + "pretxnchangegroup = echo \"$HG_URL\" >> " + seen + "\n");
        try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of());
                Hg h = Hg.open(dst, OpenOptions.defaults().environment(env()))) {
            assertThat(h.pull().setSource("http://usr:pw-QZ%40x@127.0.0.1:" + serve.port + "/").call().newNodes()).hasSize(2);
        }
        String text = Files.readString(seen);
        assertThat(text).contains("127.0.0.1").doesNotContain("pw-QZ").doesNotContain("pw-QZ%40x");
        try (Stream<Path> walk = Files.walk(dst.resolve(".hg"))) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                assertThat(new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1)).as(p.toString()).doesNotContain("pw-QZ");
            }
        }
    }

    // ---- while a slow remote is being received, a push by real hg to the same repository completes
    @Test
    void aPushIntoTheRepositoryFinishesWhileASlowPullDownloads() throws Exception {
        Path src = makeSrc("src", 4);
        Path dst = work.resolve("dst");
        assertThat(TestHg.run(work, "init", dst.toString()).rc()).isZero();
        Path other = work.resolve("other");
        assertThat(TestHg.run(work, "clone", "-q", "-r", "1", src.toString(), other.toString()).rc()).isZero();
        try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of());
                RemoteFixtures.Proxy proxy = new RemoteFixtures.Proxy(serve.port, Map.of("delay_cmd", "getbundle", "delay_ms", 3000),
                        Map.of());
                Hg h = Hg.open(dst, OpenOptions.defaults().environment(env()))) {
            CompletableFuture<Integer> pull = CompletableFuture.supplyAsync(() -> {
                try {
                    return h.pull().setSource("http://127.0.0.1:" + proxy.port + "/").call().newNodes().size();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            TimeUnit.MILLISECONDS.sleep(800);
            assertThat(pull.isDone()).isFalse();
            long t0 = System.nanoTime();
            TestHg.Out push = TestHg.run(other, "push", dst.toString());
            long took = (System.nanoTime() - t0) / 1_000_000;
            assertThat(push.rc()).as(push.out()).isZero();
            assertThat(took).as("push 가 느린 pull 이 끝나기를 기다리지 않는다").isLessThan(2500);
            assertThat(pull.isDone()).as("push 가 끝났을 때 pull 은 아직 받는 중").isFalse();
            assertThat(pull.get(60, TimeUnit.SECONDS)).isEqualTo(2); // only the remaining two are applied
        }
        assertThat(TestHg.run(work, "-R", dst.toString(), "verify", "-q").rc()).isZero();
        assertThat(TestHg.run(dst, "log", "-T", "{rev} ").out().trim()).isEqualTo("3 2 1 0");
        assertThat(stray(dst)).isEmpty();
    }

    // ---- the connection is cut off midway through a large file
    @Test
    @Tag("heavy")
    void aConnectionCutInTheMiddleOfALargeFileLeavesNothingBehind() throws Exception {
        Path src = work.resolve("src");
        assertThat(TestHg.run(work, "init", src.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
        java.util.SplittableRandom rnd = new java.util.SplittableRandom(7);
        try (OutputStream o = new BufferedOutputStream(Files.newOutputStream(src.resolve("big")), 1 << 16)) {
            byte[] line = new byte[64];
            for (int i = 0; i < 96 * (1 << 14); i++) { // 96 MiB, 64-byte lines, characters that hardly compress
                for (int k = 0; k < 63; k++) {
                    line[k] = (byte) (33 + rnd.nextInt(90));
                }
                line[63] = '\n';
                o.write(line);
            }
        }
        assertThat(TestHg.run(src, "add", "big").rc()).isZero();
        assertThat(TestHg.run(src, "commit", "-m", "big").rc()).isZero();
        Path dst = work.resolve("dst");
        assertThat(TestHg.run(work, "init", dst.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
        try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of());
                TamperProxy cut = new TamperProxy(serve.port, Set.of(), Map.of(), "getbundle", 40L << 20);
                Hg h = Hg.open(dst, OpenOptions.defaults().environment(env()))) {
            assertThatThrownBy(() -> h.pull().setSource("http://127.0.0.1:" + cut.port + "/").call())
                    .isInstanceOf(HgException.class);
        }
        assertThat(TestHg.run(dst, "log", "-T", "{rev} ").out().trim()).isEmpty();
        assertThat(TestHg.run(work, "-R", dst.toString(), "verify", "-q").rc()).isZero();
        assertThat(stray(dst)).isEmpty();
        // after the cut, receiving again transfers everything intact from the start
        try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of());
                Hg h = Hg.open(dst, OpenOptions.defaults().environment(env()))) {
            assertThat(h.pull().setSource("http://127.0.0.1:" + serve.port + "/").call().newNodes()).hasSize(1);
        }
        assertThat(TestHg.run(work, "-R", dst.toString(), "verify", "-q").rc()).isZero();
        assertThat(stray(dst)).isEmpty();
    }

    // ---- draft roots of a non-publishing remote: both paths, phase-heads in bundle2 and the old listkeys, match real hg
    // S10 B-27: the remote's drafts arrive as they are, regardless of the receiving repository's settings (hg init defaults, publishing true)
    @Test
    void aNonPublishingRemotesPhaseRootsFollowOnBothPaths() throws Exception {
        Path src = makeSrc("src", 5);
        assertThat(TestHg.run(src, "phase", "--public", "-r", "1").rc()).isZero();
        // one more diverging draft branch (two roots)
        assertThat(TestHg.run(src, "update", "-q", "-r", "2").rc()).isZero();
        Files.writeString(src.resolve("side"), "s\n");
        assertThat(TestHg.run(src, "add", "side").rc()).isZero();
        assertThat(TestHg.run(src, "commit", "-m", "side").rc()).isZero();
        String want = TestHg.run(src, "log", "-r", "0:5", "-T", "{rev}:{phase} ").out().trim();
        assertThat(want).isEqualTo("0:public 1:public 2:draft 3:draft 4:draft 5:draft");
        for (boolean legacy : new boolean[] {false, true}) {
            Path mine = work.resolve(legacy ? "mine-legacy" : "mine");
            Path theirs = work.resolve(legacy ? "hg-legacy" : "hg");
            assertThat(TestHg.run(work, "init", mine.toString()).rc()).isZero();
            assertThat(TestHg.run(work, "init", theirs.toString()).rc()).isZero();
            try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of("phases.publish=false"));
                    TamperProxy proxy = new TamperProxy(serve.port, legacy ? Set.of("bundle2") : Set.of(), Map.of(), "", 0);
                    Hg h = Hg.open(mine, OpenOptions.defaults().environment(env()))) {
                String url = "http://127.0.0.1:" + proxy.port + "/";
                TestHg.Out o = TestHg.run(work, "-R", theirs.toString(), "pull", url);
                assertThat(o.rc()).as(o.out()).isZero();
                assertThat(h.pull().setSource(url).call().newNodes()).hasSize(6);
            }
            String hgPhases = TestHg.run(theirs, "log", "-r", "0:5", "-T", "{rev}:{phase} ").out().trim();
            String ourPhases = TestHg.run(mine, "log", "-r", "0:5", "-T", "{rev}:{phase} ").out().trim();
            assertThat(hgPhases).as("실제 hg(legacy=" + legacy + ")").isEqualTo(want);
            assertThat(ourPhases).as("legacy=" + legacy).isEqualTo(hgPhases);
            assertThat(TestHg.run(work, "-R", mine.toString(), "verify", "-q").rc()).isZero();
        }
    }

    // ---- markers carried to a fork (S08 R-98, C-6): only markers about the transferred changesets, the same set as real hg's clone --pull
    private static final List<String> EVO = List.of("--config", "experimental.evolution=all");

    private TestHg.Out hgEvo(Path cwd, String... args) throws Exception {
        String[] all = new String[args.length + 2];
        all[0] = EVO.get(0);
        all[1] = EVO.get(1);
        System.arraycopy(args, 0, all, 2, args.length);
        return TestHg.run(cwd, all);
    }

    private void must(Path cwd, String... args) throws Exception {
        TestHg.Out o = hgEvo(cwd, args);
        assertThat(o.rc()).as(String.join(" ", args) + " : " + o.out()).isZero();
    }

    private void commitFile(Path repo, String name) throws Exception {
        Files.writeString(repo.resolve(name), name + "\n");
        must(repo, "add", name);
        must(repo, "commit", "-m", name);
    }

    private java.util.Set<String> markerPairs(Path repo) throws Exception {
        java.util.Set<String> out = new java.util.TreeSet<>();
        for (String line : hgEvo(repo, "debugobsolete").out().split("\n")) {
            String[] w = line.split(" ");
            if (w.length >= 2 && w[0].length() == 40) {
                out.add(w[0].substring(0, 8) + "->" + (w[1].length() == 40 ? w[1].substring(0, 8) : "prune"));
            }
        }
        return out;
    }

    @Test
    void aForkOfAHiddenHistoryCarriesTheMarkersAboutTheMovedChangesets() throws Exception {
        Path src = work.resolve("src");
        assertThat(TestHg.run(work, "init", src.toString()).rc()).isZero();
        commitFile(src, "a");
        commitFile(src, "b");
        Files.writeString(src.resolve("b"), "b2\n");
        must(src, "commit", "--amend", "-m", "b-new"); // b becomes hidden and b-new is the one carried over
        commitFile(src, "c");
        must(src, "update", "-q", "-r", "0");
        commitFile(src, "x");
        Files.writeString(src.resolve("x"), "x2\n");
        must(src, "commit", "--amend", "-m", "x-new");
        // unrelated branch: after z is replaced by w and w is pruned, both are hidden and not carried over, so these markers do not follow
        must(src, "update", "-q", "-r", "0");
        commitFile(src, "zfile");
        commitFile(src, "wfile");
        String z = hgEvo(src, "log", "-r", "desc(zfile)", "-T", "{node}").out().trim();
        String w = hgEvo(src, "log", "-r", "desc(wfile)", "-T", "{node}").out().trim();
        must(src, "debugobsolete", z, w);
        must(src, "debugobsolete", w);
        must(src, "update", "-q", "-r", "desc(c)");
        Path oracle = work.resolve("oracle");
        TestHg.Out cl = hgEvo(work, "clone", "-q", "--pull", src.toString(), oracle.toString());
        assertThat(cl.rc()).as(cl.out()).isZero();
        java.util.Set<String> expected = markerPairs(oracle);
        assertThat(expected).as("실제 hg 가 옮긴 marker").hasSize(2);
        Path forked = work.resolve("forked");
        HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
        try (Hg h = Hg.open(src, OpenOptions.defaults().environment(env))) {
            h.fork().setDestination(forked).call();
        }
        assertThat(TestHg.run(work, "-R", forked.toString(), "verify", "-q").rc()).isZero();
        assertThat(markerPairs(forked)).isEqualTo(expected);
    }

    // ---- relation between a fork target and its source (R3b2-16): the same successes and failures as observed with real hg 7.2 clone -U
    @Test
    void forkDestinationRelationsMatchHg() throws Exception {
        Path r = makeSrc("r", 1);
        Files.writeString(work.resolve("afile"), "file\n");
        Files.createDirectory(work.resolve("emptyd"));
        Files.createSymbolicLink(work.resolve("linkempty"), Path.of("emptyd"));
        Files.createSymbolicLink(work.resolve("dangling"), Path.of("nowhere"));
        Files.createDirectory(work.resolve("sub2"));
        Files.createDirectory(work.resolve("notempty"));
        Files.writeString(work.resolve("notempty/x"), "x");
        // name, target, does hg succeed
        Object[][] cases = {
                {"same-folder", r, false},
                {"inside-source", r.resolve("sub"), true},
                {"existing-file", work.resolve("afile"), false},
                {"symlink-to-empty-dir", work.resolve("linkempty"), true},
                {"dangling-symlink", work.resolve("dangling"), false},
                {"parent-is-a-file", work.resolve("afile/child"), false},
                {"not-empty-dir", work.resolve("notempty"), false},
                {"new-nested", work.resolve("sub2/deeper"), true},
                {"name-ends-with-dot-hg", work.resolve("newdir.hg"), true},
        };
        HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
        for (Object[] c : cases) {
            Path dest = (Path) c[1];
            boolean hgOk = (Boolean) c[2];
            Throwable err = null;
            try (Hg h = Hg.open(r, OpenOptions.defaults().environment(env))) {
                h.fork().setDestination(dest).call();
            } catch (Throwable t) {
                err = t;
            }
            assertThat(err == null).as(c[0] + (err == null ? "" : " : " + err)).isEqualTo(hgOk);
            if (!hgOk) {
                assertThat(err).as(c[0].toString()).isInstanceOf(HgException.class);
            } else {
                assertThat(TestHg.run(work, "-R", dest.toString(), "verify", "-q").rc()).as(c[0].toString()).isZero();
                assertThat(TestHg.run(dest, "log", "-T", "{rev}").out().trim()).as(c[0].toString()).isEqualTo("0");
            }
        }
        // the source stays unchanged
        assertThat(TestHg.run(work, "-R", r.toString(), "verify", "-q").rc()).isZero();
        assertThat(Files.readString(work.resolve("afile"))).isEqualTo("file\n");
        assertThat(Files.readString(work.resolve("notempty/x"))).isEqualTo("x");
    }

    // ---- shapes of the URL fragment (#...) (R3b2-20): the same results as observed with real hg 7.2 pull (revisions received, and failures)
    @Test
    void urlFragmentShapesMatchHg() throws Exception {
        Path src = makeSrc("src", 4);
        String h0 = TestHg.run(src, "log", "-r", "0", "-T", "{node}").out().trim().substring(0, 12);
        // fragment, expected result (text of the list of received revision numbers, null for a failure)
        String[][] cases = {
                {"", null}, {"0", "0"}, {"1", "1 0"}, {"tip", "3 2 1 0"}, {"null", ""}, {".", "3 2 1 0"}, {"-1", "3 2 1 0"},
                {"default", "3 2 1 0"}, {h0, "0"}, {"a::b", null}, {"0#1", null}, {"%30", "0"}, {"0%2C1", null}, {"nosuch", null},
                {"heads()", null}, {"4", null},
        };
        try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of())) {
            int n = 0;
            for (String[] c : cases) {
                Path dst = work.resolve("frag" + n++);
                assertThat(TestHg.run(work, "init", dst.toString()).rc()).isZero();
                Throwable err = null;
                try (Hg h = Hg.open(dst, OpenOptions.defaults().environment(env()))) {
                    h.pull().setSource("http://127.0.0.1:" + serve.port + "/#" + c[0]).call();
                } catch (Throwable t) {
                    err = t;
                }
                String revs = TestHg.run(dst, "log", "-T", "{rev} ").out().trim();
                if (c[1] == null) {
                    assertThat(err).as("#" + c[0]).isInstanceOf(HgException.class);
                    assertThat(revs).as("#" + c[0]).isEmpty();
                } else {
                    assertThat(err).as("#" + c[0]).isNull();
                    assertThat(revs).as("#" + c[0]).isEqualTo(c[1]);
                }
                assertThat(TestHg.run(work, "-R", dst.toString(), "verify", "-q").rc()).isZero();
            }
        }
    }

    // ---- base input for bundle creation (R3b2-17): as observed with real hg 7.2 hg bundle --base
    @Test
    void bundleBaseInputsMatchHg() throws Exception {
        Path src = makeSrc("src", 4);
        assertThat(TestHg.run(src, "phase", "--secret", "--force", "-r", "3").rc()).isZero();
        io.github.search5.hg4j.NodeId n1 = io.github.search5.hg4j.NodeId.fromHex(TestHg.run(src, "log", "-r", "1", "-T", "{node}").out().trim());
        io.github.search5.hg4j.NodeId n2 = io.github.search5.hg4j.NodeId.fromHex(TestHg.run(src, "log", "-r", "2", "-T", "{node}").out().trim());
        io.github.search5.hg4j.NodeId n3 = io.github.search5.hg4j.NodeId.fromHex(TestHg.run(src, "log", "-r", "3", "-T", "{node}").out().trim());
        io.github.search5.hg4j.NodeId unknown = io.github.search5.hg4j.NodeId.fromHex("ee".repeat(20));
        io.github.search5.hg4j.NodeId zero = io.github.search5.hg4j.NodeId.fromHex("00".repeat(20));
        record C(String name, List<io.github.search5.hg4j.NodeId> base, io.github.search5.hg4j.NodeId select, int count) {}
        List<C> cases = List.of(
                new C("unknown-base", List.of(unknown), n2, -1), // real hg: abort: unknown revision
                new C("null-base", List.of(zero), n2, 3),
                new C("base-equals-selected", List.of(n1), n1, 0),
                new C("duplicate-base", List.of(n1, n1), n2, 1),
                new C("base-is-descendant", List.of(n3), n2, 0));
        for (C c : cases) {
            Path out = work.resolve("o-" + c.name() + ".hg");
            Throwable err = null;
            io.github.search5.hg4j.model.BundleResult r = null;
            try (Hg h = Hg.open(src, OpenOptions.defaults().environment(env()))) {
                r = h.bundle().setOutput(out).setBase(c.base())
                        .setRevisions(List.of(new io.github.search5.hg4j.RevisionSelector.Node(c.select()))).call();
            } catch (Throwable t) {
                err = t;
            }
            if (c.count() < 0) {
                assertThat(err).as(c.name()).isInstanceOf(HgException.class);
                assertThat(out).as(c.name()).doesNotExist();
            } else {
                assertThat(err).as(c.name() + " " + err).isNull();
                assertThat(r.changesetCount()).as(c.name()).isEqualTo(c.count());
                assertThat(Files.exists(out)).as(c.name()).isEqualTo(c.count() > 0);
            }
        }
    }
}
