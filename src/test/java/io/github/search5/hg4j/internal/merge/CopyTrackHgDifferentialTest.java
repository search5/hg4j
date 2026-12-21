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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.merge.MergeModel.Kind;
import io.github.search5.hg4j.internal.merge.MergeModel.Plan;
import io.github.search5.hg4j.internal.merge.MergeModel.Res;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.HgRecording;
import vectors.Json;
import vectors.SafeFiles;

/**
 * Compares copy tracking (S13 section 7: R-2a name rings, R-17 criss-cross, R-13 move vs copy, R-20 folder moves) with the
 * result of a real hg (black box) on the same input. Each scene builds a repository with a small shell script and puts the
 * bookmarks {@code ours} and {@code theirs} on the two heads. In both directions hg's {@code merge} runs on a copy to obtain
 * the conflict list, delete-vs-modify conflicts, and the files and contents of the working folder, which are compared with the
 * tree merge computation of this library. The real hg can be replaced with the environment variable {@code COPYTRACK_HG}
 * (default /usr/bin/hg), for example to test the Rust version.
 *
 * <p>Reference recording: normally the recording in {@code src/test/resources/hg-recordings/copytrack-differential.jsonl.xz}
 * (a snapshot of the repository hg built and the results of both directions) is replayed. Modes and keys are described in
 * {@link HgRecording} ({@code HG4J_HG_LIVE=1} re-records, {@code HG4J_HG_CHECK=1} verifies against a real hg).
 */
@Tag("slow") // about 80 seconds against a real hg (a few seconds when replaying recordings); the slowTest task collects and runs these in parallel (BUILD.md)
class CopyTrackHgDifferentialTest {
    private static final String PRELUDE = """
            export HGRCPATH= HGUSER=t LC_ALL=C.UTF-8
            hg() { (ulimit -v 4000000; command "$HGBIN" "$@"); }
            text() { for i in 0 1 2 3 4 5 6 7 8 9 10 11; do echo "line $i"; done; }
            c() { hg commit -A -m "$1" -d "0 0" >/dev/null; }
            at() { hg up -q -C "$1"; }
            up9() { sed -i "s/line 9/$1/" "$2"; }
            tag() { hg bookmark -f -r "$2" "$1"; }
            hg init .
            """;

    /** A scene name and its script. The script ends by calling {@code tag ours N} and {@code tag theirs M}. */
    record Scene(String name, String script) {}

    private static final List<Scene> SCENES = List.of(
            new Scene("file-move-vs-copy-modify", """
                    text > s; echo f > f; c base
                    hg mv s t; c left
                    at 0; hg cp s a; up9 RIGHT s; c right
                    tag ours 1; tag theirs 2
                    """),
            new Scene("swap-names", """
                    text > a; echo b > b; c base
                    hg mv a tmp; hg mv b a; hg mv tmp b; c left
                    at 0; up9 RIGHT a; c right
                    tag ours 1; tag theirs 2
                    """),
            new Scene("ring-abc", """
                    text > a; echo b > b; echo c > c; c base
                    hg mv a tmp; hg mv b a; hg mv c b; hg mv tmp c; c left
                    at 0; up9 RIGHT a; c right
                    tag ours 1; tag theirs 2
                    """),
            new Scene("ring-abc-edit-b", """
                    text > a; text > b; text > c; sed -i 's/line 3/BBB/' b; sed -i 's/line 3/CCC/' c; c base
                    hg mv a tmp; hg mv b a; hg mv c b; hg mv tmp c; c left
                    at 0; up9 RIGHT b; c right
                    tag ours 1; tag theirs 2
                    """),
            new Scene("ring-abc-edit-c", """
                    text > a; text > b; text > c; sed -i 's/line 3/BBB/' b; sed -i 's/line 3/CCC/' c; c base
                    hg mv a tmp; hg mv b a; hg mv c b; hg mv tmp c; c left
                    at 0; up9 XX c; c right
                    tag ours 1; tag theirs 2
                    """),
            new Scene("ring-abcd", """
                    for n in a b c d; do text > $n; sed -i "s/line 3/$n/" $n; done; c base
                    hg mv a t; hg mv b a; hg mv c b; hg mv d c; hg mv t d; c left
                    at 0; up9 RIGHT a; up9 RIGHT c; c right
                    tag ours 1; tag theirs 2
                    """),
            new Scene("shift-chain", """
                    text > a; text > b; sed -i 's/line 3/B/' b; c base
                    hg mv b c; hg mv a b; c left
                    at 0; up9 RIGHT a; up9 R2 b; c right
                    tag ours 1; tag theirs 2
                    """),
            new Scene("swap-both-edited", """
                    text > a; text > b; sed -i 's/line 3/B/' b; c base
                    hg mv a tmp; hg mv b a; hg mv tmp b; up9 L a; c left
                    at 0; up9 RIGHT a; up9 R2 b; c right
                    tag ours 1; tag theirs 2
                    """),
            new Scene("both-move-different", """
                    text > a; echo f > f; c base
                    hg mv a b; c left
                    at 0; hg mv a z; c right
                    tag ours 1; tag theirs 2
                    """),
            new Scene("both-move-different-edit", """
                    text > a; echo f > f; c base
                    hg mv a b; c left
                    at 0; hg mv a z; up9 RIGHT z; c right
                    tag ours 1; tag theirs 2
                    """),
            new Scene("move-vs-copy-edit-orig", """
                    text > a; echo f > f; c base
                    hg mv a b; c left
                    at 0; hg cp a z; up9 RIGHT a; c right
                    tag ours 1; tag theirs 2
                    """),
            new Scene("copy-two-names-vs-edit", """
                    text > a; echo f > f; c base
                    hg cp a b; hg cp a c; c left
                    at 0; up9 RIGHT a; c right
                    tag ours 1; tag theirs 2
                    """),
            new Scene("ring-with-delete", """
                    text > a; text > b; text > c; sed -i 's/line 3/B/' b; sed -i 's/line 3/C/' c; c base
                    hg mv a tmp; hg mv b a; hg mv c b; hg mv tmp c; c left
                    at 0; hg rm b; up9 RIGHT a; c right
                    tag ours 1; tag theirs 2
                    """),
            new Scene("ring-ab-c-new", """
                    text > a; text > b; c base
                    hg mv a tmp; hg mv b c; hg mv tmp b; c left
                    at 0; up9 RIGHT a; c right
                    tag ours 1; tag theirs 2
                    """));

