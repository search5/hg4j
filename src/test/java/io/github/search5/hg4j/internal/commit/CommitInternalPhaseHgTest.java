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
package io.github.search5.hg4j.internal.commit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Overlap of S15 and S10 for the {@code internal-phase-2} {@code phaseroots} format: in an {@code internal-phase-2} repository, the
 * {@code store/phaseroots} written by this library's commits must be byte-identical to what the real hg writes for the same commits,
 * and the real hg must read the result with {@code phase} and {@code verify}. Because hg commits with the same date, user and message
 * produce the same nodes, the two repositories can be compared directly. Skipped without {@code /usr/bin/hg}.
 */
class CommitInternalPhaseHgTest {
    private static final HgUser USER = new HgUser("t");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);

    private static String sh(Path dir, String script) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", "export HGRCPATH= HGUSER=t; hg() { (ulimit -v 4000000; command /usr/bin/hg \"$@\"); }\n" + script)
                .directory(dir.toFile()).redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
        return out.strip();
    }

    /** Steps as {parent number, file, phase name ({@code "draft"} or {@code "secret"})}. Number 0 is the initial draft commit. */
    private static final String[][] STEPS = {
        {"0", "f1", "secret"}, // 1: a secret child of a draft
        {"1", "f2", "draft"}, // 2: a draft child of a secret: the secret phase carries over
        {"0", "f3", "draft"}, // 3: another head, draft
        {"3", "f4", "secret"}, // 4: a secret child of a draft
        {"3", "f5", "draft"}, // 5: a draft child of a draft (the phase root stays at 3)
        {"0", "f6", "secret"}, // 6: another secret root
    };

    private static Path base(Path dir) throws Exception {
        Path r = dir.resolve("r");
        Files.createDirectories(r);
        sh(r, "hg init --config format.use-internal-phase=yes .\necho a > a; hg commit -A -m c0 -d '0 0' >/dev/null");
        return r;
    }

    private static void viaHg(Path r) throws Exception {
        for (int i = 0; i < STEPS.length; i++) {
            String[] s = STEPS[i];
            String phase = s[2].equals("secret") ? "--config phases.new-commit=secret" : "";
            sh(r, "hg up -q " + s[0] + "\necho x" + (i + 1) + " > " + s[1] + "; hg commit -A -m c" + (i + 1) + " -d '0 0' " + phase + " >/dev/null");
        }
    }

    private static void viaLibrary(Path r) throws Exception {
        List<NodeId> nodes = new ArrayList<>();
        try (Hg hg = Hg.open(r).includingSecret()) {
            nodes.add(NodeId.fromHex(sh(r, "hg log -r 0 -T '{node}'")));
            for (int i = 0; i < STEPS.length; i++) {
                String[] s = STEPS[i];
                Phase phase = s[2].equals("secret") ? Phase.SECRET : Phase.DRAFT;
                nodes.add(hg.commit().setUser(USER).setMessage("c" + (i + 1)).setDate(WHEN).setPhase(phase)
                        .setParent(new ParentSpec.Node(nodes.get(Integer.parseInt(s[0]))))
                        .addChange(new FileChange.Put(s[1], FileContent.of(("x" + (i + 1) + "\n").getBytes(StandardCharsets.UTF_8)), null))
                        .call().node());
            }
        }
    }

    @Test
    void 커밋이_쓰는_phaseroots_가_실제_hg_와_같다() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("ipc");
        try {
            Path a = base(Files.createDirectory(work.resolve("a")));
            Path b = base(Files.createDirectory(work.resolve("b")));
            viaHg(a);
            viaLibrary(b);
            assertThat(Files.readString(b.resolve(".hg/store/requires"))).contains("internal-phase-2");
            String log = "hg log --hidden -T '{rev} {node} {phase}\\n'";
            assertThat(sh(b, log)).as("개정, node, phase").isEqualTo(sh(a, log));
            assertThat(Files.readString(b.resolve(".hg/store/phaseroots"))).as("phaseroots 글").isEqualTo(Files.readString(a.resolve(".hg/store/phaseroots")));
            assertThat(sh(b, "hg verify -q; echo rc=$?")).endsWith("rc=0");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
