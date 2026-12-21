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
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import vectors.Hex;
import vectors.Json;
import vectors.SafeFiles;
import vectors.Vectors;

/** Reference bundle-making cases (28 of the 34 bundle cases after deferrals, 7 of the 9 bundleerr cases after deferrals, 3 broken cases, and types) checked against real hg {@code unbundle} (S04 section 8, 12.3). */
class BundleMakerVectorTest {
    private static Path work;
    private static Path repos;
    private static final Map<String, Map<String, Integer>> PHASES = new HashMap<>();

    @BeforeAll
    static void setUp() throws IOException {
        work = SafeFiles.newTempDir("s04-make");
        repos = Vectors.bundle("S04", "repos.tar.xz").freshCopy("plain", "main", "lfs", "large", "censor");
    }

    static PhaseLookup phases(String repo) throws IOException, InterruptedException {
        Map<String, Integer> m = PHASES.get(repo);
        if (m == null) {
            m = new HashMap<>();
            TestHg.Out o = TestHg.run(repos.resolve(repo), "-R", repos.resolve(repo).toString(), "log", "--hidden", "-T",
                    "{node} {phase}\n");
            for (String l : o.out().split("\n")) {
                String[] f = l.split(" ");
                if (f.length == 2) {
                    m.put(f[0], f[1].equals("public") ? 0 : f[1].equals("draft") ? 1 : 2);
                }
            }
            PHASES.put(repo, m);
        }
        Map<String, Integer> mm = m;
        return node -> mm.getOrDefault(Hex.encode(node), 1);
    }

    private static List<byte[]> nodes(List<String> hex) {
        List<byte[]> out = new ArrayList<>();
        for (String h : hex) {
            out.add(Hex.decode(h));
        }
        return out;
    }

    /** The node list taken from the changelog range of a reference file (the {@code bundleerr} and {@code broken} rules of the replayer). */
    static List<String> changelogNodes(String file) throws IOException {
        List<String> out = new ArrayList<>();
        String dump = (String) S04Vectors.map("dump").get(file);
        for (String l : dump.split("\n")) {
            String[] t = l.trim().split(" ");
            if (t[0].equals("seg")) {
                if (!t[1].equals("changelog")) {
                    break;
                }
            } else if (t[0].equals("rev")) {
                out.add(t[1]);
            }
        }
        return out;
    }

    // ---- content comparison of files: a port of logical() of the replayer (cache parts and the base and bytes of deltas are left out) ----

    static String logical(List<String> lines) {
        List<String> head = new ArrayList<>();
        List<String[]> partsHdr = new ArrayList<>();
        List<List<String>> params = new ArrayList<>();
        List<List<String>> bodies = new ArrayList<>();
        List<List<String[]>> segs = new ArrayList<>();
        int cur = -1;
        String[] seg = null;
        List<String> segRevs = null;
        for (String raw : lines) {
            String s = raw.trim();
            String[] t = s.split(" ");
            switch (t[0]) {
                case "container", "sparam" -> head.add(s);
                case "part" -> {
                    partsHdr.add(new String[] {new String(Hex.decode(t[1]), StandardCharsets.ISO_8859_1)});
                    params.add(new ArrayList<>());
                    bodies.add(new ArrayList<>());
                    segs.add(new ArrayList<>());
                    cur = partsHdr.size() - 1;
                    seg = null;
                }
                case "param" -> {
                    if (!new String(Hex.decode(t[2]), StandardCharsets.ISO_8859_1).equals("delta-compression")) {
                        params.get(cur).add(s);
                    }
                }
                case "cg", "seg" -> {
                    if (cur < 0) {
                        partsHdr.add(new String[] {""});
                        params.add(new ArrayList<>());
                        bodies.add(new ArrayList<>());
                        segs.add(new ArrayList<>());
                        cur = 0;
                    }
                    if (t[0].equals("cg")) {
                        bodies.get(cur).add(s);
                    } else {
                        segRevs = new ArrayList<>();
                        segs.get(cur).add(new String[] {s, null});
                        seg = segs.get(cur).get(segs.get(cur).size() - 1);
                        seg[1] = "";
                        revsOf.put(seg, segRevs);
                    }
                }
                case "rev" -> revsOf.get(seg).add(String.join(" ", t[1], t[2], t[3], t[5], t[6]));
                case "payload" -> {
                    if (partsHdr.get(cur)[0].equalsIgnoreCase("obsmarkers")) {
                        bodies.get(cur).add(s);
                    }
                }
                case "phase", "fnode", "branch" -> bodies.get(cur).add(s);
                default -> { }
            }
        }
        StringBuilder out = new StringBuilder(String.join("\n", head));
        for (int i = 0; i < partsHdr.size(); i++) {
            String name = partsHdr.get(i)[0];
            if (name.equalsIgnoreCase("hgtagsfnodes") || name.equalsIgnoreCase("cache:rev-branch-cache")) {
                continue;
            }
            List<String> ps = new ArrayList<>(params.get(i));
            Collections.sort(ps);
            List<String> body = new ArrayList<>(bodies.get(i));
            if (name.equalsIgnoreCase("phase-heads")) {
                Collections.sort(body);
            }
            StringBuilder sg = new StringBuilder();
            for (String[] x : segs.get(i)) {
                sg.append(x[0]).append(revsOf.get(x)).append(';');
            }
            out.append("\npart ").append(name).append(' ').append(ps).append(' ').append(body).append(' ').append(sg);
        }
        return out.toString();
    }