    /** Criss-cross (R-17): on two heads that merged the two bases P and Q into each other, this side moves OLD to NEW and the other side edits OLD. */
    private static List<Scene> crissCross() {
        String[][] names = {{"a", "b"}, {"b", "a"}, {"d/a", "e/a"}};
        String[][] shapes = {
            {"same", "echo p >> k; c P; at 0; echo q >> m; c Q"},
            {"differ", "sed -i 's/line 1$/P1/' OLD; c P; at 0; sed -i 's/line 6$/Q6/' OLD; c Q"},
            {"p-moved", "hg mv OLD NEW; c P; at 0; echo q >> m; c Q"},
            {"q-deleted-other", "echo p >> k; c P; at 0; hg rm OLD; c Q"},
            {"p-copy", "hg cp OLD NEW; c P; at 0; echo q >> m; c Q"}};
        List<Scene> out = new ArrayList<>();
        for (String[] sh : shapes) {
            for (String[] nm : names) {
                String body = "mkdir -p $(dirname OLD); text > OLD; echo k > k; echo m > m; c r\n"
                        + "at 0; " + sh[1] + "\n"
                        + "at 1; hg merge -q 2 2>&1 | head -3; c X0\n"
                        + "at 2; hg merge -q 1 2>&1 | head -3; c Y0\n"
                        + "at 3; mkdir -p $(dirname NEW); if [ -e OLD ]; then [ -e NEW ] || hg mv OLD NEW; up9 XB NEW; fi; echo x1 >> k; c X\n"
                        + "at 4; if [ -e OLD ]; then up9 YT OLD; fi; echo y1 >> m; c Y\n"
                        + "tag ours 5; tag theirs 6\n";
                out.add(new Scene("cc-" + sh[0] + "-" + nm[0].replace('/', '_') + "-" + nm[1].replace('/', '_'),
                        body.replace("OLD", nm[0]).replace("NEW", nm[1])));
            }
        }
        return out;
    }

    /**
     * Criss-cross with three bases: on two heads that merged the three branches P, Q and S in different orders, this side moves
     * the folder {@code d} (or a single file) and the other side edits a file that has to be followed.
     */
    private static List<Scene> threeBases() {
        String[][] shapes = {
            {"unrelated", "echo p >> k", "echo q >> m", "echo s >> n"},
            {"edit-lines", "sed -i 's/line 1$/P1/' d/a", "sed -i 's/line 4$/Q4/' d/a", "sed -i 's/line 6$/S6/' d/a"},
            {"edit-two", "sed -i 's/line 1$/P1/' d/a", "sed -i 's/line 4$/Q4/' d/b", "echo s >> n"},
            {"moved-in-one", "hg mv -q d e", "echo q >> m", "echo s >> n"},
            {"moved-and-edit", "hg mv -q d e", "sed -i 's/line 4$/Q4/' d/a", "echo s >> n"},
            {"file-moved", "hg mv d/a d/z", "sed -i 's/line 4$/Q4/' d/a", "echo s >> n"},
            {"copied", "hg cp d/a d/a2", "sed -i 's/line 4$/Q4/' d/a", "echo s >> n"},
            {"deleted-b", "hg rm d/b", "sed -i 's/line 4$/Q4/' d/a", "echo s >> n"}};
        String[][] moves = {
            {"dir", "if [ -d d -a ! -e e ]; then hg mv -q d e; fi"},
            {"file", "f=d/a; [ -e $f ] || f=d/z; [ -e $f ] || f=e/a; [ ! -e $f ] || { mkdir -p g; hg mv $f g/a; }"},
            {"dir-and-rename", "if [ -d d -a ! -e e ]; then hg mv -q d e; fi; [ ! -e e/a ] || hg mv e/a e/r"}};
        String merge = "hg merge -q --tool :local %d >/dev/null 2>&1 || true; hg resolve -q -m --all >/dev/null 2>&1 || true; c %s\n";
        List<Scene> out = new ArrayList<>();
        for (String[] sh : shapes) {
            for (String[] mv : moves) {
                String body = "mkdir -p d; text > d/a; text > d/b; sed -i 's/line 3/B/' d/b; echo k > k; echo m > m; echo n > n; c r\n"
                        + "at 0; " + sh[1] + "; c P\nat 0; " + sh[2] + "; c Q\nat 0; " + sh[3] + "; c S\n"
                        // P=1 Q=2 S=3. X0: P+Q+S, Y0: S+Q+P
                        + "at 1; " + merge.formatted(2, "x1") + merge.formatted(3, "x2") + "tag x0 .\n"
                        + "at 3; " + merge.formatted(2, "y1") + merge.formatted(1, "y2") + "tag y0 .\n"
                        + "at x0; " + mv[1] + "; echo x >> k; c X; tag ours .\n"
                        + "at y0; for f in d/a e/a d/z; do if [ -e $f ]; then up9 YT $f; break; fi; done; echo y >> m; c Y; tag theirs .\n";
                out.add(new Scene("three-" + sh[0] + "-" + mv[0], body));
            }
        }
        return out;
    }

