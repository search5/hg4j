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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Compares the merge <b>commit</b> of random scenes that mix symlinks, executable bits, renames, copies and folder moves with
 * real hg's {@code merge; commit} (down to the file nodes and flags of the manifest). On a conflict the set of conflict paths is compared. The seeds are fixed.
 */
@Tag("slow")
class MergeFlagsRandomHgTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);

    private static final String PRELUDE = """
            export HGRCPATH= HGUSER='t <t@x>' LC_ALL=C.UTF-8 HGPLAIN=1
            hg() { (ulimit -v 4000000; command /usr/bin/hg "$@"); }
            text() { for i in 0 1 2 3 4 5 6 7 8 9 10 11; do echo "line $i"; done; }
            c() { hg commit -A -m "$1" -d "0 0" >/dev/null; }
            node() { hg log -r . -T '{node}'; }
            hg init .
            mkdir -p d; for f in a b d/c; do text > $f; sed -i "s|line 3|$f|" $f; done; chmod +x b; ln -s target l; c base
            """;

    private static final String[] OPS = {"exec a", "plain b", "link a t1", "link a t2", "link b t1", "link l t1", "link l t2", "file l",
        "mv a x", "mv l l2", "mv d e", "mv b b2", "cp a a2", "cp l l3", "edit a", "edit b", "edit d/c", "rm a", "rm l"};

    private static String op(String spec, String side, int line) {
        String[] o = spec.split(" ");
        String p = o[1];
        String guard = "if [ -e " + p + " -o -L " + p + " ]; then ";
        return switch (o[0]) {
            case "exec" -> guard + "[ -L " + p + " ] || chmod +x " + p + "; fi";
            case "plain" -> guard + "[ -L " + p + " ] || chmod -x " + p + "; fi";
            case "link" -> guard + "rm " + p + "; ln -s " + o[2] + " " + p + "; fi";
            case "file" -> guard + "rm " + p + "; text > " + p + "; fi";
            case "mv", "cp" -> guard + "[ -e " + o[2] + " -o -L " + o[2] + " ] || hg " + o[0] + " -q " + p + " " + o[2] + "; fi";
            case "edit" -> guard + "[ -L " + p + " ] || sed -i 's/line " + line + "$/" + side + "/' " + p + "; fi";
            default -> guard + "hg rm -q -f " + p + "; fi";
        };
    }

    private static String side(Random r, String side, int line) {
        StringBuilder sb = new StringBuilder();
        for (int i = 1 + r.nextInt(3); i > 0; i--) {
            sb.append(op(OPS[r.nextInt(OPS.length)], side, line)).append('\n');
        }
        return sb.append("echo ").append(side).append(" > mark-").append(side).append("; c ").append(side).append('\n').toString();
    }

    private static String mergeCommit(String from, String other, String name) {
        return "hg up -q -C " + from + "; hg merge -q --tool :local " + other + " >/dev/null 2>&1 </dev/null || true; "
                + "hg resolve -q -m --all >/dev/null 2>&1 || true; c " + name + "\n";
    }

    private static String script(int seed, boolean cross) {
        Random r = new Random(5040L + seed);
        StringBuilder sb = new StringBuilder(PRELUDE).append("B=$(node)\n");
        sb.append(side(r, "left", 1)).append("L=$(node); hg up -q -C $B\n");
        sb.append(side(r, "right", 9)).append("R=$(node)\n");
        if (cross) {
            sb.append(mergeCommit("$L", "$R", "m1")).append(side(r, "x", 0)).append("X=$(node)\n");
            sb.append(mergeCommit("$R", "$L", "m2")).append(side(r, "y", 11)).append("Y=$(node)\n");
        } else {
            sb.append("X=$L; Y=$R\n");
        }
        sb.append("echo $X $Y > ../heads\n");
        sb.append("""
                cp -a . ../hg; cd ../hg; hg up -q -C $X
                hg merge -r $Y >../merge.out 2>&1 </dev/null || true
                hg resolve -l > ../res 2>&1 || true
                if grep -q '^abort:' ../merge.out; then echo abort > ../state
                elif grep -q '^U ' ../res; then echo conflict > ../state
                else echo ok > ../state; hg commit -m m -d '0 0' >/dev/null 2>&1 || echo nocommit > ../state; hg manifest -r tip --debug > ../manifest
                fi
                """);
        return sb.toString();
    }

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static String hg(Path dir, String... args) throws Exception {
        return io.github.search5.hg4j.internal.TestHg.run(dir, args).out();
    }

    /** The description if they differ, {@code null} if equal. */
    private static String compare(int seed, boolean cross) throws Exception {
        Path work = SafeFiles.newTempDir("mflag");
        try {
            Path dir = Files.createDirectories(work.resolve("r"));
            Process p = new ProcessBuilder("bash", "-c", script(seed, cross)).directory(dir.toFile()).redirectErrorStream(true).start();
            String log = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(p.waitFor()).as("seed %s: %s", seed, log).isZero();
            String[] heads = Files.readString(work.resolve("heads")).trim().split(" ");
            String state = Files.readString(work.resolve("state")).trim();
            MergeOutcome out;
            try (Hg h = Hg.open(dir, options())) {
                out = h.merge().setP1(NodeId.fromHex(heads[0])).setP2(NodeId.fromHex(heads[1])).setUser(USER).setMessage("m")
                        .setDate(WHEN).call();
            }
            if (state.equals("conflict")) {
                TreeSet<String> want = new TreeSet<>();
                Files.readAllLines(work.resolve("res")).stream().filter(l -> l.startsWith("U ")).forEach(l -> want.add(l.substring(2)));
                if (!(out instanceof MergeOutcome.Conflicted c)) {
                    return "hg 충돌 " + want + " 우리 " + out.getClass().getSimpleName();
                }
                TreeSet<String> got = new TreeSet<>();
                for (ConflictedFile f : c.files()) {
                    got.add(f.path());
                }
                return got.equals(want) ? null : "충돌 " + got + " hg " + want;
            }
            if (state.equals("abort")) {
                return out instanceof MergeOutcome.Conflicted ? null : "hg 중단, 우리 " + out.getClass().getSimpleName();
            }
            if (!state.equals("ok")) {
                return null;
            }
            if (!(out instanceof MergeOutcome.Created m)) {
                return "hg 성공, 우리 " + out;
            }
            String want = Files.readString(work.resolve("manifest"));
            String got = hg(dir, "manifest", "-r", m.node().toHex(), "--debug");
            return got.equals(want) ? null : "manifest 다름\n우리:\n" + got + "hg:\n" + want;
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static void run(boolean cross) throws Exception {
        assumeTrue(io.github.search5.hg4j.internal.TestHg.available());
        List<String> bad = new ArrayList<>();
        int count = Integer.getInteger("mergeflags.count", 80);
        for (int seed = Integer.getInteger("mergeflags.from", 0); seed < count; seed++) {
            String d = compare(seed, cross);
            if (d != null) {
                bad.add("seed " + seed + ": " + d);
            }
        }
        assertThat(bad).as(bad.size() + "건 다름").isEmpty();
    }

    @Test
    void 기준_하나인_장면() throws Exception {
        run(false);
    }

    @Test
    void 기준_둘인_criss_cross_장면() throws Exception {
        run(true);
    }
}
