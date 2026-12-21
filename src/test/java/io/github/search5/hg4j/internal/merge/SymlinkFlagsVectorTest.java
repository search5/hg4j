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
package io.github.search5.hg4j.internal.merge;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.model.ConflictedFile;
import io.github.search5.hg4j.model.GraftOutcome;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.model.MergedFile;
import io.github.search5.hg4j.model.TreeMergeResult;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * Golden values of S13 A-12a ({@code vectors/S13/symflags.*}): for a merge involving symlinks, the flags, the content, the unresolved files with their conflict kinds, and the committed file revisions. One file is one
 * combination. Tree merge, the previews of merge and squash, and the preview of graft must give the same result, and executing (committing) merge and graft must create the same file revisions.
 */
@Tag("slow")
class SymlinkFlagsVectorTest {
    private static final HgUser USER = new HgUser("o");
    private static final OffsetDateTime DATE = OffsetDateTime.of(1970, 1, 1, 0, 16, 40, 0, ZoneOffset.UTC);
    private static final List<String> SCENES = List.of("one-merge", "one-graft", "one-graft-plain", "two-ab", "two-ba");

    private static Map<String, Object> golden() throws Exception {
        return Json.map(Vectors.json("S13", "symflags.json.xz"));
    }

    private static Hg open(Path repo) throws Exception {
        return Hg.open(repo, OpenOptions.defaults().environment(
                HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build()));
    }

    private static String text(InputStream in) throws Exception {
        try (in) {
            return new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    private static String label(Map<String, Object> texts, String data) {
        for (Map.Entry<String, Object> e : texts.entrySet()) {
            if (e.getValue().equals(data)) {
                return e.getKey();
            }
        }
        return data.contains("<<<<<<<") ? "CF" : data.replace("\n", "\\n");
    }

    private static Map<String, String> manifest(Path repo, String rev) throws Exception {
        TestHg.Out o = TestHg.run(repo, "manifest", "--debug", "-r", rev);
        assertThat(o.rc()).as(o.out()).isZero();
        Map<String, String> out = new TreeMap<>();
        for (String l : o.out().split("\n")) {
            char f = l.charAt(45);
            out.put(l.substring(47), l.substring(0, 40) + " " + (f == '*' ? "x" : f == '@' ? "l" : "f"));
        }
        return out;
    }

    private static boolean unresolved(Object expected) {
        return expected != null && (Boolean) Json.list(expected).get(2);
    }

    /** The conflict kind an unresolved file must have: delete if one side lacks the file, symlink if either side is a symlink, otherwise content (A-12a (1), O-14). */
    private static ConflictedFile.Kind kindOf(String name, Object expected) {
        String[] s = name.split("_");
        String ours = s[s.length - 2];
        String theirs = s[s.length - 1];
        if (ours.equals("N") || theirs.equals("N")) {
            return ConflictedFile.Kind.DELETE;
        }
        return ours.charAt(0) == 'l' || theirs.charAt(0) == 'l' ? ConflictedFile.Kind.SYMLINK : ConflictedFile.Kind.CONTENT;
    }

    /** Whether the conflict lists of the preview and the execution equal the golden unresolved files and kinds. */
    private static void sameConflicts(List<String> bad, String where, Map<String, Object> files, List<ConflictedFile> got) {
        Map<String, ConflictedFile.Kind> mine = new TreeMap<>();
        for (ConflictedFile c : got) {
            mine.put(c.path(), c.kind());
        }
        Map<String, ConflictedFile.Kind> want = new TreeMap<>();
        files.forEach((n, v) -> {
            if (unresolved(v)) {
                want.put(n, kindOf(n, v));
            }
        });
        Set<String> all = new HashSet<>(mine.keySet());
        all.addAll(want.keySet());
        for (String n : all) {
            if (mine.get(n) != want.get(n)) {
                bad.add(where + " 충돌 " + n + ": 기대 " + want.get(n) + " 실제 " + mine.get(n));
            }
        }
    }

    /** Per-file flags and content of the merge computation (the one every command uses). A conflicted file keeps the surviving entry; a content conflict holds content that contains the conflict markers. */
    private static void plannedEntries(List<String> bad, String scene, Path root, Map<String, Object> s, Map<String, Object> texts)
            throws Exception {
        Map<String, Object> nodes = Json.map(s.get("nodes"));
        OpenRepo repo = OpenRepo.open(root, HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "")).build());
        RepoState st = RepoState.of(repo);
        TreeMerge tm = new TreeMerge(new io.github.search5.hg4j.internal.merge.Files(st, LfsObjectAccess.local(repo.lfsObjectsDir())),
                TreeMergeVectorTest.options(repo, false));
        int ours = S13Golden.rev(st, Json.str(nodes.get("ours")));
        int theirs = S13Golden.rev(st, Json.str(nodes.get("theirs")));
        String op = Json.str(s.get("op"));
        MergeModel.Plan plan;
        if (op.startsWith("graft")) {
            io.github.search5.hg4j.internal.merge.Files files = new io.github.search5.hg4j.internal.merge.Files(st,
                    LfsObjectAccess.local(repo.lfsObjectsDir()));
            int base = op.equals("graft") ? S13Golden.rev(st, Json.str(nodes.get("base"))) : st.revlog().p1(theirs);
            plan = tm.merge(files.manifest(ours), files.manifest(theirs), List.of(base), ours, theirs);
        } else {
            plan = tm.merge(ours, theirs, MergeSettings.selectBases(st, repo.config(), ours, theirs));
        }
        for (Map.Entry<String, Object> e : Json.map(s.get("files")).entrySet()) {
            String name = e.getKey();
            MergeModel.Res r = plan.changes.get(name);
            if (r == null) {
                MergeModel.Ent o = plan.ours.get(name);
                r = o == null ? MergeModel.Res.ABSENT : MergeModel.Res.entry(o, o.flag());
            } else if (r.type == MergeModel.Res.Type.CONFLICT && r.kind != MergeModel.Kind.CONTENT) {
                r = r.kept;
            }
            String actual = "-";
            if (r != null && r.type != MergeModel.Res.Type.ABSENT) {
                actual = (r.flag.isEmpty() ? "f" : r.flag) + " "
                        + label(texts, new String(tm.content(r, name), StandardCharsets.ISO_8859_1));
            }
            String want = "-";
            if (e.getValue() != null) {
                want = Json.str(Json.list(e.getValue()).get(0)) + " " + Json.str(Json.list(e.getValue()).get(1));
            }
            if (!actual.equals(want)) {
                bad.add(scene + " 계산 " + name + ": 기대 " + want + " 실제 " + actual);
            }
        }
    }

