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

import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.model.AnnotatedFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import vectors.HgRecording;
import vectors.Json;
import vectors.SafeFiles;

/**
 * Compares annotate (S11 section 14, AN-1 to AN-13) scene by scene with the output of {@code hg annotate -T json -nucdlf} from a real hg (Python 7.2 and Rust 7.2.4), using the
 * scene table of section 15 plus random histories. Each scene's repository (changelog, manifest, and filelog written by hg) and the hg output of every call are stored in the reference
 * recording {@code annotate-hg.jsonl.xz}, which is replayed by default (modes and keys are described in {@link HgRecording}). Every call compares all lines of the scene
 * (text, node, revision number, user, date, path, origin line number), and for failures compares the error kind. A directory argument makes hg print all files below it, whereas this library
 * reports {@code NOT_A_FILE} (D-27), so that case is checked separately.
 */
class AnnotateHgTest {
    private static final String RUST = System.getProperty("user.home") + "/.cache/hg4j/hg-rust-7.2.4/bin/hg";
    private static final String PRELUDE = """
            export HGRCPATH= HGUSER=t LC_ALL=C.UTF-8 HGPLAIN=1
            hg() { (ulimit -v 4000000; command "$HGBIN" "$@"); }
            N=0
            c() { N=$((N+1)); hg commit -A -m "$1" -u "U$N <u$N@x.org>" -d "$((1577836800+N*3600)) $(( N%2==0 ? 0 : -32400 ))" >/dev/null || N=$((N-1)); }
            at() { hg up -q -C "$1" 2>/dev/null || true; }
            mg() { hg merge -q -r "$1" --tool internal:union >/dev/null 2>&1 || true; }
            hg init .
            """;

    /** One call: the arguments of hg annotate (including the path); for a directory this library reports NOT_A_FILE. */
    private record Call(List<String> args, boolean folder) {
        static Call of(String... a) {
            return new Call(List.of(a), false);
        }

        static Call dir(String... a) {
            return new Call(List.of(a), true);
        }
    }

    /** One scene: the script that builds the repository, the fixed calls, and the files to annotate at every revision (random scenes). */
    private record Scene(String name, String script, List<Call> calls, List<String> everyRev, boolean unique) {
        static Scene of(String name, String script, Call... calls) {
            return new Scene(name, script, List.of(calls), List.of(), false);
        }
    }

    private static final List<Scene> SCENES = new ArrayList<>();

