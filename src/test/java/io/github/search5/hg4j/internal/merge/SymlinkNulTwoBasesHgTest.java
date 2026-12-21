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
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Merges with two bases (criss-cross) where a symlink and a regular file containing NUL are both present. Whether it conflicts, and for a non-conflict the result entries, are compared with the
 * working copy left by real {@code hg merge --tool :fail}.
 */
class SymlinkNulTwoBasesHgTest {
    private static String sh(Path dir, String script) throws Exception {
        Process p = new ProcessBuilder("bash", "-c", "export HGRCPATH= HGUSER=t HGPLAIN=1\n"
                + "hg() { (ulimit -v 4000000; command /usr/bin/hg \"$@\"); }\n"
                + "c() { hg commit -qA -m \"$1\" -d '0 0'; }\nn() { hg log -r . -T '{node}'; }\n"
                + "L() { rm -f p; ln -s \"$1\" p; }\nF() { rm -f p; printf \"$1\\0\\n\" > p; }\nK() { :; }\n"
                + "m() { hg merge -q --tool :local $1 >/dev/null 2>&1 </dev/null || true; hg resolve -q -m --all >/dev/null 2>&1 || true; }\n"
                + script).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
        return out.strip();
    }

    @Test
    void symlink_와_NUL_글의_두_기준_결과가_hg_와_같다() throws Exception {
        assumeTrue(TestHg.available());
        // root, base A, base B, X (A merged first), Y (B merged first)
        String[][] shapes = {
            {"F base", "L a", "F bin", "L a", "F bin"}, {"F base", "L a", "F bin", "F bin", "L a"}, {"F base", "L a", "F bin", "L a", "L a"},
            {"F base", "L a", "F bin", "F bin", "F bin"}, {"F base", "L a", "F bin", "L a", "L z"}, {"F base", "L a", "F bin", "F bin", "F z"},
            {"F base", "L a", "F bin", "L z", "F y"}, {"L base", "L a", "F bin", "L a", "F z"}, {"L base", "F one", "F two", "L z", "F one"},
            {"F base", "L a", "L b", "F bin", "L a"},
        };
        List<String> diffs = new ArrayList<>();
        for (String[] s : shapes) {
            Path dir = SafeFiles.newTempDir("slnul");
            try {
                String[] h = sh(dir, "hg init .\n" + s[0] + "; c base; B=$(n)\n" + s[1] + "; c A; A=$(n); hg up -q -C $B; " + s[2]
                        + "; echo q>q; c Bb; Bb=$(n)\n"
                        + "hg up -q -C $A; m $Bb; " + s[3] + "; echo x>x; c X; X=$(n)\n"
                        + "hg up -q -C $Bb; m $A; " + s[4] + "; echo y>y; c Y; Y=$(n)\n"
                        + "echo $X $Y").split(" ");
                for (int side = 0; side < 2; side++) {
                    String ours = h[side];
                    String theirs = h[1 - side];
                    String want = sh(dir, "hg up -q -C " + ours + "; hg merge -q --tool :fail " + theirs + " >/dev/null 2>&1 </dev/null || true\n"
                            + "if hg resolve -l | grep -q '^U p'; then echo conflict; else if [ -L p ]; then echo \"l $(readlink p)\"; "
                            + "else echo \"f $(od -An -c p | tr -d ' \\n')\"; fi; fi; rm -rf .hg/merge; hg up -q -C null");
                    String got;
                    try (Hg hg = Hg.open(dir, OpenOptions.defaults().environment(HgEnvironment.builder()
                            .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build()))) {
                        TreeMergeResult r = hg.treeMerge().setOurs(NodeId.fromHex(ours)).setTheirs(NodeId.fromHex(theirs)).call();
                        if (r.conflicts().stream().anyMatch(c -> c.path().equals("p"))) {
                            got = "conflict";
                        } else {
                            String added = null;
                            for (var m : r.additions()) {
                                if (m.path().equals("p")) {
                                    try (InputStream in = m.openContent()) {
                                        byte[] bytes = in.readAllBytes();
                                        added = m.mode().name().equalsIgnoreCase("SYMLINK") ? "l " + new String(bytes, StandardCharsets.UTF_8)
                                                : "f " + new String(bytes, StandardCharsets.UTF_8).replace("\0", "\\0").replace("\n", "\\n");
                                    }
                                }
                            }
                            got = added != null ? added : sh(dir, "hg up -q -C " + ours + "; if [ -L p ]; then echo \"l $(readlink p)\"; "
                                    + "else echo \"f $(od -An -c p | tr -d ' \\n')\"; fi; hg up -q -C null");
                        }
                    }
                    if (!want.equals(got)) {
                        diffs.add(String.join(" | ", s) + " side " + side + ": hg " + want + " / 우리 " + got);
                    }
                }
            } finally {
                SafeFiles.deleteTree(dir);
            }
        }
        assertThat(diffs).isEmpty();
    }
}
