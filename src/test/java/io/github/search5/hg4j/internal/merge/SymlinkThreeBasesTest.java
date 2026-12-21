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
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.TreeMergeResult;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S13 A-12a implementation test item: with three bases, the result of a symlink combination is one of the results obtained with each base alone, and is the same for the same input.
 */
class SymlinkThreeBasesTest {
    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static String run(Path dir, String script) throws Exception {
        Process p = new ProcessBuilder("bash", "-c", "export HGRCPATH= HGUSER=t HGPLAIN=1\n"
                + "hg() { (ulimit -v 4000000; command /usr/bin/hg \"$@\"); }\n" + script).directory(dir.toFile())
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
        return out.trim();
    }

    private static String result(Path dir, String x, String y) throws Exception {
        try (Hg hg = Hg.open(dir, options())) {
            TreeMergeResult r = hg.treeMerge().setOurs(NodeId.fromHex(x)).setTheirs(NodeId.fromHex(y)).call();
            StringBuilder sb = new StringBuilder();
            r.conflicts().stream().filter(c -> c.path().equals("p")).forEach(c -> sb.append("conflict ").append(c.kind()));
            for (var m : r.additions()) {
                if (m.path().equals("p")) {
                    try (InputStream in = m.openContent()) {
                        sb.append(" +").append(m.mode()).append(' ').append(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    }
                }
            }
            r.deletions().stream().filter(d -> d.equals("p")).forEach(d -> sb.append(" -"));
            return sb.toString();
        }
    }

    @Test
    void 세_기준의_symlink_결과는_기준_하나의_결과이고_늘_같다() throws Exception {
        assumeTrue(TestHg.available());
        String[][] shapes = {{"a", "b", "c", "a", "b"}, {"a", "a", "b", "b", "c"}, {"a", "b", "c", "x", "y"}, {"a", "b", "a", "a", "b"}};
        for (String[] s : shapes) {
            Path dir = SafeFiles.newTempDir("sl3");
            try {
                // P, Q and R on top of base leave p differently, and two heads merge all three (three lowest common ancestors)
                String heads = run(dir, "hg init .\nlink() { rm -f p; ln -s $1 p; }\nc() { hg commit -qA -m \"$1\" -d '0 0'; }\n"
                        + "n() { hg log -r . -T '{node}'; }\nlink base; c base; B=$(n)\n"
                        + "link " + s[0] + "; c P; P=$(n); hg up -q $B; link " + s[1] + "; echo q>q; c Q; Q=$(n); hg up -q $B; link " + s[2]
                        + "; echo r>r; c R; R=$(n)\n"
                        + "m() { hg merge -q --tool :local $1 >/dev/null 2>&1 </dev/null || true; hg resolve -q -m --all >/dev/null 2>&1 || true; c m; }\n"
                        + "hg up -q -C $P; m $Q; m $R; link " + s[3] + "; echo x>x; c X; X=$(n)\n"
                        + "hg up -q -C $R; m $Q; m $P; link " + s[4] + "; echo y>y; c Y; Y=$(n)\n"
                        + "echo $P $Q $R $X $Y");
                String[] h = heads.substring(heads.lastIndexOf('\n') + 1).split(" ");
                assertThat(run(dir, "hg log -r 'heads(::" + h[3] + " and ::" + h[4] + ")' -T 'x\\n'").lines().count()).isEqualTo(3);
                String all = result(dir, h[3], h[4]);
                for (int i = 0; i < 3; i++) {
                    assertThat(result(dir, h[3], h[4])).isEqualTo(all);
                }
                Set<String> single = new LinkedHashSet<>();
                List<String> bases = new ArrayList<>(List.of(h[0], h[1], h[2]));
                for (String b : bases) {
                    Files.writeString(dir.resolve(".hg/hgrc"), "[merge]\npreferancestor = " + b + "\n");
                    single.add(result(dir, h[3], h[4]));
                }
                assertThat(single).as(String.join(",", s)).contains(all);
            } finally {
                SafeFiles.deleteTree(dir);
            }
        }
    }
}