    static {
        String basic = "printf 'one\\ntwo\\nthree\\n' > f.txt; c r0; printf 'one\\nTWO\\nthree\\nfour\\n' > f.txt; c r1; ";
        SCENES.add(Scene.of("basic", basic, Call.of("f.txt"), Call.of("-r", "0", "f.txt"), Call.of("-r", "tip", "f.txt"),
                Call.of("--no-follow", "f.txt"), Call.of("-a", "f.txt")));
        String rename = basic + "hg mv f.txt g.txt; printf 'five\\n' >> g.txt; c r2; ";
        SCENES.add(Scene.of("rename", rename, Call.of("g.txt"), Call.of("--no-follow", "g.txt"), Call.of("-r", "1", "f.txt"),
                Call.of("-r", "1", "g.txt"), Call.of("-r", "0", "f.txt"), Call.of("f.txt")));
        String copy = rename + "hg cp g.txt h.txt; printf 'six\\n' >> h.txt; c r3; ";
        SCENES.add(Scene.of("copy", copy, Call.of("h.txt"), Call.of("g.txt"), Call.of("--no-follow", "h.txt"), Call.of("-r", "2", "g.txt")));
        SCENES.add(Scene.of("dirmv", "mkdir d; printf '1\\n2\\n' > d/x; c r0; hg mv d e; printf '3\\n' >> e/x; c r1; ",
                Call.of("e/x"), Call.of("--no-follow", "e/x"), Call.of("-r", "0", "d/x"), Call.dir("e"), Call.dir("-r", "0", "d")));
        SCENES.add(Scene.of("readd", "printf 'p\\nq\\n' > a; c r0; hg rm a; c r1; printf 'p\\nq\\nr\\n' > a; c r2; ",
                Call.of("a"), Call.of("-r", "0", "a"), Call.of("-r", "1", "a")));
        String merge1 = "printf 'a\\nb\\nc\\nd\\n' > f; c r0; printf 'a\\nb\\nc\\nd\\nsame\\nx1\\n' > f; c r1; at 0; "
                + "printf 'a\\nb\\nc\\nd\\nsame\\ny1\\n' > f; c r2; mg 1; printf 'a\\nb\\nc\\nd\\nsame\\nx1\\ny1\\n' > f; c merge; "
                + "printf 'a\\nb\\nc\\nd\\nsame\\nx1\\ny1\\nz\\n' > f; c r4; ";
        SCENES.add(Scene.of("merge-1", merge1, Call.of("-r", "3", "f"), Call.of("-r", "4", "f"), Call.of("-r", "1", "f"), Call.of("-r", "2", "f")));
        String merge2 = merge1 + "at 1; printf 'a\\nb\\nc\\nd\\nsame\\nx1\\nB\\n' > f; c r5; at 2; printf 'q\\na\\nb\\nc\\nd\\nsame\\ny1\\n' > f; c r6; "
                + "mg 5; printf 'q\\na\\nb\\nc\\nd\\nsame\\ny1\\nB\\nnew\\n' > f; c m7; at 5; mg 6; printf 'q\\na\\nb\\nc\\nd\\nsame\\nx1\\nB\\n' > f; c m8; ";
        SCENES.add(Scene.of("merge-2", merge2, Call.of("-r", "7", "f"), Call.of("-r", "8", "f"), Call.of("-r", "5", "f"), Call.of("-r", "6", "f")));
        SCENES.add(Scene.of("merge-diffplace",
                "printf 'a\\nb\\nc\\nd\\ne\\n' > f; c r0; printf 'a\\nS\\nb\\nc\\nd\\ne\\n' > f; c r1; at 0; printf 'a\\nb\\nc\\nd\\nS\\ne\\n' > f; c r2; "
                        + "mg 1; printf 'a\\nS\\nb\\nc\\nd\\nS\\ne\\n' > f; c m3; ",
                Call.of("f"), Call.of("-r", "1", "f"), Call.of("-r", "2", "f")));
        SCENES.add(Scene.of("merge-older-p2",
                "printf 'a\\nb\\n' > f; c r0; printf 'a\\nb\\nsame\\n' > f; c r1; at 0; printf 'a\\no2\\nb\\n' > f; c r2; "
                        + "printf 'a\\no2\\nb\\nsame\\n' > f; c r3; mg 1; printf 'a\\no2\\nb\\nsame\\n' > f; c m4; ",
                Call.of("f"), Call.of("-r", "3", "f"), Call.of("-r", "1", "f")));
        SCENES.add(Scene.of("merge-dups",
                "printf 'a\\nb\\n' > f; c r0; printf 'a\\ndup\\ndup\\nb\\n' > f; c r1; at 0; printf 'a\\ndup\\nb\\n' > f; c r2; "
                        + "mg 1; printf 'a\\ndup\\ndup\\nb\\n' > f; c m3; at 2; mg 1; printf 'a\\ndup\\nb\\ndup\\n' > f; c m4; ",
                Call.of("f"), Call.of("-r", "3", "f"), Call.of("-r", "4", "f"), Call.of("-r", "1", "f")));
        SCENES.add(Scene.of("eol", "printf 'a\\nb' > ne.txt; c r0; printf 'a\\nb\\nc' > ne.txt; c r1; printf 'a\\nb\\nc\\n' > ne.txt; c r2; ",
                Call.of("ne.txt"), Call.of("-r", "0", "ne.txt"), Call.of("-r", "1", "ne.txt")));
        SCENES.add(Scene.of("crlf", "printf 'a\\r\\nb\\r\\nc\\n' > crlf.txt; printf 'a\\rb\\nc\\n' > cr.txt; c r0; ",
                Call.of("crlf.txt"), Call.of("cr.txt")));
        SCENES.add(Scene.of("binary", "printf 'a\\0b\\nc\\n' > bin.dat; c r0; printf 'a\\0b\\nc\\nd\\n' > bin.dat; c r1; ",
                Call.of("bin.dat"), Call.of("-a", "bin.dat"), Call.of("-a", "-r", "0", "bin.dat")));
        // Scope of the binary check (S11 AN-5): whether it applies only to the revision being viewed, and whether conditions other than NUL matter
        SCENES.add(Scene.of("binx-mid", "printf 'a\\nb\\n' > f; c r0; printf 'a\\0b\\nc\\n' > f; c r1; printf 'a\\nc\\nd\\n' > f; c r2; ",
                Call.of("f"), Call.of("-r", "0", "f"), Call.of("-r", "1", "f"), Call.of("-a", "f"), Call.of("-a", "-r", "1", "f")));
        SCENES.add(Scene.of("binx-late", "{ yes 'line of text' | head -n 20000; printf 'z\\0z\\n'; } > f; c r0; printf 'tail\\n' >> f; c r1; "
                + "yes 'line of text' | head -n 20000 > g; printf 'tail\\n' >> g; c r2; ", Call.of("f"), Call.of("-r", "0", "f"), Call.of("g")));
        SCENES.add(Scene.of("binx-ctrl", "printf 'a\\001b\\377c\\032\\n\\177\\n\\033[0m\\n' > f; c r0; printf 'a\\001b\\377c\\032\\n\\177\\n\\033[0m\\nx\\n' > f; c r1; ",
                Call.of("f"), Call.of("-r", "0", "f")));
        SCENES.add(Scene.of("binx-nulstart", "printf '\\0\\n' > f; c r0; printf 'ok\\n' > f; c r1; printf 'ok\\n\\0' > g; c r2; printf 'ok\\n' > g; c r3; ",
                Call.of("f"), Call.of("-r", "0", "f"), Call.of("g"), Call.of("-r", "2", "g")));
        // AN-5 merge case: line origins of a merge result where only one parent is binary
        String binSide = "printf 'a\\nb\\nc\\n' > f; c r0; printf 'a\\n\\0\\nb\\nc\\nbin\\n' > f; c r1; at 0; printf 'a\\nb\\nc\\ntext\\n' > f; c r2; ";
        SCENES.add(Scene.of("binx-merge-p2", binSide + "hg merge -q -r 1 --tool :local >/dev/null 2>&1; printf 'a\\nb\\nc\\nbin\\ntext\\n' > f; hg resolve -q -m f; c m3; ",
                Call.of("f"), Call.of("-r", "1", "f"), Call.of("-a", "-r", "1", "f")));
        SCENES.add(Scene.of("binx-merge-p1", binSide + "at 1; hg merge -q -r 2 --tool :local >/dev/null 2>&1; printf 'a\\nb\\nc\\nbin\\ntext\\n' > f; hg resolve -q -m f; c m3; ",
                Call.of("f"), Call.of("-a", "f")));
        SCENES.add(Scene.of("empty", ": > e.txt; c r0; printf 'x\\n' > e.txt; c r1; : > e.txt; c r2; ",
                Call.of("e.txt"), Call.of("-r", "0", "e.txt"), Call.of("-r", "1", "e.txt")));
        SCENES.add(Scene.of("deleted", "printf 'x\\ny\\n' > e.txt; c r0; hg rm e.txt; c r1; ",
                Call.of("e.txt"), Call.of("-r", "0", "e.txt"), Call.of("-r", "1", "e.txt")));
        String ws = "printf 'a b\\nc  d\\ne\\n\\nf\\nx \\n' > f; c w0; printf 'a  b\\nc d\\n  e\\n\\n\\nf\\nx\\n' > f; c w1; "
                + "printf 'a b\\r\\nc d\\n  e\\n\\n\\n\\nf\\nx\\ny\\n' > f; c w2; ";
        List<Call> wsCalls = new ArrayList<>();
        for (String[] o : new String[][] {{}, {"-w"}, {"-b"}, {"-B"}, {"-Z"}, {"-w", "-B"}, {"-b", "-B", "-Z"}, {"-w", "-b", "-B", "-Z"}, {"-b", "-Z"},
                {"-w", "-Z"}, {"-B", "-Z"}}) {
            List<String> a = new ArrayList<>(List.of(o));
            a.add("f");
            wsCalls.add(new Call(a, false));
            List<String> a2 = new ArrayList<>(List.of(o));
            a2.addAll(List.of("-r", "1", "f"));
            wsCalls.add(new Call(a2, false));
        }
        SCENES.add(new Scene("ws", ws, wsCalls, List.of(), false));
        SCENES.add(Scene.of("blank-lines", "printf 'a\\n\\n\\nb\\n' > f; c w0; printf 'a\\n\\n\\n\\nb\\n' > f; c w1; printf 'a\\n\\nb\\n\\nc\\n' > f; c w2; ",
                Call.of("-B", "f"), Call.of("f"), Call.of("-B", "-w", "f"), Call.of("-B", "-r", "1", "f")));
        SCENES.add(Scene.of("errors", basic,
                Call.of("nofile"), Call.of("-r", "99", "f.txt"), Call.of("-r", "zzz", "f.txt"), Call.of("-r", "null", "f.txt"),
                Call.of("../x"), Call.of("-r", "-1", "f.txt")));
        SCENES.add(Scene.of("user", "printf 'a\\n' > z; hg commit -A -m x -u '홍길동 <h@x>' -d '-315619200 -32400' >/dev/null; "
                + "printf 'a\\nb\\n' > z; hg commit -m y -u 'Jo <jo@x>' -d '1577836800 18000' >/dev/null; "
                + "printf 'a\\nb\\nc\\n' > z; hg commit -m y -u 'nomail' -d '1577836800 -50400' >/dev/null; ",
                Call.of("z")));
        SCENES.add(Scene.of("copy-after-edit",
                "printf '1\\n2\\n3\\n4\\n5\\n' > f; c r0; hg cp f copy; printf '6\\n' >> copy; c r1; printf '1\\nX\\n3\\n4\\n5\\n' > f; c r2; ",
                Call.of("copy"), Call.of("f"), Call.of("--no-follow", "copy")));
        SCENES.add(Scene.of("copy-fork",
                "printf '1\\n2\\n3\\n4\\n5\\n' > f; c r0; hg cp f g; printf '1\\n2\\n3\\n4\\nG\\n' > g; c r1; at 0; printf 'F\\n2\\n3\\n4\\n5\\n' > f; c r2; "
                        + "mg 1; c m3; ",
                Call.of("g"), Call.of("f"), Call.of("-r", "1", "g")));
        SCENES.add(Scene.of("copy-both-sides",
                "printf '1\\n2\\n3\\n' > a; printf 'x\\ny\\nz\\n' > b; c r0; hg cp a c; printf '1\\n2\\n3\\nA\\n' > c; c r1; at 0; hg cp b c; printf 'x\\ny\\nz\\nB\\n' > c; c r2; "
                        + "hg merge -q -r 1 --tool internal:other >/dev/null 2>&1 || true; printf 'x\\ny\\nz\\nB\\nA\\n' > c; hg resolve -q -m c 2>/dev/null; c m3; ",
                Call.of("c"), Call.of("-r", "1", "c"), Call.of("-r", "2", "c"), Call.of("--no-follow", "c")));
        SCENES.add(Scene.of("copy-chain",
                "printf '1\\n2\\n3\\n' > a; c r0; hg cp a b; printf '1\\n2\\n3\\nB\\n' > b; c r1; hg mv b c; printf '0\\n1\\n2\\n3\\nB\\n' > c; c r2; hg cp c d; c r3; printf '1\\n2\\n3\\nB\\nD\\n' > d; c r4; ",
                Call.of("d"), Call.of("c"), Call.of("--no-follow", "d"), Call.of("-r", "2", "c"), Call.of("-r", "1", "b")));
        SCENES.add(Scene.of("same-content-two-branches",
                "printf 'p\\nq\\n' > f; c r0; at 0; printf 'p\\nq\\nsame\\n' > g; c r1; at 0; printf 'p\\nq\\nsame\\n' > g; c r2; mg 1; c m3; ",
                Call.of("g"), Call.of("-r", "1", "g"), Call.of("-r", "2", "g")));
        // Random histories: a small set of lines with many duplicates, with branches and merges
        for (int seed = 1; seed <= 24; seed++) {
            SCENES.add(new Scene("random-" + seed, randomScript(seed, false), List.of(), List.of("f"), false));
        }
        // Random histories where each line embeds the revision that created it: besides matching hg, every line origin must be the revision written in its text
        for (int seed = 1; seed <= 16; seed++) {
            SCENES.add(new Scene("unique-" + seed, randomScript(seed, true), List.of(), List.of("f"), true));
        }
    }

