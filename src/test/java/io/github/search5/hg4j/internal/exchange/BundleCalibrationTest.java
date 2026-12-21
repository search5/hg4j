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
package io.github.search5.hg4j.internal.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import vectors.Hex;
import vectors.Json;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * 보정 지표 C-1(파트 순서), C-2(bundle 크기), C-4(캐시 파트 바이트), 전체 바이트 일치(S04 3절, 5.2절)를 정답 bundle
 * 파일(실제 hg 가 만든 압축 없는 파일)과 견준다. 어긋남은 장면별로 출력하고, 파트 순서와 캐시 파트는 모두 같아야 하며
 * 모든 장면이 바이트까지(압축한 것은 푼 내용까지) 같고 크기는 hg 의 1.25배 + 4096 이내여야 한다고 단언한다(V08).
 */
class BundleCalibrationTest {
    private static Path work;
    private static Path repos;

    @BeforeAll
    static void setUp() throws IOException {
        work = SafeFiles.newTempDir("s04-calib");
        repos = Vectors.bundle("S04", "repos.tar.xz").freshCopy("plain", "main", "lfs", "large", "censor");
    }

    private static io.github.search5.hg4j.internal.exchange.PhaseLookup phases(String repo) throws Exception {
        java.util.Map<String, Integer> m = new java.util.HashMap<>();
        TestHg.Out o = TestHg.run(repos.resolve(repo), "-R", repos.resolve(repo).toString(), "log", "--hidden", "-T",
                "{node} {phase}\n");
        for (String l : o.out().split("\n")) {
            String[] f = l.split(" ");
            if (f.length == 2) {
                m.put(f[0], f[1].equals("public") ? 0 : f[1].equals("draft") ? 1 : 2);
            }
        }
        return node -> m.getOrDefault(Hex.encode(node), 1);
    }

    private static byte[] body1(byte[] file) throws IOException {
        BundleReader r = BundleReader.open(new ByteArrayInputStream(file), ExchangeLimits.defaults());
        return r.bundle1Body().readAllBytes();
    }

    /** STREAM2 파트의 {@code s} 항목을 (이름, 자료의 해시) 순서대로. */
    private static List<String> streamStoreEntries(byte[] file) throws Exception {
        List<String> out = new ArrayList<>();
        BundleReader r = BundleReader.open(new ByteArrayInputStream(file), ExchangeLimits.defaults()).raw();
        for (Part p = r.nextPart(); p != null; p = r.nextPart()) {
            byte[] pay = p.payloadBytes();
            if (!p.kind().equalsIgnoreCase("stream2")) {
                continue;
            }
            int q = 0;
            while (q < pay.length) {
                char kind = (char) pay[q++];
                long[] a = new long[2];
                for (int k = 0; k < 2; k++) {
                    long v = 0;
                    int sh = 0;
                    while (true) {
                        int c = pay[q++] & 0xff;
                        v |= (long) (c & 0x7f) << sh;
                        sh += 7;
                        if ((c & 0x80) == 0) {
                            break;
                        }
                    }
                    a[k] = v;
                }
                String name = new String(pay, q, (int) a[0], java.nio.charset.StandardCharsets.ISO_8859_1);
                q += (int) a[0];
                byte[] data = Arrays.copyOfRange(pay, q, q + (int) a[1]);
                q += (int) a[1];
                if (kind == 's') {
                    out.add(name + ":" + Arrays.hashCode(data) + ":" + data.length);
                }
            }
        }
        return out;
    }

