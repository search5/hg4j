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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgAuthException;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.model.BundleResult;
import io.github.search5.hg4j.model.PullResult;
import io.github.search5.hg4j.model.UnbundleResult;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.BundleSpec;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * Runs the local part of the S08 recordings (vectors/S08, 291 scenes) through the public API: pull from a local-path source,
 * unbundle of a bundle file, bundle creation and fork. The HTTP and SSH source scenes are run by {@code S08RemoteVectorTest}. The
 * verdict rules of specification section 15 are carried over to JUnit as they are: the repository state is read with real hg and
 * compared, and a successful operation must return to the pre-operation state through hg rollback. To run a single scene, set the
 * environment variable {@code S08_ONLY=<part of the id>}.
 */
@Order(4)
@Tag("slow") // slow test class: replaying the recordings takes minutes, so slowTest collects it and runs it in parallel (BUILD.md)
class S08VectorTest {
    private static final String HG = "/usr/bin/hg";
    /**
     * List of intentional differences (the recorded files are not edited; the values of this server are expected instead).
     * <ul>
     *   <li>{@code bundle-branch}: hg ignores {@code -b} for bundle and packs 3 changesets, whereas this server really selects by
     *     branch and packs 1 with the base left out (R-60, U-S08-9 A). 1 is expected instead of the recorded count.</li>
     *   <li>{@code secret-option@local}, {@code @http}, {@code @ssh}: even for a pull that receives as secret, hg reflects remote
     *     bookmarks, but this server does not (item 4 of R-80, the server decision S08 D-12). The bookmarks keep their pre-operation
     *     value and the rest of the state must equal the recording. The http and ssh scenes belong to {@code S08RemoteVectorTest}, so
     *     this test runs only the local one, but all names are listed so that both tests use the same list.</li>
     * </ul>
     */
    private static final Set<String> KNOWN_DIFFERENCES = Set.of("bundle-branch");
    /** Scene where preserving markers in a fork that carries only some changesets (S08 R-98, C-6) differs from the recording (hg with default settings does not carry markers). */
    private static final Set<String> FORK_KEEPS_MARKERS = Set.of("fork-obspub");
    private static final Set<String> SECRET_NO_BOOKMARKS = Set.of("secret-option@local", "secret-option@http", "secret-option@ssh");

    // ------------------------------------------------------------------ real hg (black box)
    record Run(int rc, String out, String err) {}

