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
package io.github.search5.hg4j.internal.admin;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.RepoLock;
import io.github.search5.hg4j.internal.txn.Recovery;
import io.github.search5.hg4j.internal.txn.Rollback;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.SafeFiles;
import vectors.Vectors;

/** Runs the S15 reference vectors for {@code verify} (85 scenes, each expanded into its variant runs) and for fncache rebuilding (11 scenes), S15 sections 3 and 4. The pass/fail judgment re-implements the reference replayer's rules in Java. */
class VerifyVectorTest {
    private static final Map<String, List<String>> MUST = new LinkedHashMap<>();
    private static final Set<String> SERVER_ERROR = Set.of("changeset-time-nan", "changeset-time-inf", "changeset-time-neginf",
            "changeset-time-infinity");
    private static final Set<String> SERVER_REJECT = Set.of("dothg-empty", "dothg-store-only");
    private static final Set<String> EITHER = Set.of("changelog-data-missing", "changelog-partial-entry", "obsstore-garbage",
            "phaseroots-garbage");

    static {
        for (String n : new String[] {"filelog-byte", "filelog-node", "filelog-fulllen", "filelog-linkrev-high", "filelog-parent",
            "filelog-flags", "filelog-version", "filelog-missing", "filelog-truncated", "filelog-partial-entry",
            "filelog-lastrev-dropped", "filelog-swapped", "filelog-empty", "copysource-missing", "journal-store-entries",
            "changeset-missing-file"}) {
            MUST.put(n, List.of("a"));
        }
        for (String n : new String[] {"manifest-byte", "manifest-lastrev-dropped", "manifest-missing", "manifest-unsorted",
            "manifest-duplicate", "manifest-bad-flag", "manifest-short-line", "manifest-no-newline", "manifest-no-nul"}) {
            MUST.put(n, List.of("manifest"));
        }
        for (String n : new String[] {"changelog-byte", "changelog-lastrev-dropped", "changelog-data-truncated", "changelog-data-extra",
            "changeset-bad-date", "changeset-bad-manifest-hex", "changeset-short-header", "changeset-odd-extra",
            "changeset-date-no-zone"}) {
            MUST.put(n, List.of("changelog"));
        }
        MUST.put("changelog-two-damaged", List.of("changelog", "c"));
        MUST.put("censored", List.of("s"));
        MUST.put("lfs-blob-missing", List.of("l.bin", "m.bin"));
        MUST.put("lfs-blob-corrupt", List.of("l.bin", "m.bin"));
        MUST.put("changeset-extra-file", List.of("zzz"));
        MUST.put("manifest-dotdot-path", List.of("../x"));
    }

