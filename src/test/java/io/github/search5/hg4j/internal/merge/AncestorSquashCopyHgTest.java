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

import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.model.MergeOutcome;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.HgRecording;
import vectors.Json;
import vectors.SafeFiles;

/**
 * Compares the copy records of an ancestor squash (p1 is an ancestor of p2, same branch; S13 C-36) with the node produced by
 * the same operation in real hg. hg's operation is {@code debugsetparents p1 p2; revert --all -r p2; debugsetparents p1; commit}
 * (table in specification section 11). Each scene script sets the bookmarks {@code base} and {@code head}. The environment
 * variable {@code COPYTRACK_HG} selects another real hg.
 *
 * <p>Reference recording: normally the recording is replayed from
 * {@code src/test/resources/hg-recordings/ancestor-squash-copy.jsonl.xz} (a snapshot of the repository hg built, the node of the
 * operation, and the copy records). Modes and keys are described in {@link HgRecording} ({@code HG4J_HG_LIVE=1} re-records,
 * {@code HG4J_HG_CHECK=1} verifies against a real hg).
 */
class AncestorSquashCopyHgTest {
    private static final String PRELUDE = """
            export HGRCPATH= HGUSER=t LC_ALL=C.UTF-8
            hg() { (ulimit -v 4000000; command "$HGBIN" "$@"); }
            body() { printf '%s 1\\n2\\n3\\n4\\n5\\n6\\n7\\n8\\n' "$1"; }
            c() { hg commit -A -m "$1" -d "0 0" >/dev/null; }
            at() { hg up -q -C "$1"; }
            tag() { hg bookmark -f -r "$2" "$1"; }
            hg init .
            """;

    private record Scene(String name, String script) {}

    private static final List<Scene> SCENES = List.of(
            new Scene("rename-edit", "body a > a; body k > k; c base; hg mv a n; echo more >> n; c c1; tag base 0; tag head 1"),
            new Scene("rename-chain", "body a > a; body k > k; c base; hg mv a b; c c1; hg mv b c; echo x >> c; c c2; tag base 0; tag head 2"),
            new Scene("copy", "body a > a; c base; hg cp a b; echo y >> b; c c1; tag base 0; tag head 1"),
            new Scene("copy-chain-middle-edit", "body a > a; c base; hg cp a b; echo y >> b; c c1; hg cp b c; c c2; tag base 0; tag head 2"),
            new Scene("new-file", "body a > a; c base; body n > n; c c1; tag base 0; tag head 1"),
            new Scene("overwrite-copy", "body a > a; body k > k; c base; hg cp -f a k; c c1; tag base 0; tag head 1"),
            new Scene("recreated-after-delete", "body a > a; c base; hg mv a b; c c1; hg rm b; c c2; body fresh > b; c c3; tag base 0; tag head 3"),
            new Scene("dir-move", "mkdir d; body x > d/x; body y > d/y; body z > d/z; c base; hg mv d e; body new > e/new; c c1; tag base 0; tag head 1"),
            new Scene("dir-move-rename", "mkdir d; body x > d/x; body y > d/y; c base; hg mv d e; c c1; hg mv e/x e/x2; c c2; tag base 0; tag head 2"),
            new Scene("dir-empties", "mkdir d; body x > d/x; body y > d/y; c base; hg mv d/x x; hg mv d/y y; c c1; tag base 0; tag head 1"),
            new Scene("merge-history", "body a > a; body k > k; c base; hg mv a n; c side; at 0; body k2 > k; c main; hg merge -q -r 1; c merge; tag base 0; tag head 3"),
            new Scene("rename-then-delete-orig-edit", "body a > a; body k > k; c base; hg mv a n; c c1; hg mv n m; echo q >> m; c c2; tag base 0; tag head 2"));

    private static String hgBin() {
        String v = System.getenv("COPYTRACK_HG");
        return v == null ? "/usr/bin/hg" : v;
    }

    private static String bookmark(Path repo, String name) throws Exception {
        for (String l : Files.readAllLines(repo.resolve(".hg/bookmarks"))) {
            String[] x = l.split(" ", 2);
            if (x[1].equals(name)) {
                return x[0];
            }
        }
        throw new IllegalStateException(name);
    }

    /** The complete shell script given to hg (the hash of the recording key derives from this whole text). */
    private static String fullScript(Scene s) {
        return "set -e\nmkdir -p \"$D/repo\"; cd \"$D/repo\"\n" + PRELUDE + s.script() + "\n"
                + "cd \"$D\"; cp -a repo side; cd side\n"
                + "B=$(hg log -r base -T '{node}'); H=$(hg log -r head -T '{node}')\n"
                + "hg up -q -C $B; hg debugsetparents $B $H; hg revert --all -q -r $H; hg debugsetparents $B\n"
                + "hg commit -d '0 0' -u 't <t@x>' -m m > /dev/null\n"
                + "hg log -r tip -T '{node}' > ../node.txt; hg log -r tip -T '{file_copies}' > ../copies.txt\n";
    }

    /** Runs one scene on a real hg and builds the observed values: the repository snapshot, and the node and copy records of hg's operation. */
    private static Map<String, Object> runLive(Scene s) throws Exception {
        Path dir = SafeFiles.newTempDir("sq");
        try {
            ProcessBuilder pb = new ProcessBuilder("bash", "-c", fullScript(s)).redirectErrorStream(true);
            pb.environment().put("D", dir.toString());
            pb.environment().put("HGBIN", hgBin());
            Process p = pb.start();
            String log = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(p.waitFor()).as("대본 %s: %s", s.name(), log).isZero();
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("repo", HgRecording.snapshotRepo(dir.resolve("repo")));
            data.put("node", Files.readString(dir.resolve("node.txt")));
            data.put("copies", Files.readString(dir.resolve("copies.txt")));
            return data;
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void 조상_squash_의_복사_기록은_실제_hg_와_같은_node() throws Exception {
        HgRecording rec = HgRecording.open("ancestor-squash-copy", hgBin());
        assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        List<String> bad = new ArrayList<>();
        String only = System.getenv("COPYTRACK_ONLY");
        for (Scene s : SCENES) {
            if (only != null && !s.name().contains(only)) {
                continue;
            }
            Map<String, Object> data = rec.obtain(s.name(), fullScript(s), () -> runLive(s));
            Path dir = SafeFiles.newTempDir("sq");
            try {
                String want = Json.str(data.get("node"));
                String copies = Json.str(data.get("copies"));
                Path repo = dir.resolve("repo");
                HgRecording.restoreRepo(Json.map(data.get("repo")), repo);
                try (Hg hg = Hg.open(repo)) {
                    MergeOutcome r = hg.squash().setP1(NodeId.fromHex(bookmark(repo, "base"))).setP2(NodeId.fromHex(bookmark(repo, "head")))
                            .setAllowAncestorMerge(true).setUser(new HgUser("t <t@x>")).setMessage("m")
                            .setDate(OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)).call();
                    String got = r instanceof MergeOutcome.Created c ? c.node().toHex() : String.valueOf(r);
                    if (!got.equals(want)) {
                        bad.add(s.name() + ": node " + got + " hg " + want + " hg 복사 기록 [" + copies + "]");
                    }
                }
            } finally {
                SafeFiles.deleteTree(dir);
            }
        }
        rec.flush(only == null);
        System.out.println(rec.summary());
        rec.notices().forEach(System.out::println);
        assertThat(bad).as("실제 hg 와 다른 조상 squash").isEmpty();
        assertThat(rec.mismatches()).as("녹화와 실제 hg 가 다른 장면").isEmpty();
    }
}
