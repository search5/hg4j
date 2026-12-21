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
 * S08 원격 pull 의 규모와 끊김 후속: 훅의 {@code HG_URL} 에 비밀번호가 없다, 느린 원격에서 받는 동안 같은 저장소에
 * 다른 쓰기(실제 hg 의 push)가 끝난다, 큰 파일을 받다가 중간에 끊겨도 저장소와 임시 파일이 그대로다, 비게시 원격의 draft 뿌리(phaseroots)가
 * 두 길(bundle2 의 phase-heads 와 옛 listkeys)로 실제 hg 와 같게 따라온다.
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
            // 시각과 사용자를 고정해 node 가 매번 같다: 실제 hg 는 없는 번호 "4" 를 16진 접두로도 풀므로(관찰 2026-12-04) node 가 4 로
            // 시작하는 실행에서 #4 가 성공해 시험이 흔들렸다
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

    // ---- 훅의 HG_URL 에는 비밀번호가 없다(실제 hg 는 있는 그대로 담는다: 원본보다 엄격한 확정 결정)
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

    // ---- 느린 원격에서 받는 동안 같은 저장소에 실제 hg 의 push 가 끝난다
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
            assertThat(pull.get(60, TimeUnit.SECONDS)).isEqualTo(2); // 나머지 둘만 적용
        }
        assertThat(TestHg.run(work, "-R", dst.toString(), "verify", "-q").rc()).isZero();
        assertThat(TestHg.run(dst, "log", "-T", "{rev} ").out().trim()).isEqualTo("3 2 1 0");
        assertThat(stray(dst)).isEmpty();
    }

    // ---- 큰 파일을 받다가 연결이 중간에 끊긴다
    @Test
    @Tag("heavy")
    void aConnectionCutInTheMiddleOfALargeFileLeavesNothingBehind() throws Exception {
        Path src = work.resolve("src");
        assertThat(TestHg.run(work, "init", src.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
        java.util.SplittableRandom rnd = new java.util.SplittableRandom(7);
        try (OutputStream o = new BufferedOutputStream(Files.newOutputStream(src.resolve("big")), 1 << 16)) {
            byte[] line = new byte[64];
            for (int i = 0; i < 96 * (1 << 14); i++) { // 96 MiB, 줄 64바이트, 거의 압축되지 않는 글자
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
        // 끊김 뒤 다시 받으면 처음부터 온전히 받는다
        try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of());
                Hg h = Hg.open(dst, OpenOptions.defaults().environment(env()))) {
            assertThat(h.pull().setSource("http://127.0.0.1:" + serve.port + "/").call().newNodes()).hasSize(1);
        }
        assertThat(TestHg.run(work, "-R", dst.toString(), "verify", "-q").rc()).isZero();
        assertThat(stray(dst)).isEmpty();
    }

    // ---- 비게시 원격의 draft 뿌리: bundle2 의 phase-heads 와 옛 listkeys 두 길 모두 실제 hg 와 같다
    // S10 B-27: 받는 저장소(hg init 기본값, publish 참)의 설정과 무관하게 원격의 draft 가 그대로 온다
    @Test
    void aNonPublishingRemotesPhaseRootsFollowOnBothPaths() throws Exception {
        Path src = makeSrc("src", 5);
        assertThat(TestHg.run(src, "phase", "--public", "-r", "1").rc()).isZero();
        // 갈라지는 draft 가지 하나 더(뿌리가 둘)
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

    // ---- fork 의 marker 보존(S08 R-98, C-6): 옮기는 changeset 에 관한 marker 만, 실제 hg 의 clone --pull 과 같은 집합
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
        must(src, "commit", "--amend", "-m", "b-new"); // b 숨음, b-new 가 옮겨짐
        commitFile(src, "c");
        must(src, "update", "-q", "-r", "0");
        commitFile(src, "x");
        Files.writeString(src.resolve("x"), "x2\n");
        must(src, "commit", "--amend", "-m", "x-new");
        // 서로 상관없는 가지: z 를 w 로 바꾸고 w 를 prune 하면 둘 다 숨고 옮겨지지 않으므로 이 marker 들은 따라오지 않는다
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

    // ---- fork 대상과 원본의 관계(R3b2-16): 실제 hg 7.2 의 clone -U 관찰과 같은 성공과 실패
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
        // 이름, 대상, hg 가 성공하는가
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
        // 원본은 그대로
        assertThat(TestHg.run(work, "-R", r.toString(), "verify", "-q").rc()).isZero();
        assertThat(Files.readString(work.resolve("afile"))).isEqualTo("file\n");
        assertThat(Files.readString(work.resolve("notempty/x"))).isEqualTo("x");
    }

    // ---- URL 조각(#...)의 모양(R3b2-20): 실제 hg 7.2 의 pull 관찰과 같은 결과(받은 개정과 실패)
    @Test
    void urlFragmentShapesMatchHg() throws Exception {
        Path src = makeSrc("src", 4);
        String h0 = TestHg.run(src, "log", "-r", "0", "-T", "{node}").out().trim().substring(0, 12);
        // 조각, 기대하는 결과(받은 개정 번호 목록의 글, 실패는 null)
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

    // ---- bundle 만들기의 base 입력(R3b2-17): 실제 hg 7.2 의 hg bundle --base 관찰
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
                new C("unknown-base", List.of(unknown), n2, -1), // 실제 hg: abort: unknown revision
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
