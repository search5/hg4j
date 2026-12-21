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
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.GraftOutcome;
import io.github.search5.hg4j.model.MergeOutcome;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Actually <b>commits</b> a graft and a squash involving symlinks and compares the resulting manifest (file-revision nodes and flags) and file list with real hg.
 * The hg counterpart of squash is a commit with a single parent made after a working-copy merge.
 */
class SymlinkGraftSquashHgTest {
    private static final OffsetDateTime WHEN = OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
    private static final String PRELUDE = "export HGRCPATH= HGUSER=t HGPLAIN=1\n"
            + "hg() { (ulimit -v 4000000; command /usr/bin/hg \"$@\"); }\n"
            + "c() { hg commit -qA -m \"$1\" -d '0 0'; }\nlink() { rm -f \"$2\"; ln -s \"$1\" \"$2\"; }\n"
            + "plain() { rm -f \"$2\"; printf '%s\\n' \"$1\" > \"$2\"; }\n";

    private static String sh(Path dir, String script) throws Exception {
        Process p = new ProcessBuilder("bash", "-c", PRELUDE + script).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
        return out.strip();
    }

    /** Name, root, change on the source (theirs) side, and change on the receiving (ours) side. */
    private static final String[][] SCENES = {
        {"대상 바꿈", "link a p", "link b p", "echo o > o"},
        {"파일이 symlink 로", "plain text p", "link b p", "echo o > o"},
        {"symlink 가 파일로", "link a p", "plain text p", "echo o > o"},
        {"받는 쪽만 대상 바꿈", "link a p", "echo s > s", "link b p"},
        {"양쪽 같은 대상", "link a p", "link b p; echo s > s", "link b p; echo o > o"},
        {"새 symlink", "echo r > r", "link r p", "echo o > o"},
        {"symlink 삭제", "link a p; echo r > r", "hg rm -q p", "echo o > o"},
        {"symlink 이름 바꿈", "link a p; echo r > r", "hg mv -q p q", "echo o > o"},
        {"이름 바꿈과 대상 바꿈", "link a p; echo r > r", "hg mv -q p q", "link b p"},
        {"symlink 복사", "link a p", "hg cp -q p q", "link b p"},
    };

    private static String shape(Path dir, String rev) throws Exception {
        return sh(dir, "hg manifest --debug -r " + rev + "; hg log -r " + rev + " -T '{files}\\n{join(file_copies, \",\")}'");
    }

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    @Test
    void symlink_가_낀_graft_와_squash_의_커밋이_hg_와_같다() throws Exception {
        assumeTrue(TestHg.available());
        List<String> diffs = new ArrayList<>();
        for (String[] s : SCENES) {
            for (String kind : new String[] {"graft", "squash"}) {
                Path dir = SafeFiles.newTempDir("symgs");
                try {
                    String[] n = sh(dir, "hg init .\n" + s[1] + "; c base; " + s[2] + "; c theirs; hg up -q -r 0; " + s[3] + "; c ours\n"
                            + "hg log -r 1 -T '{node} '; hg log -r 2 -T '{node}'").split(" ");
                    String run = kind.equals("graft") ? "hg graft -q --tool :fail -r 1 </dev/null >/dev/null 2>&1"
                            : "hg merge -q --tool :fail -r 1 </dev/null >/dev/null 2>&1 && hg debugsetparents . && hg commit -q -m s -d '0 0'";
                    // empty content when hg stops on a conflict
                    String theirNode = sh(dir, "hg up -q -C -r 2; if " + run + "; then hg log -r tip -T '{node}'; fi");
                    String want = theirNode.isEmpty() ? "커밋 없음" : shape(dir, theirNode);
                    sh(dir, "rm -rf .hg/graftstate .hg/merge; hg up -q -C null");
                    if (!theirNode.isEmpty()) {
                        sh(dir, "hg --config extensions.strip= strip -q --no-backup -r " + theirNode);
                    }
                    NodeId ours;
                    try (Hg h = Hg.open(dir, options())) {
                        if (kind.equals("graft")) {
                            GraftOutcome out = h.graft().setDestination(NodeId.fromHex(n[1])).setSources(List.of(NodeId.fromHex(n[0]))).call();
                            ours = out instanceof GraftOutcome.Applied a ? a.steps().get(0).result() : null;
                        } else {
                            MergeOutcome out = h.squash().setP1(NodeId.fromHex(n[1])).setP2(NodeId.fromHex(n[0])).setUser(new HgUser("t"))
                                    .setMessage("s").setDate(WHEN).call();
                            ours = out instanceof MergeOutcome.Created c ? c.node() : null;
                        }
                    }
                    String got = ours == null ? "커밋 없음" : shape(dir, ours.toString());
                    if (!want.equals(got) || ours != null && kind.equals("graft") && !ours.toString().equals(theirNode)) {
                        diffs.add(kind + " " + s[0] + "\n hg " + theirNode + "\n" + want + "\n 우리 " + ours + "\n" + got);
                    }
                } finally {
                    SafeFiles.deleteTree(dir);
                }
            }
        }
        assertThat(diffs).isEmpty();
    }
}