    private static Map<String, String> tree(Path hg) throws IOException {
        Map<String, String> out = new TreeMap<>();
        if (!Files.exists(hg)) {
            return out;
        }
        try (var s = Files.walk(hg)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = hg.relativize(p).toString();
                if (rel.startsWith("cache") || rel.startsWith("wcache") || p.equals(hg)) {
                    continue;
                }
                if (Files.isSymbolicLink(p)) {
                    out.put(rel, "l " + Files.readSymbolicLink(p));
                } else if (Files.isDirectory(p)) {
                    out.put(rel, "d");
                } else {
                    out.put(rel, "f " + java.util.HexFormat.of().formatHex(Files.readAllBytes(p)));
                }
            }
        }
        return out;
    }

    private static HgEnvironment env(List<Object> config, long timeoutZero) {
        HgEnvironment.Builder b = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"));
        for (Object c : config) {
            String s = Json.str(c);
            int eq = s.indexOf('=');
            String key = s.substring(0, eq);
            int dot = key.indexOf('.');
            b.configOverride(key.substring(0, dot), key.substring(dot + 1), s.substring(eq + 1));
        }
        return b.build();
    }

    // Related rules: S15 3.2 item 7, D-6 (lfs-blob-missing, lfs-blob-corrupt), V-8a (layout-v0, layout-nofncache, nodemap, lfs, largefiles)
    @Test
    void verify_정답() throws Exception {
        List<Object> all = Json.list(Json.map(Vectors.json("S15", "expected.json.xz")).get("verify"));
        var bundle = Vectors.bundle("S15", "repos.tar.xz");
        List<String> failures = new ArrayList<>();
        int total = 0;
        String only = System.getenv("S15_ONLY");
        for (Object o : all) {
            Map<String, Object> entry = Json.map(o);
            String id = Json.str(entry.get("id"));
            if (only != null && !id.contains(only)) {
                continue;
            }
            Map<String, Object> std = Json.map(Json.map(entry.get("runs")).get("std"));
            for (String variant : std.keySet()) {
                if (variant.equals("quiet")) {
                    continue;
                }
                total++;
                Path work = bundle.freshCopy(id);
                try {
                    String p = verifyOne(entry, id, variant, work.resolve(id));
                    if (p != null) {
                        failures.add(id + " " + variant + ": " + p);
                    }
                } catch (Throwable t) {
                    failures.add(id + " " + variant + ": 예외 " + t);
                } finally {
                    SafeFiles.deleteTree(work);
                }
            }
        }
        assertThat(total).isGreaterThan(0);
        assertThat(failures).as("verify 정답 %d건 중 실패 %d", total, failures.size()).isEmpty();
    }

    private static String verifyOne(Map<String, Object> entry, String id, String variant, Path repo) throws Exception {
        for (String lk : new String[] {".hg/store/lock", ".hg/wlock"}) {
            Path p = repo.resolve(lk);
            if (Files.isSymbolicLink(p)) {
                Files.delete(p);
                String self = RepoLock.selfOwner();
                Files.createSymbolicLink(p, Path.of(self.substring(0, self.lastIndexOf(':')) + ":1"));
            }
        }
        Path hg = repo.resolve(".hg");
        Map<String, String> before = tree(hg);
        Map<String, Object> runs = Json.map(entry.get("runs"));
        List<Map<String, Object>> exp = new ArrayList<>();
        for (String label : new String[] {"std", "rust"}) {
            exp.add(Json.map(Json.map(Json.map(runs.get(label))).get(variant)));
        }
        Set<Long> rcs = new HashSet<>();
        exp.forEach(e -> rcs.add(Json.num(e.get("rc"))));
        boolean ok;
        Verifier.Report rep = null;
        String failure = null;
        try {
            OpenRepo open = OpenRepo.open(repo, env(Json.list(entry.get("config")), 0));
            try {
                if (variant.equals("recover-verify")) {
                    Recovery.recover(RepoLayout.open(repo), 0);
                }
                Verifier.Options o = new Verifier.Options();
                o.checkLargefiles = variant.equals("large");
                o.largefilesAllRevisions = o.checkLargefiles;
                o.largefilesContents = o.checkLargefiles;
                rep = Verifier.run(open, o);
            } finally {
                open.close();
            }
            ok = true;
        } catch (IOException | RuntimeException e) {
            ok = false;
            failure = e.toString();
        }
        List<String> problems = new ArrayList<>();
        if (!variant.equals("recover-verify") && !tree(hg).equals(before)) {
            problems.add("verify 가 저장소를 바꿈");
        }
        if (SERVER_REJECT.contains(id)) {
            return ok ? "열지 않고 거절해야 함" : null;
        }
        if (SERVER_ERROR.contains(id)) {
            if (!ok) {
                return "거절하지 말고 오류로 보고해야 함 " + failure;
            }
            boolean named = rep.kept().stream().anyMatch(p -> p.target().equals("changelog"));
            return rep.errors() < 1 || !named ? "해석 불가 시각을 오류로 세지 않음" : null;
        }
        if (!ok) {
            if (!rcs.contains(255L) && !EITHER.contains(id)) {
                problems.add("거절하면 안 됨: " + failure);
            }
            return problems.isEmpty() ? null : String.join("; ", problems);
        }
        if (rcs.equals(Set.of(255L)) && !EITHER.contains(id)) {
            return "거절해야 함, 보고 " + rep.errors() + "/" + rep.warnings();
        }
        long wantRc = EITHER.contains(id) || id.equals("largefiles-missing") && variant.equals("large") ? 1 : rcs.stream().sorted().findFirst().get();
        long rc = rep.errors() > 0 ? 1 : 0;
        if (rc != wantRc) {
            problems.add("rc " + rc + ", 기대 " + wantRc + " 항목 " + rep.kept().stream().map(p -> p.target() + ":" + p.text()).limit(6).toList());
        }
        Map<String, Object> e0 = exp.get(0);
        if (Json.num(e0.get("rc")) == 0) {
            long nwarn = 0;
            for (Object l : Json.list(e0.get("err"))) {
                Matcher m = Pattern.compile("^(\\d+) warnings encountered!$").matcher(Json.str(l));
                if (m.matches()) {
                    nwarn = Long.parseLong(m.group(1));
                }
            }
            if ((id.startsWith("fncache") || id.startsWith("stray")) && rep.warnings() != nwarn) {
                problems.add("warnings " + rep.warnings() + ", 기대 " + nwarn);
            }
            Map<String, Object> stdVerify = Json.map(Json.map(Json.map(runs.get("std"))).get("verify"));
            for (Object l : Json.list(stdVerify.get("out"))) {
                Matcher m = Pattern.compile("^checked (\\d+) changesets with (\\d+) changes to (\\d+) files$").matcher(Json.str(l));
                if (m.matches()) {
                    long[] want = {Long.parseLong(m.group(1)), Long.parseLong(m.group(2)), Long.parseLong(m.group(3))};
                    long[] got = {rep.changesets(), rep.fileRevisions(), rep.files()};
                    if (!Arrays.equals(want, got)) {
                        problems.add("counts " + Arrays.toString(got) + ", 기대 " + Arrays.toString(want));
                    }
                }
            }
        }
        if (id.equals("nodemap-damaged") && (rep.warnings() < 1 || rep.errors() != 0)) {
            problems.add("손상된 nodemap 은 경고로만 보고해야 함: 경고 " + rep.warnings() + " 오류 " + rep.errors());
        }
        if (id.equals("nodemap") && rep.warnings() != 0) {
            problems.add("멀쩡한 nodemap 에 경고가 있음 " + rep.kept());
        }
        List<String> must = id.equals("journal-store-entries") && variant.equals("verify") ? List.of() : MUST.getOrDefault(id, List.of());
        Set<String> targets = new HashSet<>();
        rep.kept().forEach(p -> targets.add(p.target()));
        for (String t : must) {
            if (!targets.contains(t)) {
                problems.add("대상 누락 " + t + " (답 " + targets + ")");
            }
        }
        if (id.startsWith("journal") && variant.equals("verify") && !rep.abandoned()) {
            problems.add("남은 트랜잭션을 알리지 않음");
        }
        if (variant.equals("recover-verify") && Files.exists(hg.resolve("store/journal"))) {
            problems.add("journal 이 남음");
        }
        return problems.isEmpty() ? null : String.join("; ", problems);
    }

    @Test
    void fncache_다시_만들기_정답() throws Exception {
        List<Object> all = Json.list(Json.map(Vectors.json("S15", "expected.json.xz")).get("rebuild"));
        var bundle = Vectors.bundle("S15", "repos.tar.xz");
        List<String> failures = new ArrayList<>();
        for (Object o : all) {
            Map<String, Object> entry = Json.map(o);
            String id = Json.str(entry.get("id"));
            Path work = bundle.freshCopy(id);
            try {
                String p = rebuildOne(entry, id, work.resolve(id));
                if (p != null) {
                    failures.add(id + ": " + p);
                }
            } catch (Throwable t) {
                failures.add(id + ": 예외 " + t);
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
        assertThat(failures).as("rebuild 정답 %d건", all.size()).isEmpty();
    }

    private static String rebuildOne(Map<String, Object> entry, String id, Path repo) throws Exception {
        Path hg = repo.resolve(".hg");
        Map<String, String> before = tree(hg);
        Map<String, Object> exp = Json.map(Json.map(entry.get("runs")).get("std"));
        RepoLayout layout = RepoLayout.open(repo);
        RebuildFncache.Result r = null;
        Throwable thrown = null;
        try {
            r = RebuildFncache.run(layout, 0, null, null);
        } catch (IOException | RuntimeException e) {
            thrown = e;
        }
        if (id.startsWith("journal")) {
            return thrown != null && tree(hg).equals(before) ? null : "남은 트랜잭션이 있으면 거절하고 불변이어야 함";
        }
        if (thrown != null) {
            return "실패 " + thrown;
        }
        Path fnc = hg.resolve("store/fncache");
        if (exp.get("fncache") == null) {
            return Files.exists(fnc) ? "fncache 를 만들면 안 됨" : null;
        }
        Set<String> got = new HashSet<>(Arrays.asList(new String(Files.readAllBytes(fnc), StandardCharsets.UTF_8).split("\n", -1)));
        got.remove("");
        Set<String> want = new HashSet<>();
        Json.list(exp.get("fncache")).forEach(x -> want.add(Json.str(x)));
        if (!got.equals(want)) {
            Set<String> a = new HashSet<>(got);
            a.removeAll(want);
            Set<String> b = new HashSet<>(want);
            b.removeAll(got);
            return "fncache 다름 +" + a.stream().limit(3).toList() + " -" + b.stream().limit(3).toList();
        }
        long added = Json.list(exp.get("out")).stream().filter(x -> Json.str(x).startsWith("adding ")).count();
        long removed = Json.list(exp.get("out")).stream().filter(x -> Json.str(x).startsWith("removing ")).count();
        if (r.added() != added || r.removed() != removed) {
            return "추가/삭제 " + r + ", 기대 " + added + "/" + removed;
        }
        if (added + removed > 0) {
            Rollback.rollback(layout, 0, false);
            String old = before.get("store/fncache");
            String now = Files.exists(fnc) ? "f " + java.util.HexFormat.of().formatHex(Files.readAllBytes(fnc)) : null;
            if (!java.util.Objects.equals(old, now)) {
                return "rollback 으로 되돌아오지 않음";
            }
        } else if (!tree(hg).equals(before)) {
            return "바꿀 것이 없는데 저장소가 바뀜";
        }
        return null;
    }
}