    @Test
    void treeMergeAndPreviewsMatchHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Map<String, Object> g = golden();
        Map<String, Object> texts = Json.map(g.get("texts"));
        RepoBundle bundle = Vectors.bundle("S13", "symflags-repos.tar.xz");
        List<String> bad = new ArrayList<>();
        int total = 0;
        for (String scene : SCENES) {
            Map<String, Object> s = Json.map(Json.map(g.get("scenes")).get(scene));
            Map<String, Object> files = Json.map(s.get("files"));
            Map<String, Object> nodes = Json.map(s.get("nodes"));
            String repoName = Json.str(s.get("repo"));
            Path work = bundle.freshCopy(repoName);
            try (Hg hg = open(work.resolve(repoName))) {
                total += files.size();
                NodeId ours = NodeId.fromHex(Json.str(nodes.get("ours")));
                NodeId theirs = NodeId.fromHex(Json.str(nodes.get("theirs")));
                if (Json.str(s.get("op")).startsWith("graft")) {
                    var graft = hg.graft().setDestination(ours).setSources(List.of(theirs)).setUser(USER).setDate(DATE).setDryRun(true);
                    if (Json.str(s.get("op")).equals("graft")) {
                        graft.setBase(NodeId.fromHex(Json.str(nodes.get("base"))));
                    }
                    GraftOutcome o = graft.call();
                    sameConflicts(bad, scene + " graft", files, o instanceof GraftOutcome.Conflicted c ? c.files() : List.of());
                    plannedEntries(bad, scene, work.resolve(repoName), s, texts);
                    continue;
                }
                TreeMergeResult r = hg.treeMerge().setOurs(ours).setTheirs(theirs).call();
                sameConflicts(bad, scene + " tree", files, r.conflicts());
                MergeOutcome m = hg.merge().setP1(ours).setP2(theirs).setUser(USER).setMessage("r").setDate(DATE).setDryRun(true).call();
                sameConflicts(bad, scene + " merge", files, m instanceof MergeOutcome.Conflicted c ? c.files() : List.of());
                MergeOutcome q = hg.squash().setP1(ours).setP2(theirs).setUser(USER).setMessage("r").setDate(DATE).setDryRun(true).call();
                sameConflicts(bad, scene + " squash", files, q instanceof MergeOutcome.Conflicted c ? c.files() : List.of());

                plannedEntries(bad, scene, work.resolve(repoName), s, texts);
                // the additions and removals of the public result (flags and content); a delete-conflict file is in neither list, so it is checked only through the computation result above
                Map<String, String> oursEntries = manifest(work.resolve(repoName), ours.toHex());
                Map<String, MergedFile> added = new HashMap<>();
                r.additions().forEach(f -> added.put(f.path(), f));
                Set<String> deleted = new HashSet<>(r.deletions());
                Path ref = work.resolve(repoName);
                for (Map.Entry<String, Object> e : files.entrySet()) {
                    String name = e.getKey();
                    if (unresolved(e.getValue()) && kindOf(name, e.getValue()) == ConflictedFile.Kind.DELETE) {
                        continue;
                    }
                    MergedFile f = added.get(name);
                    String actual;
                    if (unresolved(e.getValue()) && kindOf(name, e.getValue()) == ConflictedFile.Kind.SYMLINK) {
                        actual = f == null ? "ours" : "added";
                    } else if (f != null) {
                        String mode = f.mode().name();
                        String flag = mode.startsWith("SYM") || mode.equals("LINK") ? "l" : mode.startsWith("EXEC") ? "x" : "f";
                        actual = flag + " " + label(texts, text(f.openContent()));
                    } else if (deleted.contains(name) || !oursEntries.containsKey(name)) {
                        actual = "-";
                    } else {
                        actual = "ours";
                    }
                    String want = "-";
                    if (e.getValue() != null) {
                        want = Json.str(Json.list(e.getValue()).get(0)) + " " + Json.str(Json.list(e.getValue()).get(1));
                    }
                    if (actual.equals("ours")) {
                        // an entry absent from the list must be ours unchanged
                        String[] side = name.split("_");
                        String o = side[side.length - 2];
                        String t = o.substring(1);
                        actual = o.charAt(0) + " " + (t.equals("R") ? "B" : t);
                    }
                    if (!actual.equals(want)) {
                        bad.add(scene + " 항목 " + name + ": 기대 " + want + " 실제 " + actual);
                    }
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
        System.out.println("S13 symflags files " + total + ", mismatches " + bad.size());
        Files.write(Path.of("build/s13-symflags.txt"), bad);
        assertThat(bad.size()).as(String.join("\n", bad.subList(0, Math.min(40, bad.size())))).isZero();
    }

    /**
     * Committed file revisions (reused or new) and flags. A conflicted file cannot be committed, so on top of each of the two heads a changeset that deletes only those files is added,
     * and then the real merge (graft with the specified base) is committed (the revisions of the other files and the lowest common ancestor are unchanged).
     */
    @Test
    void committedFileRevisionsMatchHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Map<String, Object> g = golden();
        RepoBundle bundle = Vectors.bundle("S13", "symflags-repos.tar.xz");
        List<String> bad = new ArrayList<>();
        int compared = 0;
        for (String scene : List.of("one-merge", "one-graft", "two-ab", "two-ba")) {
            Map<String, Object> s = Json.map(Json.map(g.get("scenes")).get(scene));
            Map<String, Object> files = Json.map(s.get("files"));
            Map<String, Object> nodes = Json.map(s.get("nodes"));
            String repoName = Json.str(s.get("repo"));
            Path work = bundle.freshCopy(repoName);
            try {
                Path repo = work.resolve(repoName);
                List<String> conflicted = files.entrySet().stream().filter(e -> unresolved(e.getValue())).map(Map.Entry::getKey).sorted().toList();
                Map<String, String> pruned = new HashMap<>();
                for (String side : new String[] {"ours", "theirs"}) {
                    ok(repo, "update", "-q", "-C", Json.str(nodes.get(side)));
                    for (int i = 0; i < conflicted.size(); i += 500) {
                        List<String> cmd = new ArrayList<>(List.of("remove", "-q", "-f"));
                        for (String n : conflicted.subList(i, Math.min(conflicted.size(), i + 500))) {
                            if (manifestHas(repo, Json.str(nodes.get(side)), n)) {
                                cmd.add(n);
                            }
                        }
                        if (cmd.size() > 3) {
                            ok(repo, cmd.toArray(new String[0]));
                        }
                    }
                    ok(repo, "commit", "-q", "-m", "prune " + side, "-d", "500 0");
                    pruned.put(side, TestHg.run(repo, "log", "-r", ".", "-T", "{node}").out().trim());
                }
                ok(repo, "update", "-q", "-C", "null");
                NodeId ours = NodeId.fromHex(pruned.get("ours"));
                NodeId theirs = NodeId.fromHex(pruned.get("theirs"));
                String result;
                try (Hg hg = open(repo)) {
                    if (scene.equals("one-graft")) {
                        GraftOutcome o = hg.graft().setDestination(ours).setSources(List.of(theirs))
                                .setBase(NodeId.fromHex(Json.str(nodes.get("base")))).setUser(USER).setDate(DATE).call();
                        result = ((GraftOutcome.Applied) o).steps().get(0).result().toHex();
                    } else {
                        MergeOutcome o = hg.merge().setP1(ours).setP2(theirs).setUser(USER).setMessage("r").setDate(DATE).call();
                        result = ((MergeOutcome.Created) o).node().toHex();
                    }
                }
                Map<String, String> got = manifest(repo, result);
                Map<String, String> a = manifest(repo, pruned.get("ours"));
                Map<String, String> c = manifest(repo, pruned.get("theirs"));
                for (Map.Entry<String, Object> e : files.entrySet()) {
                    if (unresolved(e.getValue())) {
                        continue;
                    }
                    compared++;
                    String n = e.getKey();
                    String actual = "-";
                    if (got.containsKey(n)) {
                        String node = got.get(n).substring(0, 40);
                        String from = a.containsKey(n) && a.get(n).startsWith(node) ? "ours"
                                : c.containsKey(n) && c.get(n).startsWith(node) ? "theirs" : "new";
                        actual = got.get(n).substring(41) + " " + from;
                    }
                    String want = "-";
                    if (e.getValue() != null) {
                        want = Json.str(Json.list(e.getValue()).get(0)) + " " + Json.str(Json.list(e.getValue()).get(3));
                    }
                    if (!actual.equals(want)) {
                        bad.add(scene + " 커밋 " + n + ": 기대 " + want + " 실제 " + actual);
                    }
                }
                ok(repo, "verify", "-q");
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
        System.out.println("S13 symflags committed " + compared + ", mismatches " + bad.size());
        Files.write(Path.of("build/s13-symflags-commit.txt"), bad);
        assertThat(bad.size()).as(String.join("\n", bad.subList(0, Math.min(40, bad.size())))).isZero();
    }

    private final Map<String, Set<String>> manifests = new HashMap<>();

    private boolean manifestHas(Path repo, String node, String name) throws Exception {
        Set<String> s = manifests.get(repo + node);
        if (s == null) {
            s = manifest(repo, node).keySet();
            manifests.put(repo + node, s);
        }
        return s.contains(name);
    }

    private static void ok(Path repo, String... args) throws Exception {
        TestHg.Out o = TestHg.run(repo, args);
        assertThat(o.rc()).as(o.out()).isZero();
    }
}
