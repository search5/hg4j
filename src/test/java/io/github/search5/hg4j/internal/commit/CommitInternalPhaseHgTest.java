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
 * S15 와 S10 의 겹침(의 internal-phase-2 phaseroots 형식): {@code internal-phase-2} 저장소에서 이 라이브러리의 커밋이 쓰는
 * {@code store/phaseroots} 가 실제 hg 가 같은 커밋을 했을 때와 바이트까지 같고, 실제 hg 가 phase 와 verify 로 읽는다.
 * 실제 hg 가 같은 날짜, 사용자, 글로 커밋하면 node 도 같으므로 두 저장소를 그대로 견줄 수 있다.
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

    /** 단계: {부모 번호, 파일, phase 이름("draft" 또는 "secret")}. 번호 0 은 첫 커밋(draft). */
    private static final String[][] STEPS = {
        {"0", "f1", "secret"}, // 1: draft 의 secret 자식
        {"1", "f2", "draft"}, // 2: secret 의 draft 자식: secret 이 이어짐
        {"0", "f3", "draft"}, // 3: 다른 head, draft
        {"3", "f4", "secret"}, // 4: draft 의 secret 자식
        {"3", "f5", "draft"}, // 5: draft 의 draft 자식(뿌리는 3 그대로)
        {"0", "f6", "secret"}, // 6: 또 하나의 secret 뿌리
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
