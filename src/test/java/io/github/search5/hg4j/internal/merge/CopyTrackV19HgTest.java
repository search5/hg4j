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
 * V19: compares the remaining edge cases of copy tracking and flags (executable bit, symlink) with the result of a real hg
 * (black box) on the same input: three or more bases (three lowest common ancestors), criss-cross with folder moves, the
 * flag of a symlink, the priority among overlapping conflict kinds, and grafts with more than one fork point.
 * Each script ends by calling {@code tag ours N} and {@code tag theirs M}. Merge scenes look at both directions; graft scenes
 * look at one direction ({@code hg graft --no-commit}) with ours as the destination and theirs as the source. The environment
 * variable {@code COPYTRACK_HG} selects another hg (the Rust version), and {@code V19_ONLY} runs only the scenes whose name contains the given text.
 * The result covers conflict paths, delete-vs-modify, the file kind (normal, executable, symlink) and content, and the copy records.
 *
 * <p>Reference recording: normally real hg is not invoked; the recordings in {@code src/test/resources/hg-recordings/copytrack-v19-*.jsonl.xz}
 * (a snapshot of the repository hg built and the results of both directions) are replayed and compared with the same code
 * ({@link #compare}). The key is made of the scene name, the script hash and the hg version text; only scenes without a
 * recording or with a changed script run on real hg. {@code HG4J_HG_LIVE=1} runs every scene on real hg and records again
 * (for the Rust version together with {@code COPYTRACK_HG}), and {@code HG4J_HG_CHECK=1} verifies that the recordings equal real hg.
 * See {@link HgRecording}.
 */
@Tag("slow")
@org.junit.jupiter.api.Order(1) // about 45 minutes: the biggest class starts first so that slowTest finishes evenly
class CopyTrackV19HgTest {
    private static final String PRELUDE = """
            export HGRCPATH= HGUSER=t LC_ALL=C.UTF-8
            hg() { (ulimit -v 4000000; command "$HGBIN" "$@"); }
            text() { for i in 0 1 2 3 4 5 6 7 8 9 10 11; do echo "line $i"; done; }
            c() { hg commit -A -m "$1" -d "0 0" >/dev/null; }
            at() { hg up -q -C "$1"; }
            up9() { sed -i "s/line 9/$1/" "$2"; }
            up1() { sed -i "s/line 1$/$1/" "$2"; }
            tag() { hg bookmark -f -r "$2" "$1"; }
            mrg() { hg merge -q "$1" >/dev/null 2>&1 || true; hg resolve -a -q --tool :local >/dev/null 2>&1 || true; find . -name '*.orig' -not -path './.hg/*' -delete; c "$2"; }
            hg init .
            """;

    record Scene(String name, boolean graft, String script) {}

    private static String hgBin() {
        String v = System.getenv("COPYTRACK_HG");
        return v == null ? "/usr/bin/hg" : v;
    }

    private static final Pattern DEL = Pattern.compile("file '([^']+)' was deleted in");

    /** The result hg produced in one direction. */
    record Outcome(boolean abort, TreeSet<String> unresolved, TreeSet<String> del, TreeMap<String, String> files, TreeMap<String, String> copies,
            String abortOut) {
        /** The shape stored in recordings (JSON values only). Replay and live runs both go through this shape into the same comparison code. */
        Map<String, Object> toData() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("abort", abort);
            m.put("unresolved", new ArrayList<>(unresolved));
            m.put("del", new ArrayList<>(del));
            m.put("files", new TreeMap<String, Object>(files));
            m.put("copies", new TreeMap<String, Object>(copies));
            if (abortOut != null) {
                m.put("out", abortOut);
            }
            return m;
        }

        static Outcome fromData(Map<String, Object> m) {
            TreeMap<String, String> files = new TreeMap<>();
            Json.map(m.get("files")).forEach((k, v) -> files.put(k, Json.str(v)));
            TreeMap<String, String> copies = new TreeMap<>();
            Json.map(m.get("copies")).forEach((k, v) -> copies.put(k, Json.str(v)));
            TreeSet<String> unresolved = new TreeSet<>();
            Json.list(m.get("unresolved")).forEach(v -> unresolved.add(Json.str(v)));
            TreeSet<String> del = new TreeSet<>();
            Json.list(m.get("del")).forEach(v -> del.add(Json.str(v)));
            return new Outcome((Boolean) m.get("abort"), unresolved, del, files, copies, (String) m.get("out"));
        }
    }

    // ------------------------------------------------------------------ scenes

    private static List<Scene> threeBases() {
        String[][] ops = {
            {"none", ":"},
            {"e1", "up1 E1 a"},
            {"mv", "hg mv a b"},
            {"cp", "hg cp a b"},
            {"rm", "hg rm a"},
            {"x", "chmod +x a"},
            {"mvx", "hg mv a b; chmod +x b"}};
        String[][] combos = {
            {"mv", "mv", "mv"}, {"mv", "mv", "e1"}, {"mv", "e1", "mv"}, {"e1", "mv", "mv"}, {"mv", "cp", "rm"}, {"cp", "mv", "rm"}, {"rm", "mv", "cp"},
            {"mv", "mv", "none"}, {"mv", "none", "none"}, {"none", "none", "mv"}, {"cp", "cp", "e1"}, {"x", "none", "e1"}, {"x", "x", "none"}, {"none", "x", "x"},
            {"x", "none", "none"}, {"mvx", "mv", "none"}, {"mv", "mv", "rm"}, {"rm", "rm", "mv"}, {"e1", "e1", "e1"}, {"cp", "mv", "e1"}};
        String[][] ends = {
            {"edit-a", "up9 OURS a", "echo t > kt"},
            {"mv-a", "hg mv a z", "up9 THEIRS a"},
            {"edit-b", "if [ -e b ]; then up9 OURS b; fi", "up9 THEIRS a"}};
        List<Scene> out = new ArrayList<>();
        for (String[] cb : combos) {
            for (String[] en : ends) {
                StringBuilder sb = new StringBuilder();
                sb.append("text > a; echo k > k; c r\n");
                String[] names = {"A", "B", "C"};
                for (int i = 0; i < 3; i++) {
                    String op = ":";
                    for (String[] o : ops) {
                        if (o[0].equals(cb[i])) {
                            op = o[1];
                        }
                    }
                    sb.append("at 0; ").append(op).append("; echo ").append(names[i]).append(" > k").append(names[i]).append("; c ").append(names[i]).append("\n");
                }
                // 1=A 2=B 3=C 4=X(A+B) 5=Y(B+C) 6=O0(X+C) 7=T0(Y+A): the lowest common ancestors of the two heads are the three bases A, B and C
                sb.append("at 1; mrg 2 X\n");
                sb.append("at 2; mrg 3 Y\n");
                sb.append("at 4; mrg 3 O0\n");
                sb.append("at 5; mrg 1 T0\n");
                sb.append("at 6; ").append(guard(en[1])).append("; echo o > ko; c O\n");
                sb.append("at 7; ").append(guard(en[2])).append("; echo p > kp; c T\n");
                sb.append("tag ours 8; tag theirs 9\n");
                out.add(new Scene("tb-" + String.join("-", cb) + "-" + en[0], false, sb.toString()));
            }
        }
        return out;
    }

    private static List<Scene> folderCriss() {
        String[][] shapes = {
            {"same", "echo p > kp; c P; at 0; echo q > kq; c Q"},
            {"differ", "up1 P1 d/a; c P; at 0; sed -i 's/line 6$/Q6/' d/a; c Q"},
            {"p-moved", "hg mv d e; c P; at 0; echo q > kq; c Q"},
            {"p-moved-q-edit", "hg mv d e; c P; at 0; up9 QQ d/a; c Q"},
            {"q-deleted", "echo p > kp; c P; at 0; hg rm d/a; c Q"},
            {"p-copy", "hg cp d e; c P; at 0; echo q > kq; c Q"},
            {"p-moved-q-moved-other", "hg mv d e; c P; at 0; hg mv d f; c Q"},
            {"p-moved-q-newfile", "hg mv d e; c P; at 0; echo n > d/new; c Q"}};
        String[][] ends = {
            {"mv-folder", "hg mv d g; up9 XB g/a; echo x1 > kx", "up9 YT d/a; echo y1 > ky"},
            {"mv-folder-new", "hg mv d g; echo x1 > kx", "echo n2 > d/new2; echo y1 > ky"},
            {"mv-file", "mkdir -p h; hg mv d/a h/a; echo x1 > kx", "up9 YT d/a; echo y1 > ky"}};
        List<Scene> out = new ArrayList<>();
        for (String[] sh : shapes) {
            for (String[] en : ends) {
                String body = "mkdir d; text > d/a; text > d/b; echo k > k; echo m > m; c r\n"
                        + "at 0; " + sh[1] + "\n"
                        + "at 1; mrg 2 X0\n"
                        + "at 2; mrg 1 Y0\n"
                        + "at 3; " + guard(en[1]) + "; c X\n"
                        + "at 4; " + guard(en[2]) + "; c Y\n"
                        + "tag ours 5; tag theirs 6\n";
                out.add(new Scene("fc-" + sh[0] + "-" + en[0], false, body));
            }
        }
        return out;
    }

    /** Keeps the scene from breaking when a script command fails (for example the old path is already gone). */
    private static String guard(String cmds) {
        return "{ " + cmds + "; } 2>/dev/null || true";
    }

    private static List<Scene> singleBaseFlags() {
        List<Scene> out = new ArrayList<>();
        String[] fl = {"-", "x", "l"};
        for (String b : fl) {
            for (String o : fl) {
                for (String t : fl) {
                    for (int oc = 0; oc < 2; oc++) {
                        for (int tc = 0; tc < 2; tc++) {
                            String body = "echo z > z; " + setf(b, 0) + "; c base\n"
                                    + "at 0; " + setf(o, oc == 1 ? 1 : 0) + "; echo l > kl; c left\n"
                                    + "at 0; " + setf(t, tc == 1 ? 2 : 0) + "; echo r > kr; c right\n"
                                    + "tag ours 1; tag theirs 2\n";
                            out.add(new Scene("fl1-" + b + o + t + "-" + oc + tc, false, body));
                        }
                    }
                }
            }
        }
        return out;
    }

    /** One shell line that creates the file f with the flag {@code flag} and the content {@code ver}. */
    private static String setf(String flag, int ver) {
        return switch (flag) {
            case "l" -> "rm -f f; ln -s t" + ver + " f";
            case "x" -> "rm -f f; text > f; sed -i 's/line 3/V" + ver + "/' f; chmod +x f";
            default -> "rm -f f; text > f; sed -i 's/line 3/V" + ver + "/' f";
        };
    }

    private static List<Scene> crissFlags() {
        List<Scene> out = new ArrayList<>();
        String[] fl = {"-", "x", "l"};
        for (String p : fl) {
            for (String q : fl) {
                for (String o : fl) {
                    for (String t : fl) {
                        if (p.equals("l") || q.equals("l") || o.equals("l") || t.equals("l")) {
                            String body = "echo z > z; " + setf("-", 0) + "; c r\n"
                                    + "at 0; " + setf(p, 3) + "; c P\n"
                                    + "at 0; " + setf(q, 4) + "; c Q\n"
                                    + "at 1; mrg 2 X0\n"
                                    + "at 2; mrg 1 Y0\n"
                                    + "at 3; " + setf(o, 1) + "; c X\n"
                                    + "at 4; " + setf(t, 2) + "; c Y\n"
                                    + "tag ours 5; tag theirs 6\n";
                            out.add(new Scene("flc-" + p + q + o + t, false, body));
                        }
                    }
                }
            }
        }
        return out;
    }

    /** The kinds fixed by specification O-14 (path=kind). hg does not name the kind, so the conflict paths are compared with hg and the kinds with the specification. */
    private static final Map<String, String> EXPECT_KINDS = Map.ofEntries(
            Map.entry("kind-del-vs-bin", "f=DELETE"), Map.entry("kind-del-vs-bin-rev", "f=DELETE"), Map.entry("kind-del-vs-sym", "f=DELETE"),
            Map.entry("kind-sym-vs-nul", "f=SYMLINK"), Map.entry("kind-nul-vs-sym", "f=SYMLINK"), Map.entry("kind-sym-vs-text", "f=SYMLINK"),
            Map.entry("kind-base-nul-text-edits", "f=BINARY"), Map.entry("kind-sym-vs-sym", "f=SYMLINK"), Map.entry("kind-base-sym-text-text", "f=CONTENT"),
            Map.entry("kind-base-sym-text-nul", "f=BINARY"), Map.entry("kind-add-add-sym-text", "f=SYMLINK"), Map.entry("kind-add-add-nul-text", "f=BINARY"),
            Map.entry("kind-add-add-nul-nul", "f=BINARY"), Map.entry("kind-mv-vs-edit-bin", "g=BINARY"), Map.entry("kind-mv-vs-sym", "g=SYMLINK"),
            Map.entry("kind-many", "b1=BINARY,c1=CONTENT,d1=DELETE,d2=DELETE,s1=SYMLINK"));

    private static List<Scene> kindPriority() {
        String bin = "printf 'a\\0b\\n' > f";
        String[][] c = {
            {"del-vs-bin", "text > f; c base\nat 0; " + bin + "; c left\nat 0; hg rm f; c right"},
            {"del-vs-bin-rev", "text > f; c base\nat 0; hg rm f; c left\nat 0; " + bin + "; c right"},
            {"del-vs-sym", "text > f; c base\nat 0; rm f; ln -s t1 f; c left\nat 0; hg rm f; c right"},
            {"sym-vs-nul", "text > f; c base\nat 0; rm f; ln -s t1 f; c left\nat 0; " + bin + "; c right"},
            {"nul-vs-sym", "text > f; c base\nat 0; " + bin + "; c left\nat 0; rm f; ln -s t1 f; c right"},
            {"sym-vs-text", "text > f; c base\nat 0; rm f; ln -s t1 f; c left\nat 0; up9 R f; c right"},
            {"base-nul-text-edits", "printf 'a\\0b\\n' > f; c base\nat 0; text > f; c left\nat 0; text > f; up9 R f; c right"},
            {"sym-vs-sym", "ln -s t0 f; c base\nat 0; rm f; ln -s t1 f; c left\nat 0; rm f; ln -s t2 f; c right"},
            {"base-sym-text-text", "ln -s t0 f; c base\nat 0; rm f; text > f; c left\nat 0; rm f; text > f; up9 R f; c right"},
            {"base-sym-text-nul", "ln -s t0 f; c base\nat 0; rm f; text > f; c left\nat 0; rm f; " + bin + "; c right"},
            {"add-add-sym-text", "echo z > z; c base\nat 0; ln -s t1 f; c left\nat 0; text > f; c right"},
            {"add-add-nul-text", "echo z > z; c base\nat 0; " + bin + "; c left\nat 0; text > f; c right"},
            {"add-add-nul-nul", "echo z > z; c base\nat 0; " + bin + "; c left\nat 0; printf 'a\\0c\\n' > f; c right"},
            {"file-vs-dir", "echo z > z; c base\nat 0; echo f > p; c left\nat 0; mkdir p; echo g > p/x; c right"},
            {"mv-vs-edit-bin", "text > f; c base\nat 0; hg mv f g; c left\nat 0; " + bin + "; c right"},
            {"mv-vs-sym", "text > f; c base\nat 0; hg mv f g; c left\nat 0; rm f; ln -s t1 f; c right"}};
        List<Scene> out = new ArrayList<>();
        for (String[] s : c) {
            out.add(new Scene("kind-" + s[0], false, s[1] + "\ntag ours 1; tag theirs 2\n"));
        }
        out.add(new Scene("kind-many", false,
                "for n in d1 d2 s1 b1 c1 y1; do text > $n; done; c base\n"
                        + "at 0; hg rm d1; printf 'a\\0b\\n' > d2; rm s1; ln -s t1 s1; printf 'x\\0\\n' > b1; up9 L c1; hg mv y1 y2; c left\n"
                        + "at 0; printf 'a\\0b\\n' > d1; hg rm d2; printf 'a\\0z\\n' > s1; printf 'y\\0\\n' > b1; up9 R c1; up9 RR y1; c right\n"
                        + "tag ours 1; tag theirs 2\n"));
        return out;
    }

    private static List<Scene> multiForkGraft() {
        String[][] sideOps = {
            {"A-mv-B-edit", "hg mv a b", "up9 BB a"},
            {"A-edit-B-mv", "up9 AA a", "hg mv a b"},
            {"A-mv-B-mv-other", "hg mv a b", "hg mv a c"},
            {"A-mv-B-none", "hg mv a b", ":"},
            {"A-cp-B-mv", "hg cp a b", "hg mv a c"},
            {"A-mv-B-cp", "hg mv a b", "hg cp a c"},
            {"A-edit-B-edit", "up1 A1 a", "sed -i 's/line 6$/B6/' a"}};
        String[][] tail = {
            {"src-edit-a", "if [ -e a ]; then up9 SRC a; fi; echo s > ks"},
            {"src-edit-b", "if [ -e b ]; then up9 SRC b; fi; echo s > ks"},
            {"src-mv-a-to-d", "if [ -e a ]; then hg mv a d; fi; echo s > ks"},
            {"src-edit-c", "if [ -e c ]; then up9 SRC c; fi; echo s > ks"}};
        String[][] dest = {
            {"dest-edit-a", "if [ -e a ]; then up9 DST a; fi; echo d > kd"},
            {"dest-mv-a-to-n", "if [ -e a ]; then hg mv a n; fi; echo d > kd"},
            {"dest-edit-b", "if [ -e b ]; then up9 DST b; fi; echo d > kd"},
            {"dest-cp-over-b", "if [ -e a ] && [ -e b ]; then hg cp -f a b; fi; echo d > kd"},
            {"dest-mv-over-b", "if [ -e a ] && [ -e b ]; then hg mv -f a b; fi; echo d > kd"}};
        List<Scene> out = new ArrayList<>();
        for (String[] so : sideOps) {
            for (String[] ta : tail) {
                for (String[] de : dest) {
                    // 0=r 1=A 2=B 3=X0(A+B) 4=Y0(B+A): the destination continues from 3 and the source from 4, so there are two fork points A and B
                    String body = "text > a; echo k > k; c r\n"
                            + "at 0; " + so[1] + "; echo A > kA; c A\n"
                            + "at 0; " + so[2] + "; echo B > kB; c B\n"
                            + "at 1; mrg 2 X0\n"
                            + "at 2; mrg 1 Y0\n"
                            + "at 3; " + guard(de[1]) + "; c D\n"
                            + "at 4; " + guard(ta[1]) + "; c S\n"
                            + "tag ours 5; tag theirs 6\n";
                    out.add(new Scene("gf-" + so[0] + "-" + ta[0] + "-" + de[0], true, body));
                }
            }
        }
        return out;
    }

    /**
     * Scenes that single out the fork point selection rule (V20): with two merges M1 and M2 of the fork points F1 (has the name b)
     * and F2 (does not), the destination sits on M1 and the source edits a on M2, where b was removed. When the destination moves
     * or copies a onto the existing b, the result differs depending on whether b counts as a "name that existed at the fork point"
     * or as a new name (the source's edit of a follows to b, or it becomes a delete-vs-modify conflict). The scenes vary the
     * revision number order (whether the side with b comes first), the changeset node order (flipped through commit dates) and
     * the parent order of the merges, to find out which value the selection depends on.
     */
    private static List<Scene> multiForkRule() {
        String[][] bAdds = {
            {"bnew", "echo bb > b"},
            {"bcp", "hg cp a b"}};
        String[][] dests = {
            {"mv", "hg mv -f a b"},
            {"cp", "hg cp -f a b"},
            {"rm", "hg rm a"}};
        List<Scene> out = new ArrayList<>();
        for (String[] ba : bAdds) {
            for (String[] de : dests) {
                for (int ro = 1; ro <= 2; ro++) {
                    for (int df = 0; df <= 1; df++) {
                        for (int po = 0; po <= 1; po++) {
                            String d1 = df == 0 ? "1" : "2";
                            String d2 = df == 0 ? "2" : "1";
                            String fb = ro == 1 ? "1" : "2";
                            String fn = ro == 1 ? "2" : "1";
                            String fWith = "at 0; " + ba[1] + "; echo F1 > kF1; hg commit -A -m F1 -d '" + d1 + " 0' >/dev/null\n";
                            String fWithout = "at 0; echo F2 > kF2; hg commit -A -m F2 -d '" + d2 + " 0' >/dev/null\n";
                            String first = po == 0 ? fb : fn;
                            String second = po == 0 ? fn : fb;
                            String body = "text > a; echo k > k; c root\n"
                                    + (ro == 1 ? fWith + fWithout : fWithout + fWith)
                                    + "at " + first + "; mrg " + second + " M1\n"
                                    + "at " + second + "; mrg " + first + " M2\n"
                                    + "at 4; hg rm b; c M2b\n"
                                    + "at 3; " + de[1] + "; echo d > kd; c D\n"
                                    + "at 5; up9 SRC a; echo s > ks; c S\n"
                                    + "tag ours 6; tag theirs 7\n";
                            out.add(new Scene("gfr-" + ba[0] + "-" + de[0] + "-ro" + ro + "-df" + df + "-po" + po, true, body));
                        }
                    }
                }
            }
        }
        // three fork points: combinations of the ones that have b (none, one, two of which {1, 3} and {2, 3}, all three; {1, 2} is left out). The destination is on the {F1, F2} merge followed by a merge of F3; the source is on the {F2, F3} merge followed by a merge of F1
        for (String bset : new String[] {"none", "1", "2", "3", "13", "23", "123"}) {
            StringBuilder sb = new StringBuilder("text > a; echo k > k; c root\n");
            for (int i = 1; i <= 3; i++) {
                sb.append("at 0; ").append(bset.contains("" + i) ? "echo bb > b; " : "").append("echo F").append(i).append(" > kF").append(i)
                        .append("; hg commit -A -m F").append(i).append(" -d '").append(i).append(" 0' >/dev/null\n");
            }
            sb.append("at 1; mrg 2 M1; mrg 3 D0\nat 2; mrg 3 N1; mrg 1 S0\n")
                    .append("at 7; if [ -e b ]; then hg rm b; fi; echo s1 > ks1; c S1\n")
                    .append("up9 SRC a; echo s > ks; c S\n")
                    .append("at 5; hg mv -f a b; echo d > kd; c D\ntag ours 10; tag theirs 9\n");
            out.add(new Scene("gfr3-b" + bset, true, sb.toString()));
        }
        return out;
    }

    /**
     * A-15 (V20): builds every criss-cross shape in which the specification says hg dies during the merge (one base moves a to b,
     * the other copies a to b and edits b, and one head moves b back to a), varying the changeset node order of the bases and the
     * final actions. Real hg 7.2 and Rust 7.2.4 do not die on these scenes (as in the re-observation of specification A-15).
     * Since they do not die, the test checks that the conflict paths and file contents equal hg's.
     */
    private static List<Scene> a15Shapes() {
        String[][] ends = {
            {"back", "hg mv b a; echo o > ko; c O", "echo p > kp; c T"},
            {"back-edit", "hg mv b a; echo o > ko; c O", "sed -i 's/line 8/T8/' b; c T"},
            {"edit-back", "echo o > ko; c O", "hg mv b a; sed -i 's/line 8/T8/' a; c T"},
            {"back-both", "hg mv b a; echo o > ko; c O", "hg mv b a; echo p > kp; c T"}};
        List<Scene> out = new ArrayList<>();
        for (String[] en : ends) {
            for (int df = 0; df <= 1; df++) {
                String d1 = df == 0 ? "1" : "2";
                String d2 = df == 0 ? "2" : "1";
                String body = "text > a; echo k > k; c root\n"
                        + "at 0; hg mv a b; echo A > kA; hg commit -A -m A -d '" + d1 + " 0' >/dev/null\n"
                        + "at 0; hg cp a b; sed -i 's/line 3/BCOPY/' b; echo B > kB; hg commit -A -m B -d '" + d2 + " 0' >/dev/null\n"
                        + "at 1; mrg 2 X0\nat 2; mrg 1 Y0\n"
                        + "at 3; " + en[1] + "\nat 4; " + en[2] + "\ntag ours 5; tag theirs 6\n";
                out.add(new Scene("a15-" + en[0] + "-df" + df, false, body));
            }
        }
        return out;
    }

    /** Combines everything each of two bases does to a with the final actions of the two heads (how copy tracking differs between bases). */
    private static List<Scene> twoBases() {
        String[][] ops = {
            {"none", ":"}, {"e1", "up1 E1 a"}, {"cp", "hg cp a b"}, {"mv", "hg mv a b"}, {"rm", "hg rm a"}, {"x", "chmod +x a"}};
        String[][] ends = {
            {"mv-z_edit", "hg mv a z", "up9 THEIRS a"},
            {"edit_mv-y", "up9 OURS a", "hg mv a y"},
            {"mv-z_mv-y", "hg mv a z", "hg mv a y"},
            {"cpz_edit", "hg cp a z", "up9 THEIRS a"},
            {"mv-z_rm", "hg mv a z", "hg rm a"}};
        List<Scene> out = new ArrayList<>();
        for (int i = 0; i < ops.length; i++) {
            for (int j = i; j < ops.length; j++) {
                for (String[] en : ends) {
                    String body = "text > a; echo k > k; c r\n"
                            + "at 0; " + guard(ops[i][1]) + "; echo A > kA; c A\n"
                            + "at 0; " + guard(ops[j][1]) + "; echo C > kC; c C\n"
                            + "at 1; mrg 2 X\n"
                            + "at 2; mrg 1 Y\n"
                            + "at 3; " + guard(en[1]) + "; echo o > ko; c O\n"
                            + "at 4; " + guard(en[2]) + "; echo p > kp; c T\n"
                            + "tag ours 5; tag theirs 6\n";
                    out.add(new Scene("tw-" + ops[i][0] + "-" + ops[j][0] + "-" + en[0], false, body));
                }
            }
        }
        return out;
    }

    /** The base given to graft ({@code --base}): omitted, the source's parent, the source's descendant, equal to the destination, the root, and a merge as the source (R3b2-36). A base equal to the source is covered by MergeV20RulesTest. */
    private static List<Scene> graftBase() {
        // 0=r 1=D (destination: line 3) 2=S (source's parent: line 9) 3=S2 (source: line 11) 4=S3 (source's descendant: line 5)
        String build = "text > a; echo k > k; c r\n"
                + "at 0; sed -i 's/line 3/DD/' a; echo d > kd; c D\n"
                + "at 0; sed -i 's/line 9/SS/' a; echo s > ks; c S\n"
                + "sed -i 's/line 11/S2/' a; echo s2 > ks2; c S2\n"
                + "sed -i 's/line 5/S3/' a; echo s3 > ks3; c S3\n";
        // when the base is the same revision as the source, hg aborts with `abort: merging with a working directory ancestor has no effect` and this server
        // rejects it as ANCESTOR too (MergeV20RulesTest), so this scene is not compared here
        String[][] bases = {
            {"default", "-1"}, {"parent", "2"}, {"descendant", "4"}, {"dest", "1"}, {"root", "0"}};
        List<Scene> out = new ArrayList<>();
        for (String[] b : bases) {
            String tagBase = b[1].equals("-1") ? "" : "; tag base " + b[1];
            out.add(new Scene("gb-" + b[0], true, build + "tag ours 1; tag theirs 3" + tagBase + "\n"));
        }
        // the given base when the source is a merge changeset
        out.add(new Scene("gb-merge-source-parent2", true, build + "at 1; hg merge -q 3 >/dev/null 2>&1 || true; hg resolve -a -q --tool :local >/dev/null 2>&1 || true; find . -name '*.orig' -delete; c M\ntag ours 1; tag theirs 5; tag base 3\n"));
        out.add(new Scene("gb-merge-source-default", true, build + "at 1; hg merge -q 3 >/dev/null 2>&1 || true; hg resolve -a -q --tool :local >/dev/null 2>&1 || true; find . -name '*.orig' -delete; c M\ntag ours 2; tag theirs 5; tag base 1\n"));
        return out;
    }

    /** Criss-cross with the base fixed to one ({@code preferancestor}): whether hg does copy tracking separately for each base. */
    private static List<Scene> perBase() {
        String[][] ops = {{"none", ":"}, {"e1", "up1 E1 a"}, {"cp", "hg cp a b"}, {"mv", "hg mv a b"}};
        String[][] ends = {
            {"mv-z_edit", "hg mv a z", "up9 THEIRS a"},
            {"edit_mv-y", "up9 OURS a", "hg mv a y"},
            {"mv-z_mv-y", "hg mv a z", "hg mv a y"}};
        List<Scene> out = new ArrayList<>();
        for (int i = 0; i < ops.length; i++) {
            for (int j = 0; j < ops.length; j++) {
                if (i == j) {
                    continue;
                }
                for (String[] en : ends) {
                    for (int pick = 1; pick <= 2; pick++) {
                        String body = "text > a; echo k > k; c r\n"
                                + "at 0; " + guard(ops[i][1]) + "; echo A > kA; c A\n"
                                + "at 0; " + guard(ops[j][1]) + "; echo C > kC; c C\n"
                                + "at 1; mrg 2 X\n"
                                + "at 2; mrg 1 Y\n"
                                + "at 3; " + guard(en[1]) + "; echo o > ko; c O\n"
                                + "at 4; " + guard(en[2]) + "; echo p > kp; c T\n"
                                + "printf '[merge]\\npreferancestor = %s\\n' \"$(hg log -r " + pick + " -T '{node}')\" > .hg/hgrc\n"
                                + "tag ours 5; tag theirs 6\n";
                        out.add(new Scene("pb-" + ops[i][0] + "-" + ops[j][0] + "-" + en[0] + "-base" + pick, false, body));
                    }
                }
            }
        }
        return out;
    }

    /** When the same side moves or copies a to several places from one base (diverged moves). */
    private static List<Scene> divergeOwn() {
        String[][] mine = {
            {"cp-b_mv-z", "hg cp a b; hg mv a z"},
            {"cp-b_cp-z", "hg cp a b; hg cp a z"},
            {"cp-b_cp-z_rm", "hg cp a b; hg cp a z; hg rm a"},
            {"cp-b", "hg cp a b"},
            {"mv-z", "hg mv a z"},
            {"mv-z_cp-b-from-z", "hg mv a z; hg cp z b"}};
        String[][] theirs = {
            {"edit", "up9 THEIRS a"}, {"none", ":"}, {"rm", "hg rm a"}};
        List<Scene> out = new ArrayList<>();
        for (String[] m : mine) {
            for (String[] t : theirs) {
                String body = "text > a; echo k > k; c base\n"
                        + "at 0; " + m[1] + "; echo o > ko; c left\n"
                        + "at 0; " + t[1] + "; echo p > kp; c right\n"
                        + "tag ours 1; tag theirs 2\n";
                out.add(new Scene("dv-" + m[0] + "-" + t[0], false, body));
            }
        }
        // both sides create the same new name b, one by moving and the other by copying (the source a side of R-10)
        String[][] same = {
            {"mv-b", "hg mv a b"}, {"cp-b", "hg cp a b"}, {"cp-b_mv-z", "hg cp a b; hg mv a z"}, {"mv-b_edit-b", "hg mv a b; up1 L b"}};
        String[][] sameT = {
            {"cp-b", "hg cp a b"}, {"cp-b_edit-a", "hg cp a b; up9 T a"}, {"mv-b", "hg mv a b"}, {"mv-b_edit-b", "hg mv a b; up9 T b"},
            {"cp-b_edit-b", "hg cp a b; up9 T b"}, {"cp-b_rm-a", "hg cp a b; hg rm a"}};
        for (String[] m : same) {
            for (String[] t : sameT) {
                String body = "text > a; echo k > k; c base\n"
                        + "at 0; " + m[1] + "; echo o > ko; c left\n"
                        + "at 0; " + t[1] + "; echo p > kp; c right\n"
                        + "tag ours 1; tag theirs 2\n";
                out.add(new Scene("dv-same-" + m[0] + "-vs-" + t[0], false, body));
            }
        }
        // folder: one side sends the folder d to two places (a copy and a move)
        out.add(new Scene("dv-folder-cp-and-mv-edit", false, "mkdir d; text > d/a; text > d/b; c base\nat 0; hg cp d e; hg mv d g; c left\nat 0; up9 T d/a; echo n > d/new; c right\ntag ours 1; tag theirs 2\n"));
        out.add(new Scene("dv-folder-cp-and-mv-new", false, "mkdir d; text > d/a; text > d/b; c base\nat 0; hg cp d e; hg mv d g; c left\nat 0; echo n > d/new; c right\ntag ours 1; tag theirs 2\n"));
        out.add(new Scene("dv-folder-mv-two", false, "mkdir d; text > d/a; text > d/b; c base\nat 0; hg mv d/a e/a 2>/dev/null || { mkdir e; hg mv d/a e/a; }; hg mv d/b f_b; c left\nat 0; echo n > d/new; up9 T d/a; c right\ntag ours 1; tag theirs 2\n"));
        return out;
    }

    /**
     * Entry shapes of the setting merge.preferancestor (R3b2-33): the lowest common ancestors a and b as nodes with the same leading
     * character (ambiguous prefix), an upper-case node, an out-of-range number, kinds of separators, quotes, and a secret prefix.
     * With the two bases a (line 3 is AA) and b (line 3 is BB) the merge result depends on the chosen base, which shows which one was used.
     */
    private static List<Scene> preferAncestor() {
        // the nodes of the two bases made with dates 12 and 37 share the first character (6); found beforehand and fixed (the first two characters are 69 and 68)
        String build = "text > a; echo k > k; c r\n"
                + "at 0; sed -i 's/line 3/AA/' a; echo A > kA; hg commit -A -m A -d '12 0' >/dev/null\n"
                + "at 0; sed -i 's/line 3/BB/' a; echo B > kB; hg commit -A -m B -d '37 0' >/dev/null\n"
                + "at 1; mrg 2 X0\n"
                + "at 2; mrg 1 Y0\n"
                + "at 3; sed -i 's/line 6$/OURS6/' a; echo o > ko; c O\n"
                + "at 4; echo p > kp; c T\n"
                + "A=$(hg log -r 1 -T '{node}'); B=$(hg log -r 2 -T '{node}')\n"
                + "[ \"${A:0:1}\" = \"${B:0:1}\" ]\n";
        String[][] vals = {
            {"none", "\"\""},
            {"a-node", "\"$A\""},
            {"b-node", "\"$B\""},
            {"a-upper", "\"$(echo $A | tr a-f A-F)\""},
            {"a-prefix-ambiguous", "\"${A:0:1}\""},
            {"a-prefix-unique", "\"${A:0:12}\""},
            {"a-prefix-upper", "\"$(echo ${A:0:12} | tr a-f A-F)\""},
            {"b-prefix-then-a", "\"${B:0:12} ${A:0:12}\""},
            {"rev-9999", "9999"},
            {"rev-neg-9999", "-9999"},
            {"rev-9999-then-b", "\"9999 $B\""},
            {"rev-1", "1"},
            {"rev-2", "2"},
            {"rev-neg-6", "-6"},
            {"rev-plus1", "+1"},
            {"rev-001", "001"},
            {"tab-sep", "\"$B\"$'\\t'\"$A\""},
            {"comma-sep", "\"$B,$A\""},
            {"comma-space", "\"$B, $A\""},
            {"empty-item", "\"$B,,$A\""},
            {"semi-sep", "\"$B;$A\""},
            {"quoted-a", "\"\\\"$A\\\"\""},
            {"squoted-a", "\"'$A'\""},
            {"short-39", "\"${A:0:39}\""},
            {"long-41", "\"${A}0\""},
            {"star-a", "\"* $A\""},
            {"a-star", "\"$A *\""},
            {"null-b", "\"null $B\""},
            {"dot", "."},
            {"tip", "tip"},
            {"nonhex", "zz"},
            // A-14a: a badly written revset is skipped without an error (8013)
            {"bad-revset-desc", "\"desc(\""},
            {"bad-revset-plus", "\"1+\""},
            {"bad-revset-then-b", "\"foo( $B\""},
            {"bad-revset-quote", "\"\\\"abc $B\""}};
        List<Scene> out = new ArrayList<>();
        for (String[] v : vals) {
            String body = build + "printf '[merge]\\npreferancestor = %s\\n' " + v[1] + " > .hg/hgrc\n"
                    + "tag ours 5; tag theirs 6\n";
            out.add(new Scene("pa-" + v[0], false, body));
        }
        // prefix of the base b that is secret
        out.add(new Scene("pa-b-secret-prefix", false, build + "hg phase -f -s 2 >/dev/null; printf '[merge]\\npreferancestor = %s\\n' \"${B:0:12}\" > .hg/hgrc\ntag ours 5; tag theirs 6\n"));
        return out;
    }

    /** S13 R-20, R-20a, R-20b: moves with renamed files, matching of the folder directly above, overlapping folders, and the shape where the other side copies the source and edits it. */
    private static List<Scene> folderUnits() {
        String two = "mkdir d; text > d/a; text > d/b; echo k > k; c base\n";
        String nested = "mkdir -p d/s; text > d/a; echo sx > d/s/x; echo sy > d/s/y; echo k > k; c base\n";
        String adds = "echo n > d/new; mkdir -p d/s/t; echo n2 > d/s/new; echo n3 > d/s/t/new";
        String[][] cases = {
            {"name-one", "mkdir d; text > d/s; echo k > k; c base\n", "mkdir m; hg mv d/s m/t", "echo n > d/new; up9 T d/s"},
            {"name-two", two, "mkdir m; hg mv d/a m/t; hg mv d/b m/u", "echo n > d/new; up9 T d/a"},
            {"name-mixed", two, "mkdir e; hg mv d/a e/a2; hg mv d/b e/b", "echo n > d/new; up9 T d/a"},
            {"sub-only", "mkdir -p d/sub; text > d/sub/p; echo k > k; c base\n", "mkdir -p e/sub; hg mv d/sub/p e/sub/p",
                    "echo n > d/new; echo n2 > d/sub/new"},
            {"sub-other", "mkdir -p d/sub; text > d/sub/p; echo k > k; c base\n", "mkdir -p e/other; hg mv d/sub/p e/other/p",
                    "echo n > d/new; echo n2 > d/sub/new"},
            {"split-2-1", "mkdir d; echo 1 > d/a; echo 2 > d/b; echo 3 > d/c; c base\n", "mkdir e f; hg mv d/a e/a; hg mv d/b e/b; hg mv d/c f/c",
                    "echo n > d/new"},
            {"move-and-remove", two, "mkdir e; hg mv d/a e/a; hg rm d/b", "echo n > d/new"},
            {"new-in-old", two, "mkdir e; hg mv d/a e/a; hg mv d/b e/b; mkdir -p d; echo z > d/z", "echo n > d/new"},
            {"nested", nested, "mkdir e z; hg mv d/a e/a; hg mv d/s/x z/x; hg mv d/s/y z/y", adds},
            {"inner-split", nested, "mkdir e x y; hg mv d/a e/a; hg mv d/s/x x/x; hg mv d/s/y y/y", adds},
            {"inner-removed", nested, "mkdir e; hg mv d/a e/a; hg rm d/s/x d/s/y", adds},
            // S13 R-27: one side moves a single file of folder d to z, the other moves the folder d to e (both directions)
            {"r27-file-out", "mkdir d; text > d/p; text > d/q; echo k > k; c base\n", "hg mv d/p z", "mkdir e; hg mv d/p e/p; hg mv d/q e/q"},
            {"r27-folder-first", "mkdir d; text > d/p; text > d/q; echo k > k; c base\n", "mkdir e; hg mv d/p e/p; hg mv d/q e/q", "hg mv d/p z"}};
        List<Scene> out = new ArrayList<>();
        for (String[] c : cases) {
            out.add(new Scene("du-" + c[0], false, c[1] + "at 0; " + c[2] + "; echo o > ko; c left\nat 0; " + c[3] + "; echo p > kp; c right\n"
                    + "tag ours 1; tag theirs 2\n"));
        }
        String one = "mkdir d; text > d/s; echo k > k; c base\n";
        String both = "mkdir d; text > d/s; text > d/q; echo k > k; c base\n";
        String[][] copied = {
            {"same-name", one, "mkdir m; hg mv d/s m/s", "hg cp d/s a; up9 T d/s; echo n > d/new"},
            {"new-name", one, "mkdir m; hg mv d/s m/t", "hg cp d/s a; up9 T d/s; echo n > d/new"},
            {"two-same-name", both, "mkdir m; hg mv d/s m/s; hg mv d/q m/q", "hg cp d/s a; up9 T d/s; echo n > d/new"},
            {"two-new-name", both, "mkdir m; hg mv d/s m/t; hg mv d/q m/u", "hg cp d/s a; up9 T d/s; echo n > d/new"},
            {"inside-same-name", one, "mkdir m; hg mv d/s m/s", "hg cp d/s d/s2; up9 T d/s; echo n > d/new"},
            {"inside-new-name", one, "mkdir m; hg mv d/s m/t", "hg cp d/s d/s2; up9 T d/s; echo n > d/new"},
            {"nocopy-new-name", one, "mkdir m; hg mv d/s m/t", "up9 T d/s; echo n > d/new"}};
        for (String[] c : copied) {
            out.add(new Scene("du-cp-" + c[0], false, c[1] + "at 0; " + c[2] + "; echo o > ko; c left\nat 0; " + c[3] + "; echo p > kp; c right\n"
                    + "tag ours 1; tag theirs 2\n"));
        }
        return out;
    }

    /** S13 7.2a: the 8 rows of the criss-cross table with folder moves (two orders of the base nodes each). */
    private static List<Scene> folderCrissTable() {
        // decides which folders are kept in the merge revisions: d is from revision 0, e from revision 1, f from revision 2
        String keep = "keep() { hg merge -q \"$1\" >/dev/null 2>&1 || true; hg resolve -a -q --tool :local >/dev/null 2>&1 || true; m=$2; shift 2; "
                + "for x in d e f; do case \" $* \" in *\" $x \"*) case $x in d) r=0;; e) r=1;; f) r=2;; esac; "
                + "hg revert -q -r $r $x >/dev/null 2>&1 || true;; *) hg rm -q -f $x >/dev/null 2>&1 || true;; esac; done; "
                + "find . -name '*.orig' -not -path './.hg/*' -delete; c \"$m\"; }\n";
        String addY = "mkdir -p d/s; echo n1 > d/n1; echo n2 > d/n2; echo n3 > d/s/n3";
        String[][] rows = {
            {"unrelated-e-e", "echo u > u", "e", "e", addY},
            {"copy-e-e", "hg cp d e", "e", "e", addY},
            {"copy-e-de", "hg cp d e", "e", "d e", addY},
            {"unrelated-e-d", "echo u > u", "e", "d", addY},
            {"copyf-e-de", "hg cp d f", "e", "d e", addY},
            {"copy2-e-def", "hg cp d e; hg cp d f", "e", "d e f", addY},
            {"move-f", "hg mv d f", "e", "f", "mkdir -p d f/s; echo n1 > d/n1; echo n2 > f/n2; echo n3 > f/s/n3"},
            {"move-f-edit", "hg mv d f", "e", "f", "echo more >> f/p; echo n2 > f/n2"}};
        List<Scene> out = new ArrayList<>();
        for (String[] r : rows) {
            for (String order : new String[] {"A2", "A2other"}) {
                String body = keep + "mkdir d; text > d/p; echo q > d/q; echo k > k; c B\n"
                        + "at 0; hg mv d e; c A1\n"
                        + "at 0; " + r[1] + "; c " + order + "\n"
                        + "at 1; keep 2 M1 " + r[2] + "\n"
                        + "at 2; keep 1 M2 " + r[3] + "\n"
                        + "at 3; echo x > kx; c X\n"
                        + "at 4; " + r[4] + "; c Y\n"
                        + "tag ours 5; tag theirs 6\n";
                out.add(new Scene("ft-" + r[0] + "-" + order, false, body));
            }
        }
        return out;
    }

    /** S13 A-13a: grafts with two or three fork points where the copy source a exists at only one fork point, and merges of the same history. */
    private static List<Scene> graftOneForkSource() {
        String[][] pairs = {
            {"mv-edit", "hg mv a b", "up9 SRC a"},
            {"edit-mv", "up9 DST a", "hg mv a b"},
            {"cp-edit", "hg cp a b", "up9 SRC a"},
            {"mv-add", "hg mv a b", "echo other > b"}};
        List<Scene> out = new ArrayList<>();
        for (int forks = 2; forks <= 3; forks++) {
            for (String[] pr : pairs) {
                StringBuilder sb = new StringBuilder("echo k > k; c r\n"
                        + "at 0; text > a; c F1\n"
                        + "at 0; echo f2 > f2; c F2\n");
                if (forks == 2) {
                    sb.append("at 1; mrg 2 M1\nat 2; mrg 1 M2\n")
                            .append("at 3; ").append(pr[1]).append("; c D\n")
                            .append("at 4; ").append(pr[2]).append("; echo s > ks; c S\n")
                            .append("tag ours 5; tag theirs 6\n");
                } else {
                    sb.append("at 0; echo f3 > f3; c F3\n")
                            .append("at 1; mrg 2 M1a; mrg 3 M1\n")
                            .append("at 3; mrg 2 M2a; mrg 1 M2\n")
                            .append("at 5; ").append(pr[1]).append("; c D\n")
                            .append("at 7; ").append(pr[2]).append("; echo s > ks; c S\n")
                            .append("tag ours 8; tag theirs 9\n");
                }
                out.add(new Scene("gf-" + forks + "-" + pr[0], true, sb.toString()));
                out.add(new Scene("gm-" + forks + "-" + pr[0], false, sb.toString()));
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ run

    /** The complete shell script given to hg (the hash of the recording key derives from this whole text). */
    private static String fullScript(Scene s) {
        String per = s.graft()
                ? """
                  cp -a repo fwd; cd fwd
                  hg up -q -C ours
                  B=; if hg log -r base -T x >/dev/null 2>&1; then B="--base base"; fi
                  hg graft --no-commit -r theirs $B > ../fwd.out 2>&1 < /dev/null || true
                  hg resolve -l > ../fwd.res 2>&1 || true
                  (find . -path ./.hg -prune -o \\( -type f -o -type l \\) ! -name '*.orig' -printf '%y%m %p\\n' | sort -k2) > ../fwd.files
                  hg status -C -a > ../fwd.cp 2>&1 || true
                  cd "$D"
                  """
                : """
                  for dir in fwd rev; do
                    if [ $dir = fwd ]; then o=ours; t=theirs; else o=theirs; t=ours; fi
                    cp -a repo $dir; cd $dir
                    hg up -q -C $o
                    hg merge -r $t > ../$dir.out 2>&1 < /dev/null || true
                    hg resolve -l > ../$dir.res 2>&1 || true
                    (find . -path ./.hg -prune -o \\( -type f -o -type l \\) ! -name '*.orig' -printf '%y%m %p\\n' | sort -k2) > ../$dir.files
                    hg status -C -a > ../$dir.cp 2>&1 || true
                    cd "$D"
                  done
                  """;
        return "set -e\nmkdir -p \"$D/repo\"; cd \"$D/repo\"\n" + PRELUDE + s.script() + "cd \"$D\"\n" + per;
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
            int sp = l.indexOf(' ');
            String mode = l.substring(0, sp);
            String rel = l.substring(sp + 3);
            Path f = dir.resolve(name).resolve(rel);
            if (mode.charAt(0) == 'l') {
                files.put(rel, "l:" + Files.readSymbolicLink(f));
            } else {
                boolean x = ((mode.charAt(2) - '0') & 1) != 0;
                files.put(rel, (x ? "x:" : "f:") + Files.readString(f, StandardCharsets.ISO_8859_1));
            }
        }
        TreeMap<String, String> copies = new TreeMap<>();
        String last = null;
        for (String l : Files.readAllLines(dir.resolve(name + ".cp"))) {
            if (l.startsWith("A ")) {
                last = l.substring(2);
            } else if (l.startsWith("  ") && last != null) {
                copies.put(last, l.substring(2));
            }
        }
        boolean abort = out.contains("abort:") && !out.contains("unresolved conflicts, can't continue");
        // the abort text prints the temporary test folder path: replace it with $D so recordings do not change between runs
        return new Outcome(abort, unresolved, del, files, copies, abort ? out.replace(dir.toString(), "$D") : null);
    }

    private static String flagCh(String flag) {
        return flag.equals("x") ? "x:" : flag.equals("l") ? "l:" : "f:";
    }

    private static String compare(Path repoDir, Scene s, boolean forward, Outcome hg) throws Exception {
        OpenRepo repo = OpenRepo.open(repoDir, HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
        RepoState st = RepoState.of(repo);
        io.github.search5.hg4j.internal.merge.Files f = new io.github.search5.hg4j.internal.merge.Files(st, LfsObjectAccess.local(repo.lfsObjectsDir()));
        int ours = bookmarkRev(repoDir, forward ? "ours" : "theirs", st);
        int theirs = bookmarkRev(repoDir, forward ? "theirs" : "ours", st);
        TreeMerge tm = new TreeMerge(f, TreeMergeVectorTest.options(repo, false));
        Plan plan;
        if (s.graft()) {
            int base = hasBookmark(repoDir, "base") ? bookmarkRev(repoDir, "base", st) : st.revlog().p1(theirs);
            plan = tm.merge(f.manifest(ours), f.manifest(theirs), base < 0 ? List.of() : List.of(base), ours, theirs);
        } else {
            plan = tm.merge(ours, theirs, MergeSettings.selectBases(st, repo.config(), ours, theirs));
        }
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
        TreeMap<String, String> gotCopies = new TreeMap<>();
        TreeSet<String> contentConflicts = new TreeSet<>();
        for (MergeModel.Ent e : plan.ours.values()) {
            if (plan.changes.get(e.path()) == null) {
                got.put(e.path(), flagCh(e.flag()) + new String(tm.content(Res.entry(e, e.flag()), e.path()), StandardCharsets.ISO_8859_1));
            }
        }
        for (Map.Entry<String, Res> e : plan.changes.entrySet()) {
            Res r = e.getValue();
            if (r.type == Res.Type.CONFLICT && r.kind == Kind.CONTENT) {
                contentConflicts.add(e.getKey());
                got.put(e.getKey(), flagCh(r.flag));
            } else if (r.type == Res.Type.CONFLICT) {
                if (r.kept != null) {
                    got.put(e.getKey(), flagCh(r.kept.flag) + new String(tm.content(r.kept, e.getKey()), StandardCharsets.ISO_8859_1));
                }
            } else if (r.present()) {
                got.put(e.getKey(), flagCh(r.flag) + new String(tm.content(r, e.getKey()), StandardCharsets.ISO_8859_1));
                if (r.copyPath != null) {
                    gotCopies.put(e.getKey(), r.copyPath);
                }
            }
        }
        TreeMap<String, String> want = new TreeMap<>(hg.files());
        for (String p : contentConflicts) {
            if (want.containsKey(p)) {
                want.put(p, want.get(p).substring(0, 2));
            }
        }
        List<String> diff = new ArrayList<>();
        if (!conf.equals(hg.unresolved())) {
            diff.add("충돌 " + conf + " hg " + hg.unresolved());
        }
        String wantKinds = EXPECT_KINDS.get(s.name());
        if (wantKinds != null) {
            TreeMap<String, String> k = new TreeMap<>();
            for (MergeModel.Conflict cf : plan.conflicts) {
                k.put(cf.path(), cf.kind().name());
            }
            String gotKinds = k.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).collect(java.util.stream.Collectors.joining(","));
            if (!gotKinds.equals(wantKinds)) {
                diff.add("종류 " + gotKinds + " 명세 " + wantKinds);
            }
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
                    diff.add("파일 " + k + " 남음(hg 에 없음) " + show(got.get(k)));
                }
            }
        }
        for (Map.Entry<String, String> e : gotCopies.entrySet()) {
            String h = hg.copies().get(e.getKey());
            if (h != null && !h.equals(e.getValue())) {
                diff.add("복사 " + e.getKey() + " 원본 " + e.getValue() + " hg " + h);
            }
        }
        if (!diff.isEmpty()) {
            StringBuilder dbg = new StringBuilder(" [우리 변경:");
            plan.changes.forEach((k, v) -> dbg.append(' ').append(k).append('=').append(v.type).append(v.kind == null ? "" : "/" + v.kind)
                    .append(v.copyPath == null ? "" : "<-" + v.copyPath));
            diff.add(dbg.append(" ] hg 복사 ").append(hg.copies()).toString());
        }
        return diff.isEmpty() ? null : String.join("; ", diff);
    }

    private static String show(String t) {
        String v = t.replace("\n", "\\n");
        return v.length() <= 70 ? v : v.substring(0, 2) + "…" + v.substring(v.length() - 60);
    }

    private static boolean hasBookmark(Path repoDir, String name) throws Exception {
        for (String l : Files.readAllLines(repoDir.resolve(".hg/bookmarks"))) {
            if (l.split(" ", 2)[1].equals(name)) {
                return true;
            }
        }
        return false;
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

    /** Runs one scene on a real hg and builds the observed values (the repository snapshot and the results of both directions). A failing script raises {@link AssertionError}. */
    private static Map<String, Object> runLive(Scene s) throws Exception {
        Path dir = SafeFiles.newTempDir("v19");
        try {
            runScript(dir, s);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("repo", HgRecording.snapshotRepo(dir.resolve("repo")));
            data.put("fwd", read(dir, "fwd").toData());
            if (!s.graft()) {
                data.put("rev", read(dir, "rev").toData());
            }
            return data;
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    private static List<String> run(String label, List<Scene> all) throws Exception {
        HgRecording rec = HgRecording.open("copytrack-v19-" + label, hgBin());
        assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        List<String> bad = new ArrayList<>();
        List<String> scriptFailed = new ArrayList<>();
        List<String> info = new ArrayList<>();
        String only = System.getenv("V19_ONLY");
        int ran = 0;
        for (Scene s : all) {
            if (only != null && !s.name().contains(only)) {
                continue;
            }
            Map<String, Object> data;
            try {
                data = rec.obtain(s.name(), fullScript(s), () -> runLive(s));
            } catch (AssertionError e) {
                scriptFailed.add(s.name() + ": " + String.valueOf(e.getMessage()).replace('\n', '|'));
                continue;
            }
            ran++;
            Path dir = SafeFiles.newTempDir("v19");
            try {
                HgRecording.restoreRepo(Json.map(data.get("repo")), dir.resolve("repo"));
                for (boolean fwd : s.graft() ? new boolean[] {true} : new boolean[] {true, false}) {
                    String err;
                    try {
                        Outcome o = Outcome.fromData(Json.map(data.get(fwd ? "fwd" : "rev")));
                        info.add(s.name() + (fwd ? " f" : " r") + " 충돌 " + o.unresolved() + (o.abort() ? " 중단 " + o.abortOut().replace('\n', '|') : "") + " 복사 " + o.copies());
                        err = compare(dir.resolve("repo"), s, fwd, o);
                    } catch (Exception e) {
                        err = "예외 " + e;
                    }
                    if (err != null) {
                        bad.add(s.name() + (s.graft() ? " graft" : fwd ? " ours→theirs" : " theirs→ours") + ": " + err);
                    }
                }
            } finally {
                SafeFiles.deleteTree(dir);
            }
        }
        rec.flush(only == null);
        Files.createDirectories(Path.of("build"));
        Files.writeString(Path.of("build/v19-" + label + ".txt"),
                "장면 " + ran + " 대본 실패 " + scriptFailed.size() + " 다른 방향 " + bad.size() + "\n" + rec.summary() + "\n" + String.join("\n", rec.notices())
                        + "\n" + String.join("\n", scriptFailed) + "\n" + String.join("\n", bad)
                        + "\n--- hg 결과 요약\n" + String.join("\n", info));
        // a scene whose script did not run to the end means the test saw nothing, so it counts as a failure
        assertThat(scriptFailed).as("대본이 실패한 장면").isEmpty();
        // recording check mode (HG4J_HG_CHECK=1): a difference between the recording and real hg is itself a failure
        assertThat(rec.mismatches()).as("녹화와 실제 hg 가 다른 장면").isEmpty();
        return bad;
    }

    @Test
    void 기준_셋의_복사_추적() throws Exception {
        assertThat(run("three", threeBases())).as("실제 hg 와 다른 장면").isEmpty();
    }

    @Test
    void 폴더_이동이_낀_criss_cross() throws Exception {
        assertThat(run("folder", folderCriss())).as("실제 hg 와 다른 장면").isEmpty();
    }

    @Test
    void 기준_하나의_표시와_symlink() throws Exception {
        assertThat(run("flag1", singleBaseFlags())).as("실제 hg 와 다른 장면").isEmpty();
    }

    @Test
    void 기준_둘의_표시와_symlink() throws Exception {
        assertThat(run("flag2", crissFlags())).as("실제 hg 와 다른 장면").isEmpty();
    }

    @Test
    void 충돌_종류_우선순위() throws Exception {
        assertThat(run("kinds", kindPriority())).as("실제 hg 와 다른 장면").isEmpty();
    }

    @Test
    void 갈라진_지점이_둘_이상인_graft() throws Exception {
        assertThat(run("graft2", multiForkGraft())).as("실제 hg 와 다른 장면").isEmpty();
    }

    @Test
    void 갈라진_지점의_선택_규칙() throws Exception {
        assertThat(run("graft-rule", multiForkRule())).as("실제 hg 와 다른 장면").isEmpty();
    }

    @Test
    void A_15_hg_가_죽는다던_criss_cross_모양() throws Exception {
        assertThat(run("a15", a15Shapes())).as("실제 hg 와 다른 장면").isEmpty();
    }

    @Test
    void preferancestor_항목의_모양() throws Exception {
        assertThat(run("pref", preferAncestor())).as("실제 hg 와 다른 장면").isEmpty();
    }

    @Test
    void 기준_둘에서_기준마다_다른_일() throws Exception {
        assertThat(run("two", twoBases())).as("실제 hg 와 다른 장면").isEmpty();
    }

    @Test
    void 한쪽이_갈라서_옮긴_복사_기록() throws Exception {
        assertThat(run("diverge", divergeOwn())).as("실제 hg 와 다른 장면").isEmpty();
    }

    @Test
    void 기준을_하나로_고정한_criss_cross() throws Exception {
        assertThat(run("perbase", perBase())).as("실제 hg 와 다른 장면").isEmpty();
    }

    @Test
    void graft_지정_기준() throws Exception {
        assertThat(run("graftbase", graftBase())).as("실제 hg 와 다른 장면").isEmpty();
    }

    @Test
    void 폴더_대응의_단위와_복사한_상대() throws Exception {
        assertThat(run("dm-units", folderUnits())).as("실제 hg 와 다른 장면").isEmpty();
    }

    @Test
    void 폴더_이동이_낀_criss_cross_표() throws Exception {
        assertThat(run("dm-criss", folderCrissTable())).as("실제 hg 와 다른 장면").isEmpty();
    }

    @Test
    void 복사_원본이_한_지점에만_있는_graft() throws Exception {
        assertThat(run("dm-graft", graftOneForkSource())).as("실제 hg 와 다른 장면").isEmpty();
    }
}