    static Run hg(Path home, List<String> args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$@\"", "hg", HG,
                "--config", "storage.revlog.persistent-nodemap.slow-path=allow"));
        cmd.addAll(args);
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(home.toFile());
        pb.environment().clear();
        pb.environment().putAll(Map.of("PATH", "/usr/bin:/bin", "HGRCPATH", "", "HGPLAIN", "1", "HGUSER", "t", "TZ", "UTC",
                "LC_ALL", "C.UTF-8", "HOME", home.toString()));
        pb.redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")));
        Process p = pb.start();
        byte[] out = p.getInputStream().readAllBytes();
        byte[] err = p.getErrorStream().readAllBytes();
        if (!p.waitFor(120, TimeUnit.SECONDS)) {
            p.destroyForcibly();
        }
        return new Run(p.exitValue(), new String(out, StandardCharsets.UTF_8), new String(err, StandardCharsets.UTF_8));
    }

    static List<String> repoArgs(Path repo, String... more) {
        List<String> a = new ArrayList<>(List.of("-R", repo.toString(), "--config", "extensions.lfs=", "--config",
                "extensions.largefiles=", "--config", "experimental.evolution=all"));
        a.addAll(Arrays.asList(more));
        return a;
    }

    static String read(Path p) throws IOException {
        return Files.exists(p) ? new String(Files.readAllBytes(p), StandardCharsets.UTF_8) : null;
    }

    static List<String> walk(Path top) throws IOException {
        List<String> out = new ArrayList<>();
        if (!Files.isDirectory(top)) {
            return out;
        }
        try (Stream<Path> s = Files.walk(top)) {
            s.filter(Files::isRegularFile).forEach(f -> out.add(top.relativize(f).toString()));
        }
        out.sort(null);
        return out;
    }

    /** The logical state of a repository (file layout and storage choices; caches are not looked at). */
    static Map<String, Object> state(Path home, Path repo) throws IOException, InterruptedException {
        Path dot = repo.resolve(".hg");
        Map<String, Object> st = new TreeMap<>();
        if (!Files.isDirectory(dot)) {
            st.put("exists", false);
            return st;
        }
        Run log = hg(home, repoArgs(repo, "log", "--hidden", "-r", "sort(all(), node)", "-T",
                "{node|short} {phase} {p1node|short} {p2node|short} {if(obsolete, \"obsolete\", \"-\")}\n"));
        String marks = read(dot.resolve("store/bookmarks"));
        if (marks == null) {
            marks = read(dot.resolve("bookmarks"));
        }
        Set<String> req = new TreeSet<>();
        for (String f : new String[] {"requires", "store/requires"}) {
            String t = read(dot.resolve(f));
            if (t != null) {
                req.addAll(Arrays.asList(t.trim().split("\\s+")));
            }
        }
        req.remove("persistent-nodemap");
        req.remove("");
        List<String> lfs = new ArrayList<>();
        for (String p : walk(dot.resolve("store/lfs/objects"))) {
            lfs.add(p.replace("/", ""));
        }
        lfs.sort(null);
        Run verify = hg(home, repoArgs(repo, "--config", "verify.skipflags=8192", "verify", "-q"));
        Run obs = hg(home, repoArgs(repo, "debugobsolete"));
        List<String> tmp = new ArrayList<>();
        for (String p : walk(dot)) {
            String base = p.substring(p.lastIndexOf('/') + 1);
            if ((base.contains("journal") || p.toLowerCase().contains("tmp") || p.endsWith(".pend") || p.endsWith(".part"))
                    && !p.startsWith("cache") && !p.startsWith("wcache") && !p.equals("journal.desc")) {
                tmp.add(p);
            }
        }
        List<String> bm = new ArrayList<>();
        if (marks != null) {
            for (String l : marks.split("\n")) {
                if (l.length() > 40) {
                    bm.add(l.substring(0, 12) + l.substring(40));
                }
            }
        }
        bm.sort(null);
        List<String> om = new ArrayList<>();
        for (String l : obs.out().split("\n")) {
            String[] w = l.split(" ");
            if (w.length >= 2) {
                om.add(w[0] + " " + w[1]);
            }
        }
        om.sort(null);
        List<String> large = new ArrayList<>();
        for (String p : walk(dot.resolve("largefiles"))) {
            if (!p.equals("dirstate") && !p.startsWith("undo")) {
                large.add(p);
            }
        }
        st.put("exists", true);
        st.put("log", log.rc() == 0 ? new ArrayList<>(Arrays.asList(log.out().split("\n")).stream().filter(s -> !s.isEmpty()).toList())
                : List.of("unreadable"));
        st.put("bookmarks", bm);
        st.put("obsmarkers", om);
        st.put("requires", new ArrayList<>(req));
        st.put("verify", verify.rc() == 0);
        st.put("leftover", tmp);
        st.put("lfs", lfs);
        st.put("largefiles", large);
        return st;
    }

    static Map<String, String> treeHash(Path repo) throws IOException {
        Map<String, String> h = new TreeMap<>();
        Path dot = repo.resolve(".hg");
        for (String p : walk(dot)) {
            String top = p.contains("/") ? p.substring(0, p.indexOf('/')) : p;
            String base = p.substring(p.lastIndexOf('/') + 1);
            if (top.equals("cache") || top.equals("wcache") || top.equals("blackbox.log") || base.contains("lock")) {
                continue;
            }
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-1");
                h.put(p, java.util.HexFormat.of().formatHex(md.digest(Files.readAllBytes(dot.resolve(p)))));
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
        return h;
    }

    // ------------------------------------------------------------------ scene execution
    private record Outcome(boolean ok, String cls, String message, Map<String, Object> extra) {}

    private static Hg open(Path repo, boolean allowLocal, boolean secret) throws Exception {
        HgEnvironment env = HgEnvironment.builder()
                .addressPolicy(AddressPolicy.builder().allowLocalSources(allowLocal).build()).build();
        Hg h = Hg.open(repo, OpenOptions.defaults().environment(env));
        return secret ? h.includingSecret() : h;
    }

    private static NodeId resolve(Path work, Path repo, String rev) throws Exception {
        if (rev.equals("null")) {
            return NodeId.zero();
        }
        Run r = hg(work, repoArgs(repo, "log", "--hidden", "-r", rev, "-T", "{node}"));
        return NodeId.fromHex(r.out().trim());
    }

    @Test
    void localScenariosMatchTheVectors() throws Exception {
        assumeTrue(Files.isExecutable(Path.of(HG)), "hg 가 없다");
        Map<String, Object> root = Json.map(Vectors.json("S08", "expected.json.xz"));
        Map<String, Object> expected = Json.map(root.get("expected"));
        RepoBundle repos = Vectors.bundle("S08", "repos.tar.xz");
        String only = System.getenv("S08_ONLY");
        List<String> failures = new ArrayList<>();
        int total = 0;
        int passed = 0;
        for (Object o : Json.list(root.get("scenarios"))) {
            Map<String, Object> sc = Json.map(o);
            String id = Json.str(sc.get("id"));
            Map<String, Object> server = sc.get("server") == null ? null : Json.map(sc.get("server"));
            String transport = server == null ? null : Json.str(server.get("transport"));
            if (transport != null && !transport.equals("local")) {
                continue;
            }
            if (!java.util.Set.of("pull", "unbundle", "bundle", "fork", "secret", "lfs", "auth").contains(Json.str(sc.get("group")))) {
                continue;
            }
            if (Boolean.TRUE.equals(sc.get("record"))) {
                continue;
            }
            if (only != null && !id.contains(only)) {
                continue;
            }
            total++;
            Path work = SafeFiles.newTempDir("s08-");
            try {
                List<String> bad = runScenario(sc, Json.map(expected.get(id)), repos, work);
                if (bad.isEmpty()) {
                    passed++;
                } else {
                    failures.add(id + ": " + String.join(" | ", bad.subList(0, Math.min(3, bad.size()))));
                }
            } catch (Throwable t) {
                failures.add(id + ": 예외 " + t);
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
        System.out.println("S08 로컬 장면: " + passed + " / " + total);
        failures.forEach(f -> System.out.println("  FAIL " + (f.length() > 700 ? f.substring(0, 700) : f)));
        if (only == null) {
            assertThat(total).isGreaterThan(100);
        }
        assertThat(failures).as("실패한 장면").isEmpty();
    }

    private List<String> runScenario(Map<String, Object> sc, Map<String, Object> want, RepoBundle repos, Path work)
            throws Exception {
        List<String> bad = new ArrayList<>();
        for (Map.Entry<String, Object> e : Json.map(sc.get("repos")).entrySet()) {
            Path src = repos.master().resolve(Json.str(e.getValue()));
            if (Files.isDirectory(src, LinkOption.NOFOLLOW_LINKS)) {
                copyTree(src, work.resolve(e.getKey()));
            } else {
                Files.copy(src, work.resolve(e.getKey()));
            }
        }
        if (sc.get("hgrc") != null) {
            for (Map.Entry<String, Object> e : Json.map(sc.get("hgrc")).entrySet()) {
                Files.writeString(work.resolve(e.getKey()).resolve(".hg/hgrc"),
                        Json.str(e.getValue()).replace("$WORK", work.toString()).replace("$HG", HG), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
        }
        Map<String, Object> server = sc.get("server") == null ? null : Json.map(sc.get("server"));
        List<Object> steps = Json.list(sc.get("steps"));
        List<Object> wantSteps = Json.list(want.get("steps"));
        for (int i = 0; i < steps.size(); i++) {
            Map<String, Object> step = Json.map(steps.get(i));
            Map<String, Object> w = Json.map(wantSteps.get(i));
            String tag = "단계 " + i + ": ";
            String op = Json.str(step.get("op"));
            List<List<String>> opts = new ArrayList<>();
            if (step.get("opts") != null) {
                for (Object p : Json.list(step.get("opts"))) {
                    List<String> kv = new ArrayList<>();
                    Json.list(p).forEach(x -> kv.add(Json.str(x)));
                    opts.add(kv);
                }
            }
            Path target = switch (op) {
                case "fork" -> work.resolve(Json.str(step.get("dst")));
                case "bundle" -> work.resolve(Json.str(step.get("repo")));
                default -> work.resolve(Json.str(step.get("repo")));
            };
            Map<String, Object> before = op.equals("pull") || op.equals("unbundle") ? state(work, target) : null;
            String srcName = op.equals("pull") && server != null ? Json.str(server.get("repo"))
                    : op.equals("fork") ? Json.str(step.get("src")) : op.equals("bundle") ? Json.str(step.get("repo")) : null;
            Map<String, String> srcBefore = srcName == null ? null : treeHash(work.resolve(srcName));
            Map<String, Map<String, String>> keep = new LinkedHashMap<>();
            if (step.get("keep") != null) {
                for (Object k : Json.list(step.get("keep"))) {
                    keep.put(Json.str(k), treeHash(work.resolve(Json.str(k))));
                }
            }
            Outcome out = execute(op, step, opts, work, target, server);
            Map<String, Object> got = new TreeMap<>(out.extra());
            if (srcName != null) {
                got.put("source_unchanged", treeHash(work.resolve(srcName)).equals(srcBefore));
            }
            if (!keep.isEmpty()) {
                boolean kept = true;
                for (var k : keep.entrySet()) {
                    kept &= treeHash(work.resolve(k.getKey())).equals(k.getValue());
                }
                got.put("kept", kept);
            }
            if (before != null && !out.ok()) {
                Map<String, Object> now = state(work, target);
                Map<String, Object> a = new TreeMap<>(now);
                Map<String, Object> b = new TreeMap<>(before);
                a.remove("lfs");
                b.remove("lfs");
                got.put("unchanged", a.equals(b));
            }
            if (op.equals("bundle")) {
                Path outFile = work.resolve("out.hg");
                Map<String, Object> ib = inspectBundle(work, outFile);
                got.put("bundle", ib);
                if (ib != null && step.get("apply_to") != null && Boolean.TRUE.equals(ib.get("readable"))) {
                    Path probe = work.resolve("probe");
                    copyTree(work.resolve(Json.str(step.get("apply_to"))), probe);
                    Run r = hg(work, repoArgs(probe, "unbundle", outFile.toString()));
                    got.put("applied", r.rc() == 0 ? state(work, probe) : null);
                    SafeFiles.deleteTree(probe);
                }
            } else {
                Map<String, Object> st = state(work, target);
                got.put("state", st);
                String hooks = read(target.resolve("hooks.log"));
                if (hooks != null) {
                    got.put("hooks", new ArrayList<>(Arrays.asList(hooks.split("\n")).stream().filter(s -> !s.isEmpty()).toList()));
                }
                if (op.equals("fork") && out.ok() && Boolean.TRUE.equals(st.get("exists"))) {
                    got.put("fork", forkChecks(work, work.resolve(Json.str(step.get("src"))), target));
                }
                if ((op.equals("pull") || op.equals("unbundle")) && !st.equals(before)) {
                    Path probe = work.resolve("probe");
                    copyTree(target, probe);
                    Run r = hg(work, repoArgs(probe, "--config", "ui.rollback=1", "rollback", "-f"));
                    Map<String, Object> after = state(work, probe);
                    boolean same = r.rc() == 0;
                    for (String k : new String[] {"log", "bookmarks", "obsmarkers"}) {
                        same &= java.util.Objects.equals(after.get(k), before.get(k));
                    }
                    got.put("rollback", same);
                    SafeFiles.deleteTree(probe);
                }
            }
            if (KNOWN_DIFFERENCES.contains(Json.str(sc.get("id")))) {
                // a scene that the specification deliberately defines as different from hg (U-S08-9 A): this server's expected value is checked instead of the recording
                if (!"1".equals(got.get("count"))) {
                    bad.add(tag + "branch 로 고른 bundle 은 base 를 뺀 1개여야 한다: " + got.get("count"));
                }
                continue;
            }
            // comparison
            boolean wantOk = Boolean.TRUE.equals(w.get("ok"));
            if (wantOk != out.ok()) {
                bad.add(tag + "ok 정답 " + wantOk + " 후보 " + out.ok() + " " + out.cls() + " " + out.message());
            }
            for (String key : new String[] {"state", "hooks", "fork", "count", "applied", "kept", "missing"}) {
                if (SECRET_NO_BOOKMARKS.contains(Json.str(sc.get("id"))) && key.equals("state")) {
                    Map<String, Object> wm = new TreeMap<>(Json.map(w.get("state")));
                    @SuppressWarnings("unchecked")
                    Map<String, Object> gm = new TreeMap<>((Map<String, Object>) got.get("state"));
                    wm.put("bookmarks", before.get("bookmarks")); // remote bookmarks are not reflected, so they must stay as before the operation
                    if (!normalize(wm).equals(normalize(gm))) {
                        bad.add(tag + "state(bookmarks 는 작업 전) 정답 " + wm + " 후보 " + gm);
                    }
                    continue;
                }
                if (!w.containsKey(key) || (key.equals("state") && !wantOk && !op.equals("fork") && !op.equals("bundle")
                        && (op.equals("pull") || op.equals("unbundle")))) {
                    continue;
                }
                Object wv = w.get(key);
                Object gv = got.get(key);
                if (key.equals("state") && gv != null) {
                    Set<String> drop = new TreeSet<>();
                    if (step.get("ignore_state") != null) {
                        Json.list(step.get("ignore_state")).forEach(x -> drop.add(Json.str(x)));
                    }
                    if (FORK_KEEPS_MARKERS.contains(Json.str(sc.get("id")))) {
                        // the recording is real hg with default settings (evolution off), so it carries no markers. R-98 and C-6 of the specification say that even a
                        // fork carrying only some changesets preserves the markers about the changesets it carries (same reason as fork-obs), so markers are not compared for this scene either
                        // 
                        drop.add("obsmarkers");
                    }
                    Map<String, Object> wm = new TreeMap<>(Json.map(wv));
                    Map<String, Object> gm = new TreeMap<>(Json.map(gv));
                    drop.forEach(k -> {
                        wm.remove(k);
                        gm.remove(k);
                    });
                    wv = wm;
                    gv = gm;
                }
                if (!normalize(wv).equals(normalize(gv))) {
                    bad.add(tag + key + " 정답 " + wv + " 후보 " + gv);
                }
            }
            for (String key : new String[] {"unchanged", "rollback", "source_unchanged"}) {
                if (Boolean.FALSE.equals(got.get(key))) {
                    bad.add(tag + key + " 거짓");
                }
            }
            if (!wantOk && !out.ok() && "auth".equals(w.get("class")) != "auth".equals(out.cls())) {
                bad.add(tag + "실패 종류 정답 " + w.get("class") + " 후보 " + out.cls());
            }
            if (w.containsKey("bundle")) {
                Map<String, Object> wb = w.get("bundle") == null ? null : Json.map(w.get("bundle"));
                @SuppressWarnings("unchecked")
                Map<String, Object> gb = (Map<String, Object>) got.get("bundle");
                if ((wb == null) != (gb == null)) {
                    bad.add(tag + "bundle 파일 유무 정답 " + (wb != null) + " 후보 " + (gb != null));
                } else if (wb != null) {
                    for (String key : new String[] {"magic", "spec", "parts", "nodes", "phases", "readable"}) {
                        if (!normalize(wb.get(key)).equals(normalize(gb.get(key)))) {
                            bad.add(tag + "bundle " + key + " 정답 " + wb.get(key) + " 후보 " + gb.get(key));
                        }
                    }
                }
            }
        }
        return bad;
    }

    static String normalize(Object o) {
        if (o instanceof Map<?, ?> m) {
            TreeMap<String, String> t = new TreeMap<>();
            m.forEach((k, v) -> t.put(String.valueOf(k), normalize(v)));
            return t.toString();
        }
        if (o instanceof List<?> l) {
            return l.stream().map(S08VectorTest::normalize).toList().toString();
        }
        return String.valueOf(o);
    }

    private Outcome execute(String op, Map<String, Object> step, List<List<String>> opts, Path work, Path target,
            Map<String, Object> server) {
        Map<String, Object> extra = new TreeMap<>();
        try {
            switch (op) {
                case "pull" -> {
                    String url = step.get("url") == null ? "$URL" : Json.str(step.get("url"));
                    url = url.replace("$URL", work.resolve(Json.str(server.get("repo"))).toString());
                    try (Hg h = open(target, true, false)) {
                        PullCommand c = h.pull().setSource(url);
                        List<String> revs = new ArrayList<>();
                        List<String> bms = new ArrayList<>();
                        List<String> brs = new ArrayList<>();
                        boolean lfs = false;
                        for (List<String> kv : opts) {
                            switch (kv.get(0)) {
                                case "rev" -> revs.add(kv.get(1));
                                case "bookmark" -> bms.add(kv.get(1));
                                case "branch" -> brs.add(kv.get(1));
                                case "force" -> c.setForce(true);
                                case "secret" -> c.setNewAsSecret(true);
                                case "lfs" -> lfs = true;
                                default -> throw new IllegalStateException("모르는 옵션 " + kv);
                            }
                        }
                        if (!revs.isEmpty()) {
                            c.setRevisions(revs);
                        }
                        if (!bms.isEmpty()) {
                            c.setBookmarks(bms);
                        }
                        if (!brs.isEmpty()) {
                            c.setBranches(brs);
                        }
                        c.setFetchObjects(lfs); // replay rule of the recording: objects are fetched only when lfs=1 is present (R-90)
                        PullResult r = c.call();
                        if (lfs) {
                            List<String> missing = new ArrayList<>();
                            r.unfetchedObjects().forEach(u -> missing.add(u.id()));
                            missing.sort(null);
                            extra.put("missing", missing);
                        }
                    }
                }
                case "unbundle" -> {
                    boolean secret = false;
                    for (List<String> kv : opts) {
                        secret |= kv.get(0).equals("secret");
                    }
                    try (Hg h = open(target, false, false)) {
                        UnbundleCommand c = h.unbundle().setSource(work.resolve(Json.str(step.get("file"))));
                        if (secret) {
                            c.setNewAsSecret(true);
                        }
                        UnbundleResult r = c.call();
                    }
                }
                case "bundle" -> {
                    boolean includeSecret = false;
                    for (List<String> kv : opts) {
                        includeSecret |= kv.get(0).equals("includesecret");
                    }
                    try (Hg h = open(target, false, includeSecret)) {
                        BundleCommand c = h.bundle().setOutput(work.resolve("out.hg"));
                        List<RevisionSelector> revs = new ArrayList<>();
                        List<BranchName> brs = new ArrayList<>();
                        List<NodeId> base = new ArrayList<>();
                        for (List<String> kv : opts) {
                            switch (kv.get(0)) {
                                case "all" -> c.setAll(true);
                                case "type" -> c.setSpec(BundleSpec.parse(kv.get(1)));
                                case "rev" -> revs.add(new RevisionSelector.Any(kv.get(1)));
                                case "branch" -> brs.add(new BranchName(kv.get(1)));
                                case "base" -> base.add(resolve(work, target, kv.get(1)));
                                case "includesecret" -> { }
                                default -> throw new IllegalStateException("모르는 옵션 " + kv);
                            }
                        }
                        if (!revs.isEmpty()) {
                            c.setRevisions(revs);
                        }
                        if (!brs.isEmpty()) {
                            c.setBranches(brs);
                        }
                        if (!base.isEmpty()) {
                            c.setBase(base);
                        }
                        if (step.get("dest") != null) {
                            c.setDestinationPath(work.resolve(Json.str(step.get("dest"))));
                        }
                        BundleResult r = c.call();
                        extra.put("count", r.spec().isStream() ? "-" : String.valueOf(r.changesetCount()));
                        if (System.getenv("S08_DEBUG") != null) {
                            System.out.println("DEBUG bundle result " + r);
                        }
                    }
                }
                case "fork" -> {
                    try (Hg h = open(work.resolve(Json.str(step.get("src"))), false, false)) {
                        h.fork().setDestination(target).call();
                    }
                }
                default -> throw new IllegalStateException(op);
            }
            return new Outcome(true, null, null, extra);
        } catch (HgException e) {
            return new Outcome(false, e instanceof HgAuthException ? "auth" : "fail", e.getMessage(), extra);
        } catch (Exception e) {
            return new Outcome(false, "fail", e.toString(), extra);
        }
    }

    private static Map<String, Object> inspectBundle(Path home, Path path) throws IOException, InterruptedException {
        if (!Files.exists(path)) {
            return null;
        }
        byte[] head = new byte[6];
        try (InputStream in = Files.newInputStream(path)) {
            in.readNBytes(head, 0, 6);
        }
        String magic4 = new String(head, 0, 4, StandardCharsets.ISO_8859_1);
        Run spec = hg(home, List.of("debugbundle", "--spec", path.toString()));
        Run body = hg(home, List.of("debugbundle", path.toString()));
        List<String> parts = new ArrayList<>();
        List<String> nodes = new ArrayList<>();
        List<String> phases = new ArrayList<>();
        String cur = null;
        if (magic4.equals("HG20")) {
            for (String line : body.out().split("\n")) {
                if (line.startsWith("    ")) {
                    String[] w = line.trim().split("\\s+");
                    if ("changegroup".equals(cur)) {
                        nodes.add(w[0].substring(0, 12));
                    } else if ("phase-heads".equals(cur)) {
                        phases.add(w[0].substring(0, 12) + " " + w[1]);
                    }
                } else if (line.contains(" -- ")) {
                    cur = line.split(" -- ")[0];
                    if (Set.of("changegroup", "phase-heads", "obsmarkers", "stream2").contains(cur)) {
                        String ver = "";
                        if (line.contains("version: ")) {
                            ver = line.split("version: ")[1].split("}")[0].split(",")[0];
                        }
                        parts.add((cur + " " + ver).trim());
                    }
                }
            }
        } else {
            for (String l : body.out().split("\n")) {
                if (l.length() == 40) {
                    nodes.add(l.substring(0, 12));
                }
            }
            parts.add("changegroup 01");
        }
        parts.sort(null);
        nodes.sort(null);
        phases.sort(null);
        Map<String, Object> m = new TreeMap<>();
        m.put("magic", magic4.equals("HG10") ? new String(head, StandardCharsets.ISO_8859_1) : magic4);
        String sp = spec.out().trim();
        m.put("spec", spec.rc() == 0 ? sp.split(";requirements")[0] : null);
        m.put("parts", parts);
        m.put("nodes", nodes);
        m.put("phases", phases);
        m.put("readable", body.rc() == 0);
        return m;
    }

    private static Map<String, Object> forkChecks(Path work, Path src, Path dst) throws IOException, InterruptedException {
        Map<String, Object> out = new TreeMap<>();
        int linked = 0;
        int total = 0;
        Path store = dst.resolve(".hg/store");
        for (String p : walk(store)) {
            if (p.startsWith("00changelog.") || p.startsWith("00manifest.") || p.startsWith("data/")) {
                total++;
                if (((Integer) Files.getAttribute(store.resolve(p), "unix:nlink")) > 1) {
                    linked++;
                }
            }
        }
        out.put("hardlinked", total > 0 && linked == total ? "all" : linked == 0 ? "none" : "some");
        String hgrc = read(dst.resolve(".hg/hgrc"));
        boolean hooks = false;
        if (hgrc != null) {
            for (String l : hgrc.split("\n")) {
                hooks |= !l.startsWith("#") && l.contains("[hooks]");
            }
        }
        out.put("copied_hooks", hooks);
        // whichever side is written to, the other side's file content must stay unchanged (committed with real hg)
        for (Object[] c : new Object[][] {{dst, src, "write_fork_keeps_source"}, {src, dst, "write_source_keeps_fork"}}) {
            Path a = (Path) c[0];
            Path b = (Path) c[1];
            String key = (String) c[2];
            Map<String, String> before = treeHash(b);
            hg(work, repoArgs(a, "update", "-q", "-C", "tip"));
            Files.writeString(a.resolve("zz-" + key), key);
            hg(work, repoArgs(a, "add", "-q", a.resolve("zz-" + key).toString()));
            try (Stream<Path> s = Files.list(a)) {
                for (Path f : s.sorted().toList()) {
                    if (!f.getFileName().toString().equals(".hg") && Files.isRegularFile(f)
                            && !f.getFileName().toString().equals("zz-" + key)) {
                        Files.writeString(f, "more\n", StandardOpenOption.APPEND);
                    }
                }
            }
            Run r = hg(work, repoArgs(a, "commit", "-q", "-m", key, "-d", "0 0"));
            out.put(key, r.rc() == 0 && treeHash(b).equals(before));
        }
        return out;
    }

    static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> s = Files.walk(from)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Path d = to.resolve(from.relativize(p).toString());
                if (Files.isSymbolicLink(p)) {
                    Files.createSymbolicLink(d, Files.readSymbolicLink(p));
                } else if (Files.isDirectory(p)) {
                    Files.createDirectories(d);
                } else {
                    Files.createDirectories(d.getParent());
                    Files.copy(p, d, StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
        }
    }
}