    private static String randomScript(int seed, boolean unique) {
        Random r = new Random(seed * 7919L);
        StringBuilder sb = new StringBuilder();
        int revs = 1;
        List<String> cur = new ArrayList<>();
        for (int i = 0; i < 6 + r.nextInt(5); i++) {
            cur.add(unique ? "t0_" + i : "L" + r.nextInt(5));
        }
        write(sb, cur);
        sb.append("c r0; ");
        List<List<String>> contents = new ArrayList<>();
        contents.add(new ArrayList<>(cur));
        int steps = 7 + r.nextInt(6);
        for (int s = 0; s < steps; s++) {
            int parent = r.nextInt(revs);
            if (r.nextInt(5) == 0 && revs > 2) {
                int other = r.nextInt(revs);
                sb.append("at ").append(parent).append("; mg ").append(other).append("; ");
                // The merge result either keeps the content hg chose or changes one line (a line is appended so the commit is never empty, since an unchanged commit would not be created)
                sb.append("printf '").append(unique ? "t" + revs + "_m" : "M" + s).append("\\n' >> f; c m").append(s).append("; ");
                contents.add(new ArrayList<>(contents.get(parent)));
                revs++;
                continue;
            }
            List<String> base = new ArrayList<>(contents.get(parent));
            int edits = 1 + r.nextInt(3);
            for (int e = 0; e < edits; e++) {
                int kind = r.nextInt(unique ? 3 : 4);
                int pos = base.isEmpty() ? 0 : r.nextInt(base.size());
                String fresh = unique ? "t" + revs + "_" + e : "L" + r.nextInt(5);
                if (kind == 0 || base.isEmpty()) {
                    base.add(pos, fresh);
                } else if (kind == 1) {
                    base.remove(pos);
                } else if (kind == 2) {
                    base.set(pos, fresh);
                } else {
                    base.add(pos, base.get(r.nextInt(base.size())));
                }
            }
            if (unique || base.equals(contents.get(parent))) {
                base.add(unique ? "t" + revs + "_z" : "T" + s);
            }
            sb.append("at ").append(parent).append("; ");
            write(sb, base);
            sb.append("c e").append(s).append("; ");
            contents.add(base);
            revs++;
        }
        return sb.toString();
    }