    private static final Map<String[], List<String>> revsOf = new java.util.IdentityHashMap<>();

    static boolean deltaBasesOk(List<String> lines) {
        String version = "01";
        Set<String> seen = new HashSet<>();
        for (String l : lines) {
            String[] t = l.trim().split(" ");
            switch (t[0]) {
                case "cg" -> version = t[1];
                case "seg" -> seen.clear();
                case "rev" -> {
                    String node = t[1];
                    String p1 = t[2];
                    String p2 = t[3];
                    String base = t[4];
                    if (!version.equals("01") && !(base.equals("0".repeat(40)) || base.equals(p1) || base.equals(p2)
                            || seen.contains(base))) {
                        return false;
                    }
                    seen.add(node);
                }
                default -> { }
            }
        }
        return true;
    }

    private static Map<String, String> snapshot(Path repo) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> s = Files.walk(repo.resolve(".hg"))) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = repo.relativize(p).toString();
                if (rel.contains("/cache") || rel.contains("/wcache") || !Files.isRegularFile(p)) {
                    continue;
                }
                out.put(rel, Files.size(p) + ":" + Files.getLastModifiedTime(p).toMillis());
            }
        }
        return out;
    }

    /** Makes a bundle equal in content to the reference bundle and checks that real hg {@code unbundle} accepts it with the same result. */
    @Test
    void bundleVectorsMatchContentAndRealHgUnbundles() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Object o : S04Vectors.list("bundle")) {
            Map<String, Object> c = Json.map(o);
            String file = Json.str(c.get("file"));
            String spec = Json.str(c.get("spec"));
            if (S04Vectors.held(file) || S04Vectors.held(spec)) {
                continue;
            }
            total++;
            String repoName = Json.str(c.get("repo"));
            Path repo = repos.resolve(repoName);
            List<String> hex = new ArrayList<>();
            for (Object n : Json.list(c.get("nodes"))) {
                hex.add(Json.str(n));
            }
            Path out = work.resolve("out-" + total + ".hg");
            Map<String, String> before = snapshot(repo);
            try {
                assertThat(BundleMaker.make(RepoLayout.open(repo), spec, nodes(hex), phases(repoName), out)).isTrue();
            } catch (Exception e) {
                failures.add(file + " make failed: " + e);
                continue;
            }
            if (!snapshot(repo).equals(before)) {
                failures.add(file + " wrote into the repository");
            }
            List<String> got;
            try (InputStream in = Files.newInputStream(out)) {
                got = BundleDumper.dump(in);
            }
            List<String> want = Arrays.asList(((String) S04Vectors.map("dump").get(file)).split("\n"));
            String w = logical(want);
            String g = logical(got);
            if (!w.equals(g)) {
                failures.add(file + " content differs: " + BundleDumpVectorTest.firstDiff(w, g));
            }
            if (!deltaBasesOk(got)) {
                failures.add(file + " delta base rule");
            }
            Map<String, Object> apply = S04Vectors.map("apply");
            if (apply.containsKey(file)) {
                List<String> a = new ArrayList<>();
                try (InputStream in = Files.newInputStream(out)) {
                    for (String l : BundleDumper.apply(in, ChangegroupApplyVectorTest.resolverFor(repo))) {
                        if (l.startsWith("rev ")) {
                            a.add(l);
                        }
                    }
                }
                List<String> b = new ArrayList<>();
                for (String l : Json.str(Json.map(apply.get(file)).get("lines")).split("\n")) {
                    if (l.startsWith("rev ")) {
                        b.add(l);
                    }
                }
                Collections.sort(a);
                Collections.sort(b);
                if (!a.equals(b)) {
                    failures.add(file + " texts differ: " + BundleDumpVectorTest.firstDiff(String.join("\n", b), String.join("\n", a)));
                }
            }
            if (TestHg.rustAvailable() && !file.contains("lfs") && !file.contains("censor")) {
                String rustFail = unbundleWithHg(TestHg.RUST, repoName, hex, out, spec);
                if (rustFail != null) {
                    failures.add(file + " rust hg unbundle: " + rustFail);
                }
            }
            String hgFail = unbundleWithHg("/usr/bin/hg", repoName, hex, out, spec);
            if (hgFail != null) {
                // if hg also rejects the reference file it made itself in the same environment (no LFS object, censorship and so on), the hg check is skipped
                Path control = Files.createTempFile(work, "control-", ".hg");
                try (InputStream in = S04Vectors.open(file)) {
                    Files.copy(in, control, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                String controlFail = unbundleWithHg("/usr/bin/hg", repoName, hex, control, spec);
                if (controlFail == null) {
                    failures.add(file + " hg unbundle: " + hgFail);
                } else {
                    System.out.println("S04 bundle: hg 가 정답 파일도 거부하는 환경이라 hg 확인 건너뜀: " + file);
                }
            }
        }
        System.out.println("S04 bundle: " + (total - failures.size()) + " / " + total + " (실패 줄 " + failures.size() + ")");
        failures.forEach(System.out::println);
        assertThat(failures).isEmpty();
        // the spec says 31 minus 2 for obsolescence, but counted with the replayer's deferral rules (tree 1, cg04 3, obsolescence 2) it is 34 - 6 = 28
        assertThat(total).isEqualTo(28);
    }

    private static String unbundleWithHg(String hg, String repoName, List<String> hex, Path out, String spec) throws Exception {
        if (spec.contains("changegroup=false")) {
            return null;
        }
        Path dst = Files.createTempDirectory(work, "dst-");
        Path src = repos.resolve(repoName);
        String[] ext = {"--config", "extensions.lfs=", "--config", "lfs.url=null://", "--config",
                "lfs.usercache=" + work.resolve("uc")};
        TestHg.Out r = TestHg.runWith(hg, dst, concat(new String[] {"init", dst.toString()}));
        if (r.rc() != 0) {
            return r.out();
        }
        // fetch the parents that lie outside the selection first
        TestHg.Out log = TestHg.runWith(hg, src, concat(new String[] {"-R", src.toString(), "log", "--hidden", "-T",
                "{node} {p1node} {p2node}\n"}, ext));
        Map<String, String[]> par = new HashMap<>();
        for (String l : log.out().split("\n")) {
            String[] f = l.split(" ");
            if (f.length == 3) {
                par.put(f[0], new String[] {f[1], f[2]});
            }
        }
        Set<String> inside = new HashSet<>(hex);
        Set<String> bases = new java.util.TreeSet<>();
        for (String n : hex) {
            for (String p : par.get(n)) {
                if (!inside.contains(p) && !p.equals("0".repeat(40))) {
                    bases.add(p);
                }
            }
        }
        if (!bases.isEmpty()) {
            List<String> a = new ArrayList<>(List.of("-R", dst.toString()));
            a.addAll(List.of(ext));
            a.addAll(List.of("pull", "-q", src.toString()));
            for (String b : bases) {
                a.addAll(List.of("-r", b));
            }
            r = TestHg.runWith(hg, dst, a.toArray(String[]::new));
            if (r.rc() != 0) {
                return "pull bases: " + r.out();
            }
        }
        List<String> a = new ArrayList<>(List.of("-R", dst.toString()));
        a.addAll(List.of(ext));
        a.addAll(List.of("unbundle", out.toString()));
        r = TestHg.runWith(hg, dst, a.toArray(String[]::new));
        if (r.rc() != 0) {
            return "unbundle rc " + r.rc() + ": " + r.out();
        }
        TestHg.Out have = TestHg.runWith(hg, dst, concat(new String[] {"-R", dst.toString(), "log", "--hidden", "-T", "{node}\n"}, ext));
        if (!new HashSet<>(Arrays.asList(have.out().split("\n"))).containsAll(hex)) {
            return "nodes missing after unbundle";
        }
        return null;
    }

    private static String[] concat(String[] a, String[]... more) {
        List<String> l = new ArrayList<>(Arrays.asList(a));
        for (String[] m : more) {
            l.addAll(Arrays.asList(m));
        }
        return l.toArray(String[]::new);
    }

    @Test
    void bundleErrorsMatchAndLeaveNoFile() throws Exception {
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Object o : S04Vectors.list("bundle_err")) {
            Map<String, Object> c = Json.map(o);
            String repoName = Json.str(c.get("repo"));
            if (S04Vectors.held(repoName)) {
                continue;
            }
            total++;
            Path out = work.resolve("err-" + total + ".hg");
            try {
                BundleMaker.make(RepoLayout.open(repos.resolve(repoName)), Json.str(c.get("spec")),
                        nodes(changelogNodes("f/" + repoName + "-un-v3.hg")), phases(repoName), out);
                failures.add(c + " 거절되지 않음");
            } catch (BundleSpecException e) {
                if (!e.getMessage().equals(Json.str(c.get("message")))) {
                    failures.add(c + " 글 " + e.getMessage());
                }
            }
            if (Files.exists(out)) {
                failures.add(c + " 파일이 남음");
            }
        }
        System.out.println("S04 bundleerr: " + (total - failures.size()) + " / " + total);
        assertThat(failures).isEmpty();
        assertThat(total).isEqualTo(7);
    }

    @Test
    void missingOrDamagedFilelogFailsAndLeavesNoFile() throws Exception {
        List<String> nodes = changelogNodes("f/plain-un-v3.hg");
        for (String kind : new String[] {"file-missing", "file-empty", "file-cut"}) {
            Path copy = Vectors.bundle("S04", "repos.tar.xz").freshCopy("plain").resolve("plain");
            Path victim = copy.resolve(".hg/store/data/p.i");
            switch (kind) {
                case "file-missing" -> Files.delete(victim);
                case "file-empty" -> Files.write(victim, new byte[0]);
                default -> Files.write(victim, Arrays.copyOf(Files.readAllBytes(victim), 40));
            }
            Path out = work.resolve("broken-" + kind + ".hg");
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> BundleMaker.make(RepoLayout.open(copy), "none-v2", nodes(nodes), n -> 1, out))
                    .as(kind).isInstanceOf(IOException.class);
            assertThat(Files.exists(out)).as(kind + " 파일").isFalse();
        }
    }

    @Test
    void existingTargetSurvivesAFailureAndEmptySelectionMakesNoFile() throws Exception {
        Path copy = Vectors.bundle("S04", "repos.tar.xz").freshCopy("plain").resolve("plain");
        Path out = work.resolve("existing.hg");
        Files.writeString(out, "keep me");
        Files.delete(copy.resolve(".hg/store/data/p.i"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> BundleMaker.make(RepoLayout.open(copy), "none-v2",
                nodes(changelogNodes("f/plain-un-v3.hg")), n -> 1, out)).isInstanceOf(IOException.class);
        assertThat(Files.readString(out)).isEqualTo("keep me");
        Path none = work.resolve("none.hg");
        assertThat(BundleMaker.make(RepoLayout.open(repos.resolve("main")), "none-v2", List.of(), n -> 1, none)).isFalse();
        assertThat(Files.exists(none)).isFalse();
    }

    @Test
    void typesTableResolvedSpecAndParts() throws Exception {
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Object o : S04Vectors.list("types")) {
            List<Object> row = Json.list(o);
            String repoName = Json.str(row.get(0));
            String requested = Json.str(row.get(1));
            boolean fail = !Json.str(row.get(2)).equals("0");
            if (requested.contains("packed1") || repoName.equals("tree") || repoName.equals("nm")) {
                continue;
            }
            total++;
            Path out = work.resolve("types-" + total + ".hg");
            RepoLayout layout = RepoLayout.open(repos.resolve(repoName));
            try {
                BundleSpec s = BundleSpec.parse(requested, layout.has("generaldelta")).forRepository(layout.requirements());
                BundleMaker.make(layout, requested, nodes(changelogNodes("f/" + repoName + "-un-v3.hg")),
                        phases(repoName), out);
                if (fail) {
                    failures.add(row + " 거절되지 않음");
                    continue;
                }
                List<String> kinds = new ArrayList<>();
                try (InputStream in = Files.newInputStream(out)) {
                    for (String l : BundleDumper.dump(in)) {
                        if (l.startsWith("part ")) {
                            kinds.add(new String(Hex.decode(l.split(" ")[1]), StandardCharsets.ISO_8859_1));
                        }
                    }
                }
                String want = Json.str(row.get(5));
                if (!String.join(",", kinds).equals(want)) {
                    failures.add(row + " 파트 " + kinds);
                }
                String d = s.describe(io.github.search5.hg4j.internal.exchange.StreamClone.requirements(layout));
                if (!d.equals(Json.str(row.get(4)))) {
                    failures.add(row + " spec " + d);
                }
            } catch (BundleSpecException e) {
                String want = Json.str(row.get(3));
                if (!fail || !want.contains(e.getMessage())) {
                    failures.add(row + " 거절 글 " + e.getMessage());
                }
            }
        }
        System.out.println("S04 types: " + (total - failures.size()) + " / " + total);
        failures.forEach(System.out::println);
        assertThat(failures).isEmpty();
    }

    /** S04 E-22: OBSMARKERS is never written. */
    @Test
    void obsolescenceRequestIsRejectedWithoutAFile() throws Exception {
        Path out = work.resolve("obs.hg");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> BundleMaker.make(RepoLayout.open(repos.resolve("main")),
                "none-v2;obsolescence=true", nodes(changelogNodes("f/main-un-v3.hg")), n -> 1, out))
                .isInstanceOf(BundleSpecException.class);
        assertThat(Files.exists(out)).isFalse();
    }
}
