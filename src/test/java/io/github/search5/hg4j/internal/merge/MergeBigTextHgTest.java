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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import vectors.HgRecording;
import vectors.SafeFiles;

/**
 * Scaled-down versions of S13 17.3 {@code big-text/merge, squash, graft} (T17-3) and {@code big-text/lines} (T17-4) (30,000
 * lines of 64 bytes and 100,000 lines of 8 bytes; with 800,000 lines of 8 bytes real hg's {@code merge} took over 5 minutes, so
 * the size was reduced): the changeset node made by merge, squash and graft equals that of real hg 7.2 (a single differing text byte changes the node).
 */
class MergeBigTextHgTest {
    private static final String HG = "/usr/bin/hg";
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static String script(int width, int lines) {
        return """
                export HGRCPATH=/dev/null HGPLAIN=1 LC_ALL=C TZ=UTC HGEDITOR=true HGMERGE=:merge
                hg() { (ulimit -v 4000000; command "$HGBIN" "$@"); }
                text() { awk -v n=%d -v w=%d -v a="$1" -v b="$2" 'BEGIN{for(i=0;i<n;i++){c=(i==int(n/10)&&a!="")?a:((i==int(n*9/10)&&b!="")?b:"k"); printf "%%s%%0*d\\n", c, w-2, i}}'; }
                C() { hg commit -q -u 't <t@x>' -d '1700000000 0' "$@"; }
                N() { hg log -r . -T '{node}\\n'; }
                hg init .
                text '' '' > f; hg add f; C -m base
                text o '' > f; C -m ours
                hg update -q 0; text '' t > f; C -m theirs
                hg update -q 1; hg merge -q 2; C -m m; echo "merge=$(N)"
                hg update -qC 1; hg merge -q 2; hg debugsetparents 1; C -m s; echo "squash=$(N)"
                hg update -qC 1; hg graft -q -r 2 -u 't <t@x>' -d '1700000000 0'; echo "graft=$(N)"
                """.formatted(lines, width);
    }

    private static Map<String, Object> observe(Path work, String script) throws Exception {
        Path repo = Files.createDirectories(work.resolve("hg"));
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", script).directory(repo.toFile()).redirectErrorStream(true);
        pb.environment().put("HGBIN", HG);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
        Map<String, Object> m = new LinkedHashMap<>();
        for (String line : out.split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0) {
                m.put(line.substring(0, eq), line.substring(eq + 1));
            }
        }
        return m;
    }

    private static FileContent text(int width, int lines, String early, String late) {
        StringBuilder sb = new StringBuilder(lines * width);
        for (int i = 0; i < lines; i++) {
            String c = i == lines / 10 && !early.isEmpty() ? early : i == lines * 9 / 10 && !late.isEmpty() ? late : "k";
            String n = Integer.toString(i);
            sb.append(c).append("0".repeat(width - 2 - n.length())).append(n).append('\n');
        }
        return FileContent.of(sb.toString().getBytes(StandardCharsets.US_ASCII));
    }

    private static NodeId commit(Hg hg, ParentSpec parent, String msg, FileContent c) throws Exception {
        return hg.commit().setParent(parent).setUser(USER).setMessage(msg).setDate(WHEN).addChange(new FileChange.Put("f", c, null))
                .call().node();
    }

    /** Node comparison on inputs larger than the default test (16 MiB with 64-byte lines, 200,000 lines of 8 bytes). With the specification sizes (128/64 MiB) real hg's merge does not finish. */
    @org.junit.jupiter.api.Tag("measure")
    @ParameterizedTest
    @CsvSource({"spec-text, 64, 262144", "spec-lines, 8, 200000"})
    void 더_큰_글의_node_가_hg_와_같다(String scene, int width, int lines) throws Exception {
        큰_글의_병합_squash_graft_node_가_hg_와_같다(scene, width, lines);
    }

    @ParameterizedTest
    @CsvSource({"big-text, 64, 30000", "big-lines, 8, 100000"})
    void 큰_글의_병합_squash_graft_node_가_hg_와_같다(String scene, int width, int lines) throws Exception {
        HgRecording rec = HgRecording.open(scene.startsWith("spec-") ? "s13-big-text-spec-size" : "s13-big-text", HG);
        assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        Path work = SafeFiles.newTempDir("bigtext");
        try {
            String script = script(width, lines);
            Map<String, Object> hgSaw = rec.obtain(scene, script, () -> observe(work, script));
            rec.flush(false);
            Path repo = work.resolve("r");
            OpenOptions options = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            try (Hg hg = Hg.init().setDirectory(repo).setOptions(options).call()) {
                NodeId base = commit(hg, new ParentSpec.Root(), "base", text(width, lines, "", ""));
                NodeId ours = commit(hg, new ParentSpec.Node(base), "ours", text(width, lines, "o", ""));
                NodeId theirs = commit(hg, new ParentSpec.Node(base), "theirs", text(width, lines, "", "t"));
                var merge = hg.merge().setP1(ours).setP2(theirs).setUser(USER).setMessage("m").setDate(WHEN).call();
                var squash = hg.squash().setP1(ours).setP2(theirs).setUser(USER).setMessage("s").setDate(WHEN).call();
                var graft = hg.graft().setDestination(ours).setSources(java.util.List.of(theirs)).setUser(USER).setDate(WHEN).call();
                assertThat(merge.toString()).as("merge").contains((String) hgSaw.get("merge"));
                assertThat(squash.toString()).as("squash").contains((String) hgSaw.get("squash"));
                assertThat(graft.toString()).as("graft").contains((String) hgSaw.get("graft"));
            }
            if (TestHg.available()) {
                assertThat(TestHg.run(repo, "verify", "-q").rc()).isZero();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
