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
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.model.ConflictedFile;
import io.github.search5.hg4j.model.GraftOutcome;
import io.github.search5.hg4j.model.MergeOutcome;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Compares merges and grafts of random scenes with real hg: on top of a criss-cross with two bases they mix long name chains
 * (renames, copies and folder moves over several commits), executable bits, symlinks and deletions. The default seeds are 0 to 19 and
 * can be extended with {@code mergechain.from} and {@code mergechain.count} (through the environment variable {@code JAVA_TOOL_OPTIONS};
 * add {@code --rerun} to gradle to run again). Separately, it checks that an edit present only on a head does not silently disappear from the result.
 */
@Tag("slow")
class MergeChainRandomHgTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
    private static final Pattern TOKEN = Pattern.compile("T[xy][0-9]+Z");

    private static final String PRELUDE = """
            export HGRCPATH=/dev/null HGUSER='t <t@x>' LC_ALL=C.UTF-8 HGPLAIN=1 HGEDITOR=true
            hg() { (ulimit -v 4000000; command timeout 60 "${MERGECHAIN_HG:-/usr/bin/hg}" "$@"); }
            text() { for i in 0 1 2 3 4 5 6 7 8 9 10 11; do echo "line $i"; done; }
            c() { hg commit -A -m "$1" -d "0 0" >/dev/null; }
            node() { hg log -r . -T '{node}'; }
            hg init . --config format.use-persistent-nodemap=false
            mkdir -p d; for f in a b d/c; do text > $f; sed -i "s|line 3|$f|" $f; done; chmod +x b; ln -s target l; c base
            """;

    private static final String[] FILES = {"a", "b", "d/c", "l", "n", "m", "k", "e/c", "f/c", "d/n"};

    /** One operation on a file that exists now (chosen in the shell). */
    private static String op(Random r, String side, int line, int[] token) {
        String pick = "p=$(hg files | grep -v '^mark' | sed -n \"$(( " + r.nextInt(1000) + " % $(hg files | grep -vc '^mark') + 1 ))p\"); ";
        String to = FILES[r.nextInt(FILES.length)];
        String free = "if [ ! -e " + to + " -a ! -L " + to + " ]; then mkdir -p $(dirname " + to + "); ";
        return switch (r.nextInt(12)) {
            case 0, 1, 2 -> pick + free + "hg mv -q $p " + to + "; fi";
            case 3 -> pick + free + "hg cp -q $p " + to + "; fi";
            case 4 -> pick + "[ -L $p ] || sed -i 's/line " + line + "$/T" + side + token[0]++ + "Z/' $p";
            case 5 -> pick + "[ -L $p ] || echo T" + side + token[0]++ + "Z >> $p";
            case 6 -> pick + "[ -L $p ] || { [ -x $p ] && chmod -x $p || chmod +x $p; }";
            case 7 -> pick + "rm $p; ln -s t" + r.nextInt(2) + " $p";
            case 8 -> pick + "hg rm -q -f $p";
            case 9 -> "if [ -d d -a ! -e e ]; then hg mv -q d e; fi";
            case 10 -> "if [ -d e -a ! -e f ]; then hg mv -q e f; fi";
            default -> free + "text > " + to + "; fi";
        };
    }

    private static String side(Random r, String side, int line, int[] token) {
        StringBuilder sb = new StringBuilder();
        int commits = 1 + r.nextInt(3);
        for (int k = 0; k < commits; k++) {
            for (int i = 1 + r.nextInt(2); i > 0; i--) {
                sb.append(op(r, side, line, token)).append('\n');
            }
            sb.append("echo ").append(side).append(k).append(" > mark-").append(side).append("; c ").append(side).append('\n');
        }
        return sb.toString();
    }

    private static String mergeCommit(String from, String other, String name) {
        return "hg up -q -C " + from + "; hg merge -q --tool :local " + other + " >/dev/null 2>&1 </dev/null || true; "
                + "hg resolve -q -m --all >/dev/null 2>&1 || true; c " + name + "\n";
    }

    private static String script(int seed, boolean graft) {
        Random r = new Random(5220L + seed);
        int[] token = {0};
        StringBuilder sb = new StringBuilder(PRELUDE).append("B=$(node)\n");
        sb.append(side(r, "l", 1, token)).append("L=$(node); hg up -q -C $B\n");
        sb.append(side(r, "r", 9, token)).append("R=$(node)\n");
        sb.append(mergeCommit("$L", "$R", "m1")).append(side(r, "x", 0, token)).append("X=$(node)\n");
        sb.append(mergeCommit("$R", "$L", "m2")).append(side(r, "y", 11, token)).append("Y=$(node)\n");
        sb.append("echo $X $Y $L $R > ../heads\n");
        // the text of the two bases (to single out an edit that exists only on a head)
        sb.append("for n in $L $R; do for f in $(hg files -r $n); do hg cat -r $n $f; done; done > ../basetext\n");
        sb.append("for f in $(hg files -r $Y); do hg cat -r $Y $f; done > ../ytext\n");
        sb.append("for f in $(hg files -r $X); do hg cat -r $X $f; done > ../xtext\n");
        sb.append("cp -a . ../hg; cd ../hg; hg up -q -C $X\n");
        if (graft) {
            sb.append("""
                    if hg graft --tool :merge3 -r $Y >../merge.out 2>&1 </dev/null; then
                      if [ "$(hg log -r . -T '{node}')" = "$(cd ../r; hg log -r tip -T '{node}')" ]; then echo none > ../state; else echo ok > ../state; fi
                      hg manifest -r . --debug > ../manifest
                    else hg resolve -l > ../res 2>&1 || true; if grep -q '^U ' ../res; then echo conflict > ../state; else echo abort > ../state; fi
                    fi
                    """.replace("$(cd ../r; hg log -r tip -T '{node}')", "$X"));
        } else {
            sb.append("""
                    hg merge -r $Y >../merge.out 2>&1 </dev/null || true
                    hg resolve -l > ../res 2>&1 || true
                    if grep -q '^abort:' ../merge.out; then echo abort > ../state
                    elif grep -q '^U ' ../res; then echo conflict > ../state
                    else echo ok > ../state; hg commit -m m -d '0 0' >/dev/null 2>&1 || echo nocommit > ../state; hg manifest -r tip --debug > ../manifest
                    fi
                    """);
        }
        return sb.toString();
    }

    /** Criss-cross with four bases: two heads that merged four branches in opposite orders. */
    private static String fourBases(int seed) {
        Random r = new Random(13403L + seed);
        int[] token = {0};
        StringBuilder sb = new StringBuilder(PRELUDE).append("B=$(node)\n");
        for (int k = 1; k <= 4; k++) {
            sb.append("hg up -q -C $B\n").append(op(r, "l", k * 2, token)).append("\necho ").append(k).append(" > mark-l").append(k)
                    .append("; c l").append(k).append("\nL").append(k).append("=$(node)\n");
        }
        sb.append(mergeCommit("$L1", "$L2", "a2")).append(mergeCommit(".", "$L3", "a3")).append(mergeCommit(".", "$L4", "a4"));
        sb.append(side(r, "x", 0, token)).append("X=$(node)\n");
        sb.append(mergeCommit("$L4", "$L3", "b3")).append(mergeCommit(".", "$L2", "b2")).append(mergeCommit(".", "$L1", "b1"));
        sb.append(side(r, "y", 11, token)).append("Y=$(node)\n");
        sb.append("echo $X $Y > ../heads\n");
        sb.append("for n in $L1 $L2 $L3 $L4; do for f in $(hg files -r $n); do hg cat -r $n $f; done; done > ../basetext\n");
        String full = script(0, false);
        return sb.append(full.substring(full.indexOf("for f in $(hg files -r $Y)"))).toString();
    }

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static String hg(Path dir, String... args) throws Exception {
        return io.github.search5.hg4j.internal.TestHg.run(dir, args).out();
    }

    private static TreeSet<String> tokens(Path file) throws Exception {
        return tokens(Files.readString(file, StandardCharsets.UTF_8));
    }

    private static TreeSet<String> tokens(String text) {
        TreeSet<String> out = new TreeSet<>();
        Matcher m = TOKEN.matcher(text);
        while (m.find()) {
            out.add(m.group());
        }
        return out;
    }

    private static String textOf(Path dir, String node) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (String f : hg(dir, "files", "-r", node).split("\n")) {
            if (!f.isBlank()) {
                sb.append(hg(dir, "cat", "-r", node, f)).append('\n');
            }
        }
        return sb.toString();
    }

    /** The description if they differ, {@code null} if equal. When an edit disappears, a line starting with "LOST" is added. */
    private static String compare(int seed, boolean graft) throws Exception {
        return compare(script(seed, graft), seed, graft);
    }

    private static String compare(String script, int seed, boolean graft) throws Exception {
        Path work = SafeFiles.newTempDir("mchain");
        try {
            Path dir = Files.createDirectories(work.resolve("r"));
            Process p = new ProcessBuilder("bash", "-c", script).directory(dir.toFile()).redirectErrorStream(true).start();
            String log = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(p.waitFor()).as("seed %s: %s", seed, log).isZero();
            String[] heads = Files.readString(work.resolve("heads")).trim().split(" ");
            String state = Files.readString(work.resolve("state")).trim();
            NodeId x = NodeId.fromHex(heads[0]);
            NodeId y = NodeId.fromHex(heads[1]);
            NodeId result = null;
            TreeSet<String> conflicts = null;
            String other;
            try (Hg h = Hg.open(dir, options())) {
                if (graft) {
                    GraftOutcome out = h.graft().setDestination(x).setSources(List.of(y)).setUser(USER).setDate(WHEN).call();
                    if (out instanceof GraftOutcome.Conflicted c) {
                        conflicts = new TreeSet<>();
                        for (ConflictedFile f : c.files()) {
                            conflicts.add(f.path());
                        }
                    } else if (out instanceof GraftOutcome.Applied a && a.steps().get(0).result() != null) {
                        result = a.steps().get(0).result();
                    }
                    other = out.getClass().getSimpleName();
                } else {
                    MergeOutcome out = h.merge().setP1(x).setP2(y).setUser(USER).setMessage("m").setDate(WHEN).call();
                    if (out instanceof MergeOutcome.Conflicted c) {
                        conflicts = new TreeSet<>();
                        for (ConflictedFile f : c.files()) {
                            conflicts.add(f.path());
                        }
                    } else if (out instanceof MergeOutcome.Created m) {
                        result = m.node();
                    }
                    other = out.getClass().getSimpleName();
                }
            }
            String lost = "";
            if (result != null && !graft) {
                TreeSet<String> fresh = tokens(work.resolve("xtext"));
                fresh.addAll(tokens(work.resolve("ytext")));
                fresh.removeAll(tokens(work.resolve("basetext")));
                fresh.removeAll(tokens(textOf(dir, result.toHex())));
                if (!fresh.isEmpty()) {
                    lost = "LOST " + fresh + " ";
                }
            }
            String diff = null;
            if (state.equals("conflict")) {
                TreeSet<String> want = new TreeSet<>();
                Files.readAllLines(work.resolve("res")).stream().filter(l -> l.startsWith("U ")).forEach(l -> want.add(l.substring(2)));
                if (!want.equals(conflicts)) {
                    diff = "충돌 " + (conflicts == null ? other : conflicts) + " hg " + want;
                }
            } else if (state.equals("abort")) {
                diff = conflicts != null ? null : "hg 중단, 우리 " + other;
            } else if (state.equals("ok")) {
                if (result == null) {
                    diff = "hg 성공, 우리 " + other + " " + conflicts;
                } else {
                    String want = Files.readString(work.resolve("manifest"));
                    String got = hg(dir, "manifest", "-r", result.toHex(), "--debug");
                    diff = got.equals(want) ? null : "manifest 다름\n우리:\n" + got + "hg:\n" + want;
                }
            }
            if (!lost.isEmpty() || diff != null) {
                return lost + state + " " + (diff == null ? "(hg 와 같음)" : diff);
            }
            return null;
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static void run(boolean graft) throws Exception {
        assumeTrue(io.github.search5.hg4j.internal.TestHg.available());
        List<String> bad = new ArrayList<>();
        int count = Integer.getInteger("mergechain.count", 20);
        for (int seed = Integer.getInteger("mergechain.from", 0); seed < count; seed++) {
            String d = compare(seed, graft);
            // [hg defect, not followed] S13 R-12a: in seed 17 ours moves b to n, theirs only changes the executable flag of b, and n exists on both sides
            if (seed == 17) {
                assertThat(d).as("저쪽의 표시 변경은 b 의 충돌로 드러난다").contains("충돌 [b, ");
                continue;
            }
            if (d != null) {
                bad.add("seed " + seed + (graft ? " graft: " : " merge: ") + d);
            }
        }
        assertThat(bad).as(bad.size() + "건 다름").isEmpty();
    }

    /**
     * Of the two bases, the one that has the new name {@code b} has a history that comes from the old name {@code a}; one head
     * returns to the old name or moves to another name while the other head edits {@code b}. Both directions.
     */
    @Test
    void 기준이_둘인_옛_이름으로의_병합() throws Exception {
        assumeTrue(io.github.search5.hg4j.internal.TestHg.available());
        String keep = "hg mv -q a b; c p\nP=$(node); hg up -q -C $B; echo f > f; c q\nQ=$(node)\n";
        String edited = "hg mv -q a b; c p\nP=$(node); hg up -q -C $B; sed -i 's/line 5$/Q/' a; c q\nQ=$(node)\n";
        String forked = "hg mv -q a b; c p\nP=$(node); hg up -q -C $B; hg mv -q a k; c q\nQ=$(node)\n";
        String[][] shapes = {{keep, "hg mv -q b a"}, {keep, "hg mv -q b z"}, {keep, "hg cp -q b a; hg rm -q b"}, {keep, "hg rm -q b; text > a"},
            {edited, "[ -e b ] && hg mv -q -f b a"}, {edited, "[ -e a ] && hg rm -q a; [ -e b ] && hg mv -q b z"}, {forked, "hg rm -q b"},
            {forked, "hg mv -q b a"}, {forked, "hg mv -q b z"}};
        List<String> bad = new ArrayList<>();
        for (int i = 0; i < shapes.length; i++) {
            for (boolean forward : new boolean[] {true, false}) {
                String script = PRELUDE + "B=$(node)\n" + shapes[i][0] + mergeCommit("$P", "$Q", "m1") + shapes[i][1]
                        + "; echo x > mark-x; c x\nX=$(node)\n" + mergeCommit("$Q", "$P", "m2")
                        + "sed -i 's/line 9$/Ty1Z/' b; echo y > mark-y; c y\nY=$(node)\n"
                        + script(0, false).substring(script(0, false).indexOf("echo $X $Y $L $R"))
                                .replace("$L $R", "$P $Q").replace("$L", "$P").replace("$R", "$Q");
                if (!forward) {
                    script = script.replace("echo $X $Y $P $Q > ../heads", "T=$X; X=$Y; Y=$T; echo $X $Y $P $Q > ../heads");
                }
                String d = compare(script, i, false);
                if (d != null) {
                    bad.add("shape " + i + (forward ? " forward: " : " backward: ") + d);
                }
            }
        }
        assertThat(bad).as(bad.size() + "건 다름").isEmpty();
    }

    /**
     * S13 R-21c (minimal scene of seed 101): in one base ours' new file {@code d/n} follows theirs' folder move to {@code e/n}, and in the
     * other base theirs' edit of {@code e/c} enters the merge of {@code d/n}. hg aborts. Regardless of the merge direction and the order of the base nodes it is a conflict and the repository stays as it was.
     */
    @Test
    void 폴더_이동과_이름_따라가기가_부딪치면_충돌이다() throws Exception {
        assumeTrue(io.github.search5.hg4j.internal.TestHg.available());
        for (String salt : new String[] {"1", "2"}) {
            Path work = SafeFiles.newTempDir("mchain101");
            try {
                Path dir = Files.createDirectories(work.resolve("r"));
                String script = PRELUDE + "B=$(node)\necho l > ml; c l" + salt
                        + "\nL=$(node); hg up -q -C $B\nhg mv -q d e; c r\nR=$(node)\n"
                        + mergeCommit("$L", "$R", "m1") + "mkdir -p d; hg mv -q e/c d/n; c x\nX=$(node)\n"
                        + mergeCommit("$R", "$L", "m2") + "sed -i 's/line 11$/Ty1Z/' e/c; c y\nY=$(node)\necho $X $Y > ../heads\n";
                Process p = new ProcessBuilder("bash", "-c", script).directory(dir.toFile()).redirectErrorStream(true).start();
                String log = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertThat(p.waitFor()).as(log).isZero();
                String[] heads = Files.readString(work.resolve("heads")).trim().split(" ");
                for (boolean forward : new boolean[] {true, false}) {
                    try (Hg h = Hg.open(dir, options())) {
                        MergeOutcome out = h.merge().setP1(NodeId.fromHex(heads[forward ? 0 : 1])).setP2(NodeId.fromHex(heads[forward ? 1 : 0]))
                                .setUser(USER).setMessage("m").setDate(WHEN).call();
                        assertThat(out).as("salt %s forward %s", salt, forward).isInstanceOf(MergeOutcome.Conflicted.class);
                        assertThat(((MergeOutcome.Conflicted) out).files()).extracting(ConflictedFile::path).containsExactly("e/c");
                    }
                }
                assertThat(hg(dir, "log", "-r", "all()", "-T", "x")).hasSize(7);
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    /** The three bases of S13 R-21c: two heads that merged three branches in different orders. hg aborts in one direction. */
    @Test
    void 기준이_셋이어도_폴더_이동과_이름_따라가기가_부딪치면_충돌이다() throws Exception {
        assumeTrue(io.github.search5.hg4j.internal.TestHg.available());
        for (String salt : new String[] {"1", "2", "3"}) {
            Path work = SafeFiles.newTempDir("mchain101b");
            try {
                Path dir = Files.createDirectories(work.resolve("r"));
                String script = PRELUDE + "B=$(node)\necho l > ml; c l" + salt + "\nL=$(node); hg up -q -C $B\nhg mv -q d e; c r" + salt
                        + "\nR=$(node); hg up -q -C $B\necho s > ms; c s" + salt + "\nS=$(node)\n"
                        + mergeCommit("$L", "$R", "a1") + mergeCommit(".", "$S", "a2") + "mkdir -p d; hg mv -q e/c d/n; c x\nX=$(node)\n"
                        + mergeCommit("$S", "$R", "b1") + mergeCommit(".", "$L", "b2")
                        + "sed -i 's/line 11$/Ty1Z/' e/c; c y\nY=$(node)\necho $X $Y > ../heads\n";
                Process p = new ProcessBuilder("bash", "-c", script).directory(dir.toFile()).redirectErrorStream(true).start();
                String log = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertThat(p.waitFor()).as(log).isZero();
                String[] heads = Files.readString(work.resolve("heads")).trim().split(" ");
                assertThat(hg(dir, "log", "-r", "heads(::" + heads[0] + " and ::" + heads[1] + ")", "-T", "x")).hasSize(3);
                for (boolean forward : new boolean[] {true, false}) {
                    try (Hg h = Hg.open(dir, options())) {
                        MergeOutcome out = h.merge().setP1(NodeId.fromHex(heads[forward ? 0 : 1])).setP2(NodeId.fromHex(heads[forward ? 1 : 0]))
                                .setUser(USER).setMessage("m").setDate(WHEN).call();
                        assertThat(out).as("salt %s forward %s", salt, forward).isInstanceOf(MergeOutcome.Conflicted.class);
                        assertThat(((MergeOutcome.Conflicted) out).files()).extracting(ConflictedFile::path).containsExactly("e/c");
                    }
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    /** S13 R-2b (cause of seeds 115 and 159): even when the other side puts the source back through another name it is the same file, so the edit follows to ours' new name. */
    @Test
    void 되돌아온_이름의_수정은_새_이름으로_따라간다() throws Exception {
        assumeTrue(io.github.search5.hg4j.internal.TestHg.available());
        String edit = "sed -i 's/line 9$/Ty1Z/' a; c e\n";
        String round = "hg mv -q a n; c t1\nhg mv -q n a; c t2\n";
        // reverting to an old revision (rewriting an ancestor revision of the filelog) is also an edit of the same file
        String revert = "hg up -q -C $B; hg revert -q -r $O a; c rv\n";
        String readd = "hg rm -q a; c r1\nhg cat -r $O a > a; c r2\n";
        List<String> bad = new ArrayList<>();
        for (String theirs : new String[] {edit + round, round + edit, revert, readd}) {
            for (boolean forward : new boolean[] {true, false}) {
                String tail = script(0, false).substring(script(0, false).indexOf("echo $X $Y $L $R"));
                String text = PRELUDE + "O=$(node); sed -i 's/line 7$/V2/' a; c v2\nB=$(node)\nL=$B; R=$B\nhg mv -q a k; c x\nX=$(node)\nhg up -q -C $B\n" + theirs + "Y=$(node)\n"
                        + (forward ? "" : "T=$X; X=$Y; Y=$T\n") + tail;
                String d = compare(text, 0, false);
                if (d != null) {
                    bad.add((forward ? "forward: " : "backward: ") + d);
                }
            }
        }
        assertThat(bad).as(bad.size() + "건 다름").isEmpty();
    }

    /**
     * S13 A-11a (minimal scene of seeds 163 and 198): in one base ours renames and theirs leaves it as is (left deleted), in the other base it is ours' delete versus theirs' edit, which is left deleted.
     * Theirs' text has already been received by ours' new name, so nothing is lost. It does not depend on the base node order.
     */
    @Test
    void 이쪽이_옮기고_저쪽이_그대로인_기준이_있으면_옛_이름은_지운_채다() throws Exception {
        assumeTrue(io.github.search5.hg4j.internal.TestHg.available());
        List<String> bad = new ArrayList<>();
        for (int salt = 1; salt <= 6; salt++) {
            String tail = script(0, false).substring(script(0, false).indexOf("echo $X $Y $L $R"));
            String text = PRELUDE + "B=$(node)\necho l > ml; c l" + salt + "\nL=$(node); hg up -q -C $B\n"
                    + "hg rm -q b; c r0; echo Tr1Z > b; c r1\nR=$(node)\n"
                    + mergeCommit("$L", "$R", "m1") + "hg mv -q b k; c x\nX=$(node)\n"
                    + mergeCommit("$R", "$L", "m2") + "echo y > my; c y\nY=$(node)\n" + tail;
            String d = compare(text, salt, false);
            if (d != null) {
                bad.add("salt " + salt + ": " + d);
            }
            // in the opposite direction hg's answer depends on the node order (a deletion or a conflict) while ours is always a conflict
            String back = compare(text.replace("echo $X $Y $L $R > ../heads", "T=$X; X=$Y; Y=$T; echo $X $Y $L $R > ../heads"), salt, false);
            if (back != null && !back.endsWith("Conflicted [b]")) {
                bad.add("salt " + salt + " backward: " + back);
            }
        }
        assertThat(bad).as(bad.size() + "건 다름").isEmpty();
    }

    /**
     * A source with diverged copies and a flag change, a source turned into a symlink, and a folder move that also renamed
     * subfolders and files. In the direction in which ours moved, hg silently drops theirs' change (S13 R-12a, not followed) and
     * ours is a delete-vs-modify conflict (the shapes where our conflict is null equal hg in this direction too).
     * The opposite direction equals hg. One base and two bases.
     */
    @Test
    void 옮긴_원본을_저쪽이_바꾼_모양은_말없이_버리지_않는다() throws Exception {
        assumeTrue(io.github.search5.hg4j.internal.TestHg.available());
        String edit = "sed -i 's/line 5$/Ty1Z/' ";
        // {setup, ours, theirs, our conflict in the direction in which ours moved (null means same as hg)}
        String[][] shapes = {
            {"", "hg mv -q a n", "hg cp -q a m; chmod +x a", null},
            {"", "hg mv -q a n", "hg cp -q a m; chmod +x a; echo z > n", "[a, n]"},
            {"", "hg mv -q a n", "rm a; ln -s Ty1Z a; echo z > n", "[a]"},
            {"", "hg mv -q a n", "hg cp -q a m; rm a; ln -s Ty1Z a", null},
            {"mkdir -p d/s; text > d/s/p; c s", "hg mv -q d e", edit + "d/s/p; mkdir -p e/s; echo z > e/s/p", "[d/s/p]"},
            {"", "mkdir -p e; hg mv -q d/c e/q", edit + "d/c; mkdir -p e; echo z > e/q", "[d/c]"},
            {"text > d/p; c s", "mkdir e; hg mv -q d/c e/c2; hg mv -q d/p e/p", edit + "d/p; mkdir -p e; echo z > e/p", "[d/p]"},
            // seed 261: theirs deletes a and recreates it as an unrelated new file, and the text of n equals that file. a is a delete-vs-modify conflict (same as hg)
            {"", "hg mv -q a n", "hg rm -q a; c r; echo Ty1Z > a; echo Ty1Z > n", null}};
        String tail = script(0, false).substring(script(0, false).indexOf("echo $X $Y $L $R"));
        List<String> bad = new ArrayList<>();
        for (int i = 0; i < shapes.length; i++) {
            for (int bases = 1; bases <= 2; bases++) {
                for (boolean forward : new boolean[] {true, false}) {
                    String[] sh = shapes[i];
                    String text = PRELUDE + sh[0] + "\nB=$(node)\n" + (bases == 1
                            ? "L=$B; R=$B\n" + sh[1] + "; c x\nX=$(node); hg up -q -C $B\n" + sh[2] + "; c y\nY=$(node)\n"
                            : "echo l > ml; c l; L=$(node); hg up -q -C $B; echo r > mr; c r; R=$(node)\n" + mergeCommit("$L", "$R", "m1")
                                    + sh[1] + "; c x\nX=$(node)\n" + mergeCommit("$R", "$L", "m2") + sh[2] + "; c y\nY=$(node)\n")
                            + (forward ? "" : "T=$X; X=$Y; Y=$T\n") + tail;
                    String d = compare(text, i, false);
                    String want = forward ? sh[3] : null;
                    if (want == null ? d != null : d == null || !(d.endsWith("Conflicted " + want) || d.contains("충돌 " + want + " hg "))) {
                        bad.add("shape " + i + " bases " + bases + (forward ? " forward: " : " backward: ") + d);
                    }
                }
            }
        }
        assertThat(bad).as(bad.size() + "건 다름").isEmpty();
    }

    /** The graft of S13 R-2b: even when an edit on a name that came back is transplanted, the new name receives it as in hg. */
    @Test
    void 되돌아온_이름의_고침을_graft_해도_새_이름이_받는다() throws Exception {
        assumeTrue(io.github.search5.hg4j.internal.TestHg.available());
        String full = script(0, true);
        String tail = full.substring(full.indexOf("echo $X $Y $L $R"));
        String text = PRELUDE + "B=$(node)\nL=$B; R=$B\nhg mv -q a k; c x\nX=$(node)\nhg up -q -C $B\n"
                + "hg mv -q a n; c t1\nhg mv -q n a; c t2\nsed -i 's/line 9$/Ty1Z/' a; c e\nY=$(node)\n" + tail;
        assertThat(compare(text, 0, true)).isNull();
    }

    /**
     * S13 R-2c (minimal scene of seeds 42 and 44): the copy chain of a graft stops at the nearest source name for which the other side's tree has the same file.
     * Going further back would either merge into {@code a} leaving the destination's {@code e/c} aside (42), or mix the {@code a} that the source added separately into the destination's rename (44).
     */
    @Test
    void graft_의_복사_사슬은_상대가_가진_가까운_이름에서_멈춘다() throws Exception {
        assumeTrue(io.github.search5.hg4j.internal.TestHg.available());
        String full = script(0, true);
        String tail = full.substring(full.indexOf("echo $X $Y $L $R"));
        String near = PRELUDE + "B=$(node)\nL=$B; R=$B\nhg cp -q a e; sed -i 's/line 1$/Tx1Z/' e; c x\nX=$(node)\nhg up -q -C $B\n"
                + "hg cp -q a e; c p\nhg mv -q e n; c y\nY=$(node)\n" + tail;
        String unrelated = PRELUDE + "hg cp -q a f; sed -i 's/line 1$/V1/' f; c s\nB=$(node)\nL=$B; R=$B\n"
                + "hg cp -q -f a f; c x1\nhg mv -q f n; c x2\nX=$(node)\nhg up -q -C $B\nhg rm -q a; c p\necho Ty1Z > a; c y\nY=$(node)\n" + tail;
        assertThat(compare(near, 0, true)).isNull();
        assertThat(compare(unrelated, 1, true)).isNull();
    }

    /** The long copy chain of S13 R-2b (no length limit, only cycles are blocked): a name that came back after a long chain equals hg or is a conflict, and an edited text does not disappear silently. */
    @Test
    void 복사_사슬_한도를_넘으면_말없이_버리지_않는다() throws Exception {
        assumeTrue(io.github.search5.hg4j.internal.TestHg.available());
        String full = script(0, false);
        String tail = full.substring(full.indexOf("echo $X $Y $L $R"));
        String text = PRELUDE + "B=$(node)\nL=$B; R=$B\nhg mv -q a k; c x\nX=$(node)\nhg up -q -C $B\n"
                + "for i in $(seq 1 36); do hg mv -q a n; c t1; hg mv -q n a; c t2; done\nsed -i 's/line 9$/Ty1Z/' a; c e\nY=$(node)\n" + tail;
        String d = compare(text, 0, false);
        System.out.println("long copy chain: " + d);
        assertThat(d == null || !d.startsWith("LOST") && d.contains("Conflicted")).as(d).isTrue();
    }

    /**
     * Seed 23: a criss-cross in which two heads moved in opposite directions, to {@code f/c} and {@code d/c}. Ours' {@code f/c} does not disappear and
     * the files and flags equal hg's (only the copy records of the file revisions differ). It would disappear if the decision of R-2b about a returned name counted even chains through ours' new name as edits of the same file.
     */
    @Test
    void 서로_반대로_옮긴_criss_cross_는_이쪽_이름의_파일을_지우지_않는다() throws Exception {
        assumeTrue(io.github.search5.hg4j.internal.TestHg.available());
        String d = compare(23, false);
        if (d != null) {
            assertThat(d).startsWith("ok manifest 다름");
            String[] halves = d.split("우리:\n")[1].split("hg:\n");
            // "mode flag path" without the node
            assertThat(halves[0].lines().map(l -> l.substring(40)).toList()).isEqualTo(halves[1].lines().map(l -> l.substring(40)).toList());
        }
    }

    @Test
    void 이름_사슬이_긴_criss_cross_병합() throws Exception {
        run(false);
    }

    /** Random scenes with four bases. They equal hg, or otherwise ours must be a conflict and a new edit must not disappear. */
    @Test
    void 기준이_넷인_criss_cross_병합() throws Exception {
        assumeTrue(io.github.search5.hg4j.internal.TestHg.available());
        List<String> bad = new ArrayList<>();
        int count = Integer.getInteger("mergechain.count", 20);
        for (int seed = Integer.getInteger("mergechain.from", 0); seed < count; seed++) {
            String d = compare(fourBases(seed), seed, false);
            // seed 19: only ours makes e/c a conflict (with three or more bases the implementation has discretion under S13, and no text is lost)
            if (d != null && !(seed == 19 && d.equals("conflict 충돌 [d/c, e/c] hg [d/c]"))) {
                bad.add("seed " + seed + " bases4: " + d);
            }
        }
        assertThat(bad).as(bad.size() + "건 다름").isEmpty();
    }

    @Test
    void 갈라진_지점이_둘인_graft() throws Exception {
        run(true);
    }
}