    private static boolean sameParts(List<P> a, List<P> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).kind().equals(b.get(i).kind()) || !a.get(i).params().equals(b.get(i).params())
                    || !Arrays.equals(a.get(i).payload(), b.get(i).payload())) {
                return false;
            }
        }
        return true;
    }

    private record P(String kind, String params, byte[] payload) {
    }

    private static List<P> parts(byte[] file) throws IOException {
        List<P> out = new ArrayList<>();
        BundleReader r = BundleReader.open(new ByteArrayInputStream(file), ExchangeLimits.defaults()).raw();
        for (Part p = r.nextPart(); p != null; p = r.nextPart()) {
            StringBuilder ps = new StringBuilder();
            p.params().stream().sorted(java.util.Comparator.comparing(x -> new String(x.key()))).forEach(
                    x -> ps.append(x.mandatory() ? 'M' : 'a').append(new String(x.key())).append('=')
                            .append(new String(x.value())).append(';'));
            out.add(new P(p.kind(), ps.toString(), p.payloadBytes()));
        }
        return out;
    }

    @Test
    void calibrationAgainstRealHgFiles() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        int total = 0;
        int identical = 0;
        int orderBad = 0;
        int differ = 0;
        int cacheBad = 0;
        long ours = 0;
        long theirs = 0;
        List<String> notes = new ArrayList<>();
        for (Object o : S04Vectors.list("bundle")) {
            Map<String, Object> c = Json.map(o);
            String file = Json.str(c.get("file"));
            String spec = Json.str(c.get("spec"));
            if (S04Vectors.held(file) || S04Vectors.held(spec)) {
                continue;
            }
            total++;
            String repoName = Json.str(c.get("repo"));
            List<byte[]> nodes = new ArrayList<>();
            for (Object n : Json.list(c.get("nodes"))) {
                nodes.add(Hex.decode(Json.str(n)));
            }
            Path out = work.resolve("calib-" + total + ".hg");
            BundleMaker.make(RepoLayout.open(repos.resolve(repoName)), spec, nodes, phases(repoName),
                    out);
            byte[] mine = Files.readAllBytes(out);
            byte[] hg;
            try (InputStream in = S04Vectors.open(file)) {
                hg = in.readAllBytes();
            }
            if (System.getenv("CALIB_SAVE") != null) {
                Files.write(Path.of(System.getenv("CALIB_SAVE"), file.replace('/', '_')), mine);
            }
            ours += mine.length;
            theirs += hg.length;
            if (!spec.startsWith("none-")) {
                // 압축한 파일은 압축기가 달라 바이트가 같을 수 없으니 풀어서 견준다(파트마다 종류, 파라미터, payload)
                if (hg[2] == '1' ? Arrays.equals(body1(mine), body1(hg)) : sameParts(parts(mine), parts(hg))) {
                    identical++;
                } else {
                    notes.add(file + " C-2 decompressed content differs");
                    differ++;
                }
                continue;
            }
            if (Arrays.equals(mine, hg)) {
                identical++;
                continue;
            }
            if (hg.length < 4 || hg[2] != '2') {
                int at = 0;
                while (at < Math.min(mine.length, hg.length) && mine[at] == hg[at]) {
                    at++;
                }
                notes.add(file + " C-2 bundle1 bytes differ ours=" + mine.length + " hg=" + hg.length + " firstDiffAt=" + at);
                continue;
            }
            List<P> a = parts(mine);
            List<P> b = parts(hg);
            List<String> ka = a.stream().map(P::kind).toList();
            List<String> kb = b.stream().map(P::kind).toList();
            if (!ka.equals(kb)) {
                orderBad++;
                notes.add(file + " C-1 part order ours=" + ka + " hg=" + kb);
                continue;
            }
            for (int i = 0; i < a.size(); i++) {
                boolean cache = a.get(i).kind().equals("hgtagsfnodes") || a.get(i).kind().equals("cache:rev-branch-cache");
                if (cache && System.getenv("CALIB_DETAIL") != null) {
                    notes.add("   " + a.get(i).kind() + " ours=" + Hex.encode(a.get(i).payload()) + " hg=" + Hex.encode(b.get(i).payload()));
                }
                if (cache && !(a.get(i).params().equals(b.get(i).params()) && Arrays.equals(a.get(i).payload(), b.get(i).payload()))) {
                    cacheBad++;
                    notes.add(file + " C-4 " + a.get(i).kind() + " differs ours=" + a.get(i).payload().length + " hg=" + b.get(i).payload().length);
                }
                if (a.get(i).kind().equals("changegroup") && !Arrays.equals(a.get(i).payload(), b.get(i).payload())) {
                    notes.add(file + " C-2 changegroup bytes differ ours=" + a.get(i).payload().length + " hg=" + b.get(i).payload().length);
                    if (System.getenv("CALIB_DETAIL") != null) {
                        List<String> da = BundleDumper.dump(new ByteArrayInputStream(mine));
                        List<String> db = BundleDumper.dump(new ByteArrayInputStream(hg));
                        for (int k = 0; k < Math.min(da.size(), db.size()); k++) {
                            if (!da.get(k).equals(db.get(k))) {
                                notes.add("   ours: " + da.get(k).trim() + "\n   hg:   " + db.get(k).trim());
                            }
                        }
                    }
                }
            }
        }
        System.out.println("S04 보정: 파일 " + total + "개 중 바이트까지 같은 것 " + identical + ", 파트 순서 어긋남 " + orderBad
                + ", 캐시 파트 어긋남 " + cacheBad + ", 크기 ours=" + ours + " hg=" + theirs);
        notes.forEach(System.out::println);
        assertThat(total).isEqualTo(28);
        assertThat(orderBad).isZero();
        assertThat(differ).isZero();
        // 모든 장면이 바이트까지(압축한 것은 푼 내용까지) 같아야 한다. 어긋나면 어느 지표(C-1, C-2, C-4)인지 위 줄이 말한다
        assertThat(identical).isEqualTo(total);
        assertThat(cacheBad).isZero();
        assertThat(ours).isLessThanOrEqualTo((long) (theirs * 1.25) + 4096);
    }

    /**
     * 실제 hg 의 {@code debugbuilddag} 가 만든 저장소(여러 head, 병합, 파일이 여럿)에서 {@code hg bundle -a} 가 만든 파일과
     * 이 라이브러리가 만든 파일을 바이트까지 견준다(C-1, C-2, C-4). 저장 delta 의 바탕이 부모가 아닌 경우와 전체 글로 저장된
     * 개정, 병합 개정이 여기서 나온다.
     */
    @Test
    void generatedDagRepositoriesMatchRealHgBundleBytes() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        compareDags("/usr/bin/hg");
    }

    /** Rust 판 hg(7.2.4)는 persistent-nodemap 저장소를 기본으로 만든다(C-5 의 nodemap 항목 순서). */
    @Test
    void generatedDagRepositoriesMatchRustHgBundleBytes() throws Exception {
        Assumptions.assumeTrue(TestHg.rustAvailable());
        compareDags(TestHg.RUST);
    }

    private void compareDags(String hg) throws Exception {
        String[] dags = {
            "+12 :m1 +8 <m1 +10 /m1 +6 *+5 /+0 +7",
            "+30 :a +25 <a +20 /a +3 :b +40 <a +15 /b +10",
            "+3 :x +2 <x +2 <x +2 /3 +2",
            // 긴 delta 연쇄와 병합이 섞인 큰 이력: manifest 를 이어서 읽는 경로(P2)가 실제 hg 와 같은 바이트를 내는지
            "+150 :a +110 <a +90 /a +60 :b +80 <b +70 /b +50 *+10 /+0 +40",
        };
        String[] specs = {"none-v1", "none-v2", "none-v3", "none-streamv2"};
        List<String> bad = new ArrayList<>();
        int n = 0;
        for (String dag : dags) {
            Path repo = SafeFiles.newTempDir("s04-dag");
            assertThat(TestHg.runWith(hg, repo, "init", repo.toString()).rc()).isZero();
            TestHg.Out b = TestHg.runWith(hg, repo, "-R", repo.toString(), "debugbuilddag", "-m", "-o", "-n", dag);
            assertThat(b.rc()).as(b.out()).isZero();
            List<byte[]> nodes = new ArrayList<>();
            java.util.Map<String, Integer> ph = new java.util.HashMap<>();
            for (String l : TestHg.runWith(hg, repo, "-R", repo.toString(), "log", "-T", "{rev} {node}\n").out().split("\n")) {
                String[] f = l.split(" ");
                if (f.length == 2) {
                    nodes.add(Hex.decode(f[1]));
                }
            }
            java.util.Collections.reverse(nodes);
            for (String spec : specs) {
                Path hgOut = work.resolve("dag-hg-" + (n++) + ".hg");
                TestHg.Out o = TestHg.runWith(hg, repo, "-R", repo.toString(), "bundle", "-q", "-a", "-t", spec, hgOut.toString());
                assertThat(o.rc()).as(o.out()).isZero();
                Path mine = work.resolve("dag-mine-" + n + ".hg");
                BundleMaker.make(RepoLayout.open(repo), spec, nodes, node -> 1, mine);
                byte[] x = Files.readAllBytes(mine);
                byte[] y = Files.readAllBytes(hgOut);
                if (System.getenv("CALIB_SAVE") != null) {
                    Files.write(Path.of(System.getenv("CALIB_SAVE"), "dag" + n + "-mine-" + spec), x);
                    Files.write(Path.of(System.getenv("CALIB_SAVE"), "dag" + n + "-hg-" + spec), y);
                }
                if (spec.contains("stream") && streamStoreEntries(x).equals(streamStoreEntries(y))) {
                    // C-5 같음. hg 는 .hg/cache 의 파일을 `c` 항목으로 더 싣지만 이 서버는 싣지 않는다(C-6, E-56)
                    continue;
                }
                if (!Arrays.equals(x, y)) {
                    int at = 0;
                    while (at < Math.min(x.length, y.length) && x[at] == y[at]) {
                        at++;
                    }
                    bad.add(dag + " " + spec + " ours=" + x.length + " hg=" + y.length + " firstDiffAt=" + at);
                    if (x[2] == '2') {
                        List<P> pa = parts(x);
                        List<P> pb = parts(y);
                        for (int i = 0; i < Math.min(pa.size(), pb.size()); i++) {
                            if (!Arrays.equals(pa.get(i).payload(), pb.get(i).payload())) {
                                bad.add("  part " + pa.get(i).kind() + " ours=" + Hex.encode(pa.get(i).payload()).substring(0, Math.min(400, 2 * pa.get(i).payload().length))
                                        + "\n   hg=" + Hex.encode(pb.get(i).payload()).substring(0, Math.min(400, 2 * pb.get(i).payload().length)));
                            }
                        }
                    }
                }
            }
        }
        bad.forEach(System.out::println);
        assertThat(bad).isEmpty();
    }
}