    @Test
    void 기준이_셋인_폴더_이동_criss_cross_가_실제_hg_와_같다() throws Exception {
        // three-copied-dir: ours also leaves the followed d/a as a delete-vs-modify conflict (no text is lost)
        check("copytrack-three-bases", threeBases().stream().filter(s -> !s.name().equals("three-copied-dir")).toList());
    }

    private record Outcome(boolean abort, TreeSet<String> unresolved, TreeSet<String> del, TreeMap<String, String> files) {
        /** The shape stored in recordings (JSON values only). Replay and live runs both go through this shape into the same comparison code. */
        Map<String, Object> toData() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("abort", abort);
            m.put("unresolved", new ArrayList<>(unresolved));
            m.put("del", new ArrayList<>(del));
            m.put("files", new TreeMap<String, Object>(files));
            return m;
        }

        static Outcome fromData(Map<String, Object> m) {
            TreeMap<String, String> files = new TreeMap<>();
            Json.map(m.get("files")).forEach((k, v) -> files.put(k, Json.str(v)));
            TreeSet<String> unresolved = new TreeSet<>();
            Json.list(m.get("unresolved")).forEach(v -> unresolved.add(Json.str(v)));
            TreeSet<String> del = new TreeSet<>();
            Json.list(m.get("del")).forEach(v -> del.add(Json.str(v)));
            return new Outcome((Boolean) m.get("abort"), unresolved, del, files);
        }
    }

    private static String hgBin() {
        String v = System.getenv("COPYTRACK_HG");
        return v == null ? "/usr/bin/hg" : v;
    }

    private static final Pattern DEL = Pattern.compile("file '([^']+)' was deleted in");

    /** Reads the hg merge result of one direction after the script has run. */
    private static Outcome read(Path dir, String name) throws Exception {
        String out = Files.readString(dir.resolve(name + ".out"));
        TreeSet<String> unresolved = new TreeSet<>();
        for (String l : Files.readAllLines(dir.resolve(name + ".res"))) {
            if (l.startsWith("U ")) {
                unresolved.add(l.substring(2));
            }
        }
        TreeSet<String> del = new TreeSet<>();
        Matcher m = DEL.matcher(out);
        while (m.find()) {
            del.add(m.group(1));
        }
        TreeMap<String, String> files = new TreeMap<>();
        for (String l : Files.readAllLines(dir.resolve(name + ".files"))) {
            String rel = l.substring(2);
            files.put(rel, Files.readString(dir.resolve(name).resolve(rel), StandardCharsets.ISO_8859_1));
        }
        return new Outcome(out.contains("abort:"), unresolved, del, files);
    }

    /** The complete shell script given to hg (the hash of the recording key derives from this whole text). */
    private static String fullScript(Scene s) {
        return "set -e\nmkdir -p \"$D/repo\"; cd \"$D/repo\"\n" + PRELUDE + s.script() + """
                cd "$D"
                for dir in fwd rev; do
                  if [ $dir = fwd ]; then o=ours; t=theirs; else o=theirs; t=ours; fi
                  cp -a repo $dir; cd $dir
                  hg up -q -C $o
                  hg merge -r $t > ../$dir.out 2>&1 < /dev/null || true
                  hg resolve -l > ../$dir.res 2>&1 || true
                  (find . -path ./.hg -prune -o -type f ! -name '*.orig' -print | sort) > ../$dir.files
                  cd "$D"
                done
                """;
    }

    private static void runScript(Path dir, Scene s) throws Exception {
        String script = fullScript(s);
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", script).redirectErrorStream(true);
        pb.environment().put("D", dir.toString());
        pb.environment().put("HGBIN", hgBin());
        Process p = pb.start();
        String log = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as("대본 %s: %s", s.name(), log).isZero();
    }

    /** Compares the library's computation with hg's result in the same shape and returns the differences ({@code null} when equal). */
    private static String compare(Path repoDir, boolean forward, Outcome hg) throws Exception {
        OpenRepo repo = OpenRepo.open(repoDir, HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
        RepoState st = RepoState.of(repo);
        io.github.search5.hg4j.internal.merge.Files f = new io.github.search5.hg4j.internal.merge.Files(st, LfsObjectAccess.local(repo.lfsObjectsDir()));
        int ours = bookmarkRev(repoDir, forward ? "ours" : "theirs", st);
        int theirs = bookmarkRev(repoDir, forward ? "theirs" : "ours", st);
        TreeMerge tm = new TreeMerge(f, TreeMergeVectorTest.options(repo, false));
        List<Integer> bases = MergeSettings.selectBases(st, repo.config(), ours, theirs);
        Plan plan = tm.merge(ours, theirs, bases);
        TreeSet<String> conf = new TreeSet<>();
        TreeSet<String> del = new TreeSet<>();
        for (MergeModel.Conflict c : plan.conflicts) {
            conf.add(c.path());
            if (c.kind() == Kind.DELETE) {
                del.add(c.path());
            }
        }
        if (hg.abort()) {
            return plan.conflicts.stream().anyMatch(c -> c.kind() == Kind.PATH) ? null : "hg 중단인데 path 충돌 없음 " + conf;
        }
        TreeMap<String, String> got = new TreeMap<>();
        TreeSet<String> contentConflicts = new TreeSet<>();
        for (MergeModel.Ent e : plan.ours.values()) {
            if (plan.changes.get(e.path()) == null) {
                got.put(e.path(), new String(tm.content(Res.entry(e, e.flag()), e.path()), StandardCharsets.ISO_8859_1));
            }
        }
        for (Map.Entry<String, Res> e : plan.changes.entrySet()) {
            Res r = e.getValue();
            if (r.type == Res.Type.CONFLICT && r.kind == Kind.CONTENT) {
                contentConflicts.add(e.getKey());
                got.put(e.getKey(), "");
            } else if (r.type == Res.Type.CONFLICT) {
                if (r.kept != null) {
                    got.put(e.getKey(), new String(tm.content(r.kept, e.getKey()), StandardCharsets.ISO_8859_1));
                }
            } else if (r.present()) {
                got.put(e.getKey(), new String(tm.content(r, e.getKey()), StandardCharsets.ISO_8859_1));
            }
        }
        TreeMap<String, String> want = new TreeMap<>(hg.files());
        for (String p : contentConflicts) {
            if (want.containsKey(p)) {
                want.put(p, "");
            }
        }
        List<String> diff = new ArrayList<>();
        if (!conf.equals(hg.unresolved())) {
            diff.add("충돌 " + conf + " hg " + hg.unresolved());
        }
        if (!del.equals(hg.del())) {
            diff.add("삭제 대 수정 " + del + " hg " + hg.del());
        }
        if (!got.equals(want)) {
            for (String k : new TreeSet<>(want.keySet())) {
                if (!java.util.Objects.equals(got.get(k), want.get(k))) {
                    diff.add("파일 " + k + (got.containsKey(k) ? " 다름 got " + show(got.get(k)) + " hg " + show(want.get(k)) : " 없음(hg 에 있음)"));
                }
            }
            for (String k : got.keySet()) {
                if (!want.containsKey(k)) {
                    diff.add("파일 " + k + " 남음(hg 에 없음)");
                }
            }
        }
        return diff.isEmpty() ? null : String.join("; ", diff);
    }

    private static String show(String t) {
        String v = t.replace("\n", "\\n");
        return v.length() <= 60 ? v : "…" + v.substring(v.length() - 60);
    }

    private static int bookmarkRev(Path repoDir, String name, RepoState st) throws Exception {
        for (String l : Files.readAllLines(repoDir.resolve(".hg/bookmarks"))) {
            String[] x = l.split(" ", 2);
            if (x[1].equals(name)) {
                return st.revlog().find(java.util.HexFormat.of().parseHex(x[0]));
            }
        }
        throw new IllegalStateException("책갈피 없음 " + name);
    }

    /** Runs one scene on a real hg and builds the observed values (the repository snapshot and the results of both directions). */
    private static Map<String, Object> runLive(Scene s) throws Exception {
        Path dir = SafeFiles.newTempDir("ct");
        try {
            runScript(dir, s);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("repo", HgRecording.snapshotRepo(dir.resolve("repo")));
            data.put("fwd", read(dir, "fwd").toData());
            data.put("rev", read(dir, "rev").toData());
            return data;
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /**
     * Random scenes mixing folder moves, file renames, copies, edits, removals and additions. The seeds are fixed, so the same scenes are produced every time.
     */
    private static List<Scene> randomFolderMoves(int count) {
        String[] ops = {
            "mv d e", "mv d e", "mv d d2/sub", "mv d/a x", "mv d/a d/z", "mv d/s/t d/t", "cp d/a d/a2", "cp d/b y", "mv d/s e2",
            "edit d/a", "edit d/b", "edit d/s/t", "add d/new", "add d/s/new", "rm d/c", "mv o d/o", "add d2/other", "add e/pre"};
        List<Scene> out = new ArrayList<>();
        for (int n = 0; n < count; n++) {
            java.util.Random r = new java.util.Random(4150L + n);
            StringBuilder sc = new StringBuilder("mkdir -p d/s; for f in d/a d/b d/c d/s/t o; do text > $f; sed -i \"s|line 3|$f|\" $f; done; c base\n");
            for (String side : new String[] {"left", "right"}) {
                if (side.equals("right")) {
                    sc.append("at 0\n");
                }
                int steps = 1 + r.nextInt(3);
                for (int i = 0; i < steps; i++) {
                    sc.append(opLine(ops[r.nextInt(ops.length)], side, side.equals("left") ? 1 : 9)).append('\n');
                }
                sc.append("echo ").append(side).append(" > mark-").append(side).append("; c ").append(side).append('\n');
            }
            sc.append("tag ours 1; tag theirs 2\n");
            out.add(new Scene("rand-" + n, sc.toString()));
        }
        return out;
    }

    /**
     * Random scenes on two heads that merged two bases into each other (criss-cross). They mix name chains (successive renames
     * over several changesets) and folder moves.
     */
    private static List<Scene> randomCrissCross(int count) {
        String[] ops = {"mv d e", "mv d/a x", "mv x x2", "mv x2 x3", "mv o o2", "mv o2 d/o3", "cp d/a d/a2", "edit d/a", "edit d/b", "edit x",
            "edit o", "add d/new", "rm d/c", "rm o", "mv d/b d/b2"};
        List<Scene> out = new ArrayList<>();
        for (int n = 0; n < count; n++) {
            java.util.Random r = new java.util.Random(5220L + n);
            StringBuilder sc = new StringBuilder("mkdir -p d; for f in d/a d/b d/c o; do text > $f; sed -i \"s|line 3|$f|\" $f; done; c base\n");
            String[] sides = {"P", "Q", "X", "Y"};
            for (int k = 0; k < 4; k++) {
                String side = sides[k];
                sc.append(switch (k) {
                    case 1 -> "at 0\n";
                    case 2 -> merge("P", "Q", "M1");
                    case 3 -> merge("Q", "P", "M2");
                    default -> "";
                });
                int steps = 1 + r.nextInt(k < 2 ? 2 : 3);
                for (int i = 0; i < steps; i++) {
                    sc.append(opLine(ops[r.nextInt(ops.length)], side, k % 2 == 0 ? 1 : 9)).append('\n');
                    sc.append("echo ").append(side).append(i).append(" > mark-").append(side).append("; c ").append(side).append('\n');
                }
                if (k < 2) {
                    sc.append("hg log -r . -T '{node}' > ../").append(side).append('\n');
                } else if (k == 2) {
                    sc.append("tag ours .\n");
                }
            }
            sc.append("tag theirs .\n");
            out.add(new Scene("cross-" + n, sc.toString()));
        }
        return out;
    }

    private static String merge(String from, String other, String name) {
        return "at $(cat ../" + from + "); hg merge -q --tool :local $(cat ../" + other
                + ") >/dev/null 2>&1 || true; hg resolve -q -m --all >/dev/null 2>&1 || true; c " + name + "\n";
    }

    private static String opLine(String spec, String side, int line) {
        String[] op = spec.split(" ");
        return switch (op[0]) {
            case "mv", "cp" -> "if [ -e " + op[1] + " ] && [ ! -e " + op[2] + " ]; then mkdir -p $(dirname " + op[2] + "); hg " + op[0]
                    + " -q " + op[1] + " " + op[2] + "; fi";
            case "edit" -> "if [ -e " + op[1] + " ]; then sed -i 's/line " + line + "$/" + side + "/' " + op[1] + "; fi";
            case "rm" -> "if [ -e " + op[1] + " ]; then hg rm -q -f " + op[1] + "; fi";
            default -> "mkdir -p $(dirname " + op[1] + "); [ -e " + op[1] + " ] || echo " + side + " > " + op[1] + "; hg add -q " + op[1];
        };
    }

    @Test
    void 무작위_criss_cross_장면이_실제_hg_와_같다() throws Exception {
        // cross-26: [hg defect, not followed] depending on the merge direction the edit of a renamed source disappears (S13 R-21b)
        check("copytrack-crisscross", randomCrissCross(Integer.getInteger("copytrack.cross", 120)).stream()
                .filter(s -> !s.name().equals("cross-26")).toList());
    }

    /**
     * Scenes where the new folder name sorts before (c) or after (e) the old folder, and the new path exists or not on the other
     * side (one base and two bases). This side writes {@code XX} and the side that moved the folder writes {@code OO}.
     */
    private static List<Scene> folderOverlaps() {
        List<Scene> all = new ArrayList<>();
        for (String folder : new String[] {"c", "e"}) {
            for (String other : new String[] {"echo n > n", "mkdir -p NEW; echo xe > NEW/a", "mkdir -p NEW; text > NEW/a",
                "hg cp d/a d/a2", "mkdir -p NEW; hg mv o d/o3"}) {
                for (boolean criss : new boolean[] {false, true}) {
                    String x = "ed 1 d/a XX; " + other.replace("NEW", folder) + "; c X; tag ours .\n";
                    String y = "mkdir -p " + folder + "; hg mv d/b " + folder + "/b; cp d/a " + folder
                            + "/a; hg rm d/a; ed 9 o OO; c Y; tag theirs .\n";
                    String sc = "ed() { sed -i \"s/line $1\\$/$3/\" \"$2\"; }\nmkdir -p d; text > d/a; text > d/b; text > o; c base\n" + (criss
                            ? "ed 1 d/b Pb; c P\nat 0; ed 9 d/b Qb; c Q\n" + mergeBoth() + "at m1; " + x + "at m2; " + y
                            : x + "at 0; " + y);
                    all.add(new Scene("folder-" + folder + "-" + all.size() + (criss ? "-criss" : "-single"), sc));
                }
            }
        }
        return all;
    }

    /**
     * [hg defect, not followed] scenes where hg drops one side's edit without a conflict, or where the result flips with the order of the new folder names (S13 R-24a, R-21b).
     */
    private static final java.util.Set<String> HG_LOSES_EDITS = java.util.Set.of("folder-c-1-criss", "folder-c-2-single", "folder-c-3-criss",
            "folder-c-7-criss", "folder-c-8-single", "folder-c-9-criss", "folder-e-11-criss", "folder-e-12-single",
            "folder-e-13-criss", "folder-e-17-criss", "folder-e-18-single", "folder-e-19-criss");

    @Test
    void 폴더_이동과_복사가_겹치는_병합이_실제_hg_와_같다() throws Exception {
        List<Scene> random = randomCrissCross(472);
        List<Scene> all = new ArrayList<>();
        for (int n : new int[] {124, 131, 252, 377, 417, 471}) {
            all.add(random.get(n));
        }
        folderOverlaps().stream().filter(s -> !HG_LOSES_EDITS.contains(s.name())).forEach(all::add);
        check("copytrack-foldermove", all);
    }

    /**
     * S13 R-24a addendum: with two bases, when this side's folder move already holds through name following, the other side's old
     * file is reported as "taken from theirs" by the other base, not as "left deleted", even if one base has it unchanged.
     */
    @Test
    void 이름을_따라간_폴더_이동은_저쪽의_되돌린_글을_지우지_않는다() throws Exception {
        List<Scene> all = new ArrayList<>();
        // change the text (KEY) to shuffle the changeset node order of the two bases
        for (int key = 1; key <= 5; key++) {
            for (String more : new String[] {"", "text > d/q; "}) {
                all.add(new Scene("cross-follow-" + key + (more.isEmpty() ? "" : "-two"), "mkdir d; text > d/c; " + more + "c base\n"
                        + "up9 EDIT d/c; echo KEY" + key + " > k; c L\nat 0; hg mv -q d e; c R\n" + mergeBoth()
                        + "at m1; hg mv -q e f; c x; tag ours .\ntag theirs m2\n"));
            }
        }
        check("copytrack-crossfolder", all);
    }

    /**
     * Shapes where whether hg reports a conflict depends on the changeset node order of the two bases. The server gives the same
     * result regardless of the order and the other side's text does not disappear (the criss-cross line after S13 R-24a).
     */
    @Test
    void hg_의_충돌이_기준_node_순서에_달린_모양은_늘_같은_결과다() throws Exception {
        record Shaped(String name, String base, String left, String right, String ours, String theirs, String conflicts, String files) {}
        List<Shaped> shapes = List.of(
                // 66: one base lacks l, and this side recreates l with the same text as the other base
                new Shaped("re-added", "echo t > l; echo t > g", "hg rm -q l", "echo zKEY > z", "hg mv -q g l; c x", "echo y > y; c y",
                        "[]", "[k, l, y, z]"),
                // 89: one base follows d/c to e, while in the other base the other side's d/c text is unchanged (the text is in e)
                new Shaped("reverted-source", "mkdir d; echo t > d/c", "echo u > d/c", "echo zKEY > e",
                        "hg rm -q e; c t; hg mv -q d/c e; c x", "hg rm -q e; echo v > d/c; c v; echo t > d/c; c y", "[](|[e])", "[e, k]"),
                // 49: one base deletes, the other base has a delete-vs-modify; always surfaced as a conflict
                new Shaped("moved-away", "echo g > l", "echo E > e", "echo t > l; echo zKEY > z", "hg rm -q e; c x",
                        "hg rm -q e; c t; hg mv -q l e; c y", "[e, l]", "[e, k, l, z]"));
        HgRecording rec = HgRecording.open("copytrack-nodeorder", hgBin());
        assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        List<String> bad = new ArrayList<>();
        for (Shaped sh : shapes) {
            java.util.Set<String> hgAnswers = new java.util.HashSet<>();
            for (int key = 1; key <= 9; key++) {
                Scene s = new Scene(sh.name() + "-" + key, sh.base() + "; c base\n" + sh.left() + "; echo KEY" + key + " > k; c L\nat 0; "
                        + sh.right().replace("KEY", String.valueOf(key)) + "; c R\n" + mergeBoth() + "at m1; " + sh.ours() + "; tag ours .\nat m2; " + sh.theirs()
                        + "; tag theirs .\n");
                Map<String, Object> data = rec.obtain(s.name(), fullScript(s), () -> runLive(s));
                Path dir = SafeFiles.newTempDir("ct");
                try {
                    HgRecording.restoreRepo(Json.map(data.get("repo")), dir.resolve("repo"));
                    hgAnswers.add(Outcome.fromData(Json.map(data.get("fwd"))).unresolved().toString());
                    String got = shapeOf(dir.resolve("repo"));
                    // the "(|..)" in conflicts is whether the new name e conflicts; like hg, it follows the base with the smaller node
                    int end = got.indexOf(']') + 1;
                    if (!got.substring(0, end).matches(java.util.regex.Pattern.quote(sh.conflicts().replace("(|[e])", ""))
                            + (sh.conflicts().contains("(|") ? "|\\[e\\]" : "")) || !got.substring(end + 1).equals(sh.files())) {
                        bad.add(s.name() + ": " + got);
                    }
                } finally {
                    SafeFiles.deleteTree(dir);
                }
            }
            assertThat(hgAnswers).as("두 node 순서에서 hg 의 답이 갈린다: " + sh.name()).hasSizeGreaterThan(1);
        }
        rec.flush(true);
        assertThat(bad).isEmpty();
        assertThat(rec.mismatches()).as("녹화와 실제 hg 가 다른 장면").isEmpty();
    }

    /** The "conflict paths and result files" of the computation that merges theirs into ours. */
    private static String shapeOf(Path repoDir) throws Exception {
        OpenRepo repo = OpenRepo.open(repoDir, HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
        RepoState st = RepoState.of(repo);
        io.github.search5.hg4j.internal.merge.Files f = new io.github.search5.hg4j.internal.merge.Files(st, LfsObjectAccess.local(repo.lfsObjectsDir()));
        int ours = bookmarkRev(repoDir, "ours", st);
        int theirs = bookmarkRev(repoDir, "theirs", st);
        Plan plan = new TreeMerge(f, TreeMergeVectorTest.options(repo, false)).merge(ours, theirs,
                MergeSettings.selectBases(st, repo.config(), ours, theirs));
        TreeSet<String> conflicts = new TreeSet<>();
        plan.conflicts.forEach(c -> conflicts.add(c.path()));
        TreeSet<String> files = new TreeSet<>(plan.ours.keySet());
        plan.changes.forEach((path, res) -> {
            if (res.present() || res.type == Res.Type.CONFLICT) {
                files.add(path);
            } else {
                files.remove(path);
            }
        });
        return conflicts + " " + files;
    }

    @Test
    void 폴더_이동이_겹쳐도_고친_글은_사라지지_않는다() throws Exception {
        HgRecording rec = HgRecording.open("copytrack-foldermove-edits", hgBin());
        assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        List<String> lost = new ArrayList<>();
        for (Scene s : folderOverlaps()) {
            Map<String, Object> data = rec.obtain(s.name(), fullScript(s), () -> runLive(s));
            Path dir = SafeFiles.newTempDir("ct");
            try {
                HgRecording.restoreRepo(Json.map(data.get("repo")), dir.resolve("repo"));
                for (boolean fwd : new boolean[] {true, false}) {
                    String texts = resultTexts(dir.resolve("repo"), fwd);
                    for (String mark : new String[] {"XX", "OO"}) {
                        if (!texts.contains(mark)) {
                            lost.add(s.name() + (fwd ? " ours→theirs " : " theirs→ours ") + mark);
                        }
                    }
                }
            } finally {
                SafeFiles.deleteTree(dir);
            }
        }
        rec.flush(true);
        assertThat(lost).as("결과 파일과 충돌 어디에도 없는 수정").isEmpty();
    }

    /**
     * A rename where {@code b} exists on both sides. {@code lostFwd} and {@code lostRev} are the paths that hg drops without a
     * conflict and the server keeps as a {@code delete} conflict (null when the server agrees with hg). ours is the side that moved
     * {@code a}; theirs is the side that wrote RIGHT into {@code a}.
     */
    private record Kept(Scene scene, String lostFwd, String lostRev, List<String> marks) {}

    private static Kept kept(String name, String ours, String theirs, String lostFwd, String lostRev, String... marks) {
        String sc = "text > a; text > z; sed -i 's/line 3/Z/' z; mkdir -p d; text > d/p; echo q > d/q; c base\n" + ours + "; c X; tag ours .\nat 0; "
                + theirs + "; c Y; tag theirs .\n";
        return new Kept(new Scene(name, sc), lostFwd, lostRev, List.of(marks));
    }

    private static List<Kept> keptEdits() {
        List<Kept> out = new ArrayList<>();
        String edit = "up9 RIGHT a; ";
        out.add(kept("b-new", "hg mv a b", edit + "echo other > b", "a", null, "RIGHT"));
        out.add(kept("b-base-text", "hg mv a b", edit + "text > b", "a", null, "RIGHT"));
        out.add(kept("b-edited-text", "hg mv a b", edit + "cp a b", null, null, "RIGHT"));
        out.add(kept("b-copy-of-z", "hg mv a b", edit + "hg cp z b", "a", null, "RIGHT"));
        out.add(kept("b-move-of-z", "hg mv a b; up9 LEFT z", edit + "hg mv z b", "a", "z", "RIGHT", "LEFT"));
        out.add(kept("b-both-edited", "hg mv a b; up9 LEFT b", edit + "text > b; echo more >> b", "a", null, "RIGHT", "LEFT"));
        out.add(kept("b-two-names", "hg cp a c; hg mv a b", edit + "echo other > b", null, null, "RIGHT"));
        out.add(kept("b-copy-not-move", "hg cp a b", edit + "echo other > b", null, null, "RIGHT"));
        out.add(kept("folder-new", "hg mv d e", "up9 RIGHT d/p; mkdir -p e; echo other > e/p", "d/p", null, "RIGHT"));
        out.add(kept("folder-base-text", "hg mv d e", "up9 RIGHT d/p; mkdir -p e; text > e/p", "d/p", null, "RIGHT"));
        out.add(kept("recreated", "hg mv a b", "hg rm a; c rm; echo RIGHT > a; echo other > b", null, null, "RIGHT"));
        out.add(kept("flag-only", "hg mv a b", "chmod +x a; echo other > b", "a", null));
        out.add(kept("flag-only-copy", "hg mv a b", "hg cp a b; chmod +x a", "a", null));
        out.add(kept("flag-only-folder", "hg mv d e", "chmod +x d/p; mkdir -p e; echo other > e/p", "d/p", null));
        String sc = "text > a; echo k > k; echo m > m; c base\necho p >> k; c P\nat 0; echo q >> m; c Q\n" + mergeBoth()
                + "at m1; hg mv a b; c X; tag ours .\nat m2; up9 RIGHT a; echo other > b; c Y; tag theirs .\n";
        out.add(new Kept(new Scene("criss", sc), "a", null, List.of("RIGHT")));
        return out;
    }

    @Test
    void 이름_바꿈에서_b_가_양쪽에_있어도_고친_글은_사라지지_않는다() throws Exception {
        HgRecording rec = HgRecording.open("copytrack-kept-edits", hgBin());
        assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        List<String> bad = new ArrayList<>();
        for (Kept k : keptEdits()) {
            Scene s = k.scene();
            Map<String, Object> data = rec.obtain(s.name(), fullScript(s), () -> runLive(s));
            Path dir = SafeFiles.newTempDir("ct");
            try {
                HgRecording.restoreRepo(Json.map(data.get("repo")), dir.resolve("repo"));
                for (boolean fwd : new boolean[] {true, false}) {
                    String where = s.name() + (fwd ? " ours→theirs " : " theirs→ours ");
                    Outcome hg = Outcome.fromData(Json.map(data.get(fwd ? "fwd" : "rev")));
                    String lost = fwd ? k.lostFwd() : k.lostRev();
                    if (lost != null) {
                        assertThat(hg.files()).as("hg 가 버리는 장면이어야 한다: " + where).doesNotContainKey("./" + lost).doesNotContainKey(lost);
                        String text = textOf(dir.resolve("repo"), fwd ? "theirs" : "ours", lost);
                        hg.files().put(lost, text);
                        hg.unresolved().add(lost);
                        hg.del().add(lost);
                    }
                    String err = compare(dir.resolve("repo"), fwd, hg);
                    if (err != null) {
                        bad.add(where + err);
                    }
                    if (s.name().startsWith("flag-only") && lost != null) {
                        // the executable flag changed by theirs must be on the kept entry
                        assertThat(flagOf(dir.resolve("repo"), fwd, lost)).as(where).isEqualTo("x");
                    }
                    for (String mark : k.marks()) {
                        if (!resultTexts(dir.resolve("repo"), fwd).contains(mark)) {
                            bad.add(where + "병합에서 사라진 수정 " + mark);
                        }
                        if (!s.name().equals("criss") && !graftTexts(dir.resolve("repo"), fwd).contains(mark)) {
                            bad.add(where + "graft 에서 사라진 수정 " + mark);
                        }
                    }
                }
            } finally {
                SafeFiles.deleteTree(dir);
            }
        }
        rec.flush(true);
        assertThat(bad).isEmpty();
        assertThat(rec.mismatches()).as("녹화와 실제 hg 가 다른 장면").isEmpty();
    }

    private static String flagOf(Path repoDir, boolean forward, String path) throws Exception {
        OpenRepo repo = OpenRepo.open(repoDir, HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
        RepoState st = RepoState.of(repo);
        TreeMerge tm = new TreeMerge(new io.github.search5.hg4j.internal.merge.Files(st, LfsObjectAccess.local(repo.lfsObjectsDir())),
                TreeMergeVectorTest.options(repo, false));
        int ours = bookmarkRev(repoDir, forward ? "ours" : "theirs", st);
        int theirs = bookmarkRev(repoDir, forward ? "theirs" : "ours", st);
        Res r = tm.merge(ours, theirs, MergeSettings.selectBases(st, repo.config(), ours, theirs)).changes.get(path);
        return r == null || r.kept == null ? null : r.kept.flag;
    }

    private static String textOf(Path repoDir, String bookmark, String path) throws Exception {
        OpenRepo repo = OpenRepo.open(repoDir, HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
        RepoState st = RepoState.of(repo);
        io.github.search5.hg4j.internal.merge.Files f = new io.github.search5.hg4j.internal.merge.Files(st, LfsObjectAccess.local(repo.lfsObjectsDir()));
        return new String(f.read(f.manifest(bookmarkRev(repoDir, bookmark, st)).get(path)), StandardCharsets.ISO_8859_1);
    }

    /** The file texts of a computation that grafts the other head onto this head (the base is the first of the lowest common ancestors of the two heads). */
    private static String graftTexts(Path repoDir, boolean forward) throws Exception {
        OpenRepo repo = OpenRepo.open(repoDir, HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
        RepoState st = RepoState.of(repo);
        io.github.search5.hg4j.internal.merge.Files f = new io.github.search5.hg4j.internal.merge.Files(st, LfsObjectAccess.local(repo.lfsObjectsDir()));
        TreeMerge tm = new TreeMerge(f, TreeMergeVectorTest.options(repo, false));
        int dest = bookmarkRev(repoDir, forward ? "ours" : "theirs", st);
        int src = bookmarkRev(repoDir, forward ? "theirs" : "ours", st);
        // the recreated scene has two commits, so the fork point rather than the first parent must be the base for the edit to belong to the original
        int base = TreeMerge.lowestCommonAncestors(st.revlog(), dest, src).get(0);
        Plan plan = tm.merge(f.manifest(dest), f.manifest(src), List.of(base), dest, src);
        return texts(tm, plan);
    }

    /** All file texts of a merge result (unchanged, changed, and those kept in conflicts). */
    private static String resultTexts(Path repoDir, boolean forward) throws Exception {
        OpenRepo repo = OpenRepo.open(repoDir, HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
        RepoState st = RepoState.of(repo);
        TreeMerge tm = new TreeMerge(new io.github.search5.hg4j.internal.merge.Files(st, LfsObjectAccess.local(repo.lfsObjectsDir())),
                TreeMergeVectorTest.options(repo, false));
        int ours = bookmarkRev(repoDir, forward ? "ours" : "theirs", st);
        int theirs = bookmarkRev(repoDir, forward ? "theirs" : "ours", st);
        return texts(tm, tm.merge(ours, theirs, MergeSettings.selectBases(st, repo.config(), ours, theirs)));
    }

    private static String texts(TreeMerge tm, Plan plan) throws Exception {
        StringBuilder all = new StringBuilder();
        for (MergeModel.Ent e : plan.ours.values()) {
            if (plan.changes.get(e.path()) == null) {
                all.append(new String(tm.content(Res.entry(e, e.flag()), e.path()), StandardCharsets.ISO_8859_1));
            }
        }
        for (Map.Entry<String, Res> e : plan.changes.entrySet()) {
            all.append(new String(tm.content(e.getValue(), e.getKey()), StandardCharsets.ISO_8859_1));
        }
        return all.toString();
    }

    /** Merges the two heads P(1) and Q(2) into each other and puts the bookmarks m1 and m2. */
    private static String mergeBoth() {
        StringBuilder s = new StringBuilder();
        for (String[] m : new String[][] {{"1", "2", "m1"}, {"2", "1", "m2"}}) {
            s.append("at ").append(m[0]).append("; hg merge -q --tool :local ").append(m[1])
                    .append(" >/dev/null 2>&1 || true; hg resolve -q -m --all >/dev/null 2>&1 || true; c ").append(m[2])
                    .append("; hg bookmark -r . ").append(m[2]).append('\n');
        }
        return s.toString();
    }

    @Test
    void 무작위_폴더_이동_장면이_실제_hg_와_같다() throws Exception {
        check("copytrack-random", randomFolderMoves(Integer.getInteger("copytrack.random", 120)));
    }

    @Test
    void 실제_hg_와_같은_복사_추적_결과() throws Exception {
        List<Scene> all = new ArrayList<>(SCENES);
        all.addAll(crissCross());
        check("copytrack-differential", all);
    }

    private static void check(String recording, List<Scene> all) throws Exception {
        HgRecording rec = HgRecording.open(recording, hgBin());
        assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        List<String> bad = new ArrayList<>();
        String only = System.getenv("COPYTRACK_ONLY");
        for (Scene s : all) {
            if (only != null && !s.name().contains(only)) {
                continue;
            }
            Map<String, Object> data = rec.obtain(s.name(), fullScript(s), () -> runLive(s));
            Path dir = SafeFiles.newTempDir("ct");
            try {
                HgRecording.restoreRepo(Json.map(data.get("repo")), dir.resolve("repo"));
                for (boolean fwd : new boolean[] {true, false}) {
                    String err;
                    try {
                        err = compare(dir.resolve("repo"), fwd, Outcome.fromData(Json.map(data.get(fwd ? "fwd" : "rev"))));
                    } catch (Exception e) {
                        err = "예외 " + e;
                    }
                    if (err != null) {
                        bad.add(s.name() + (fwd ? " ours→theirs" : " theirs→ours") + ": " + err);
                    }
                }
            } finally {
                SafeFiles.deleteTree(dir);
            }
        }
        rec.flush(only == null);
        System.out.println(rec.summary());
        rec.notices().forEach(System.out::println);
        assertThat(bad).as("실제 hg 와 다른 장면").isEmpty();
        assertThat(rec.mismatches()).as("녹화와 실제 hg 가 다른 장면").isEmpty();
    }
}