    private static void write(StringBuilder sb, List<String> lines) {
        sb.append("printf '");
        for (String l : lines) {
            sb.append(l).append("\\n");
        }
        sb.append("' > f; ");
    }

    // ------------------------------------------------------------------ real hg

    private static List<Call> callsFor(Scene s, List<Integer> revs) {
        List<Call> calls = new ArrayList<>(s.calls());
        for (int r : revs) {
            for (String f : s.everyRev()) {
                calls.add(Call.of("-r", String.valueOf(r), f));
                calls.add(Call.of("-r", String.valueOf(r), "-w", f));
                calls.add(Call.of("-r", String.valueOf(r), "--no-follow", f));
            }
        }
        return calls;
    }

    private static String fullScript(Scene s) {
        return "set -e\nmkdir -p \"$D/repo\"; cd \"$D/repo\"\n" + PRELUDE + s.script() + "\n";
    }

    private record Out(int rc, String out, String err) {}

    private static Out hgRun(String hgBin, Path cwd, List<String> args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$0\" \"$@\"", hgBin));
        cmd.addAll(args);
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(cwd.toFile());
        pb.environment().put("HGRCPATH", "");
        pb.environment().put("HGPLAIN", "1");
        pb.environment().put("LC_ALL", "C.UTF-8");
        pb.environment().put("HGUSER", "t");
        Path err = Files.createTempFile(cwd.getParent(), "err", ".txt");
        pb.redirectError(err.toFile());
        Process p = pb.start();
        byte[] o = p.getInputStream().readAllBytes();
        assertThat(p.waitFor(120, TimeUnit.SECONDS)).isTrue();
        String e = Files.readString(err, StandardCharsets.UTF_8);
        Files.delete(err);
        return new Out(p.exitValue(), new String(o, StandardCharsets.UTF_8), e);
    }

    private static Map<String, Object> runLive(Scene s, String hgBin) throws Exception {
        Path dir = SafeFiles.newTempDir("an");
        try {
            ProcessBuilder pb = new ProcessBuilder("bash", "-c", fullScript(s)).redirectErrorStream(true);
            pb.environment().put("D", dir.toString());
            pb.environment().put("HGBIN", hgBin);
            Process p = pb.start();
            String log = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(p.waitFor()).as("대본 %s: %s", s.name(), log).isZero();
            Path repo = dir.resolve("repo");
            List<Integer> revs = new ArrayList<>();
            for (String l : hgRun(hgBin, repo, List.of("log", "-T", "{rev}\n")).out().split("\n")) {
                if (!l.isBlank()) {
                    revs.add(Integer.parseInt(l.trim()));
                }
            }
            List<Object> calls = new ArrayList<>();
            for (Call c : callsFor(s, revs)) {
                List<String> args = new ArrayList<>(List.of("annotate", "-T", "json", "-nucdlf"));
                args.addAll(c.args());
                Out o = hgRun(hgBin, repo, args);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("args", new ArrayList<Object>(c.args()));
                m.put("folder", c.folder());
                m.put("code", (long) o.rc());
                m.put("out", o.rc() == 0 ? o.out() : "");
                calls.add(m);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("repo", HgRecording.snapshotRepo(repo));
            data.put("calls", calls);
            return data;
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    // ------------------------------------------------------------------ comparison with this library

    private static AnnotatedFile ours(Hg hg, List<String> args) throws Exception {
        AnnotateCommand c = hg.annotate();
        String path = null;
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            switch (a) {
                case "-r" -> c.setRevision(new RevisionSelector.Any(args.get(++i)));
                case "--no-follow" -> c.setFollowCopies(false);
                case "-a" -> c.setTreatAsText(true);
                case "-w" -> c.setIgnoreAllSpace(true);
                case "-b" -> c.setIgnoreSpaceChange(true);
                case "-B" -> c.setIgnoreBlankLines(true);
                case "-Z" -> c.setIgnoreSpaceAtEol(true);
                default -> path = a;
            }
        }
        if (!args.contains("-r")) {
            c.setRevision(new RevisionSelector.Any("tip"));
        }
        return c.setPath(path).call();
    }

    private static String describe(AnnotatedFile f) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < f.lineCount(); i++) {
            var o = f.origin(i);
            sb.append(o.rev()).append(':').append(o.path()).append(':').append(f.originLine(i)).append(' ');
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static String check(List<String> args, boolean folder, boolean unique, long code, String out, Hg hg) throws Exception {
        String label = String.join(" ", args);
        if (folder) {
            try {
                ours(hg, args);
                return label + ": 폴더인데 거절하지 않음";
            } catch (HgLookupException e) {
                return e.kind() == HgErrorKind.NOT_A_FILE ? null : label + ": 폴더 오류 종류 " + e.kind();
            }
        }
        if (code != 0) {
            try {
                AnnotatedFile f = ours(hg, args);
                return label + ": hg 는 오류(" + code + ")인데 성공 " + describe(f);
            } catch (HgLookupException e) {
                return e.kind() == HgErrorKind.UNKNOWN ? null : label + ": 오류 종류 " + e.kind();
            }
        }
        AnnotatedFile f;
        try {
            f = ours(hg, args);
        } catch (Exception e) {
            return label + ": hg 는 성공인데 " + e;
        }
        List<Object> top = Json.list(Json.parse(out));
        Map<String, Object> entry = Json.map(top.get(0));
        Object lines = entry.get("lines");
        if (lines == null) {
            boolean wantBinary = !args.contains("-a");
            if (f.lineCount() != 0) {
                return label + ": hg 는 줄 없음, 우리는 " + f.lineCount() + "줄";
            }
            return f.isBinary() || !wantBinary || f.lineCount() == 0 ? null : label + ": 이진 판정이 다름";
        }
        List<Object> want = Json.list(lines);
        if (want.size() != f.lineCount()) {
            return label + ": 줄 수 hg " + want.size() + " 우리 " + f.lineCount();
        }
        if (f.isBinary()) {
            return label + ": hg 는 줄을 냈는데 우리는 이진";
        }
        for (int i = 0; i < want.size(); i++) {
            Map<String, Object> w = Json.map(want.get(i));
            var o = f.origin(i);
            List<Object> date = Json.list(w.get("date"));
            String got = new String(f.lineBytes(i), StandardCharsets.UTF_8) + "|" + o.node().toHex() + "|" + o.rev() + "|" + o.author() + "|"
                    + o.path() + "|" + f.originLine(i) + "|" + o.date().toEpochSecond() + "|" + (-o.date().getOffset().getTotalSeconds());
            String exp = Json.str(w.get("line")) + "|" + Json.str(w.get("node")) + "|" + Json.num(w.get("rev")) + "|" + Json.str(w.get("user")) + "|"
                    + Json.str(w.get("path")) + "|" + Json.num(w.get("lineno")) + "|" + Json.num(date.get(0)) + "|" + Json.num(date.get(1));
            if (!got.equals(exp)) {
                return label + ": 줄 " + (i + 1) + " 우리 [" + got.replace("\n", "\\n") + "] hg [" + exp.replace("\n", "\\n") + "]";
            }
        }
        assertThat(f.isBinary()).isFalse();
        if (unique) {
            // Each line text embeds the revision that created it, so every line origin must be that revision
            for (int i = 0; i < f.lineCount(); i++) {
                java.util.regex.Matcher mt = java.util.regex.Pattern.compile("^t(\\d+)_").matcher(new String(f.lineBytes(i), StandardCharsets.UTF_8));
                if (!mt.find() || f.origin(i).rev() != Integer.parseInt(mt.group(1))) {
                    return label + ": 줄 " + (i + 1) + " 의 기원 개정 " + f.origin(i).rev() + " 가 글이 말하는 개정과 다름 " + describe(f);
                }
            }
        }
        return null;
    }

    private void runAgainst(String hgBin) throws Exception {
        HgRecording rec = HgRecording.open("annotate-hg", hgBin);
        assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        List<String> bad = new ArrayList<>();
        String only = System.getenv("ANNOTATE_ONLY");
        int compared = 0;
        for (Scene s : SCENES) {
            if (only != null && !s.name().contains(only)) {
                continue;
            }
            Map<String, Object> data = rec.obtain(s.name(), fullScript(s) + callsFor(s, List.of(0, 1, 2)), () -> runLive(s, hgBin));
            Path dir = SafeFiles.newTempDir("an");
            try {
                Path repo = dir.resolve("repo");
                HgRecording.restoreRepo(Json.map(data.get("repo")), repo);
                try (Hg hg = Hg.open(repo)) {
                    for (Object o : Json.list(data.get("calls"))) {
                        Map<String, Object> m = Json.map(o);
                        List<String> args = new ArrayList<>();
                        for (Object a : Json.list(m.get("args"))) {
                            args.add(Json.str(a));
                        }
                        String msg = check(args, Boolean.TRUE.equals(m.get("folder")), s.unique(), Json.num(m.get("code")), Json.str(m.get("out")), hg);
                        compared++;
                        if (msg != null) {
                            bad.add(s.name() + " " + msg);
                        }
                    }
                }
            } finally {
                SafeFiles.deleteTree(dir);
            }
        }
        rec.flush(only == null);
        System.out.println(rec.summary() + " 호출 " + compared);
        rec.notices().forEach(System.out::println);
        assertThat(bad).as("실제 hg 와 다른 호출").isEmpty();
        assertThat(rec.mismatches()).as("녹화와 실제 hg 가 다른 장면").isEmpty();
    }

    @Test
    void 장면마다_표준판_hg_와_같다() throws Exception {
        runAgainst("/usr/bin/hg");
    }

    @Test
    void 장면마다_Rust_판_hg_와_같다() throws Exception {
        runAgainst(RUST);
    }

    @SuppressWarnings("unused")
    private static OffsetDateTime unused;
}
