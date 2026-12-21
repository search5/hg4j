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
import io.github.search5.hg4j.write.Landing;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S13 W-1: the phase of a merge changeset is the higher of {@code phases.new-commit} (default draft) and the parents' phases. This also holds for an
 * {@code internal-phase-2} repository (created by real hg with {@code format.use-internal-phase}); real hg reads the phases back and runs verify to confirm.
 */
class MergeInternalPhaseHgTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);

    private static String sh(Path dir, String script) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", "export HGRCPATH= HGUSER=t; hg() { (ulimit -v 4000000; command /usr/bin/hg \"$@\"); }\n" + script)
                .directory(dir.toFile()).redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
        return out.strip();
    }

    /** Returns {internal-phase repository path, p1 node, p2 node}; p2 gets the phase {@code p2Phase} ({@code --draft} or {@code --secret}). */
    private static String[] repo(Path dir, String newCommit, String p2Phase) throws Exception {
        Path r = dir.resolve("r");
        Files.createDirectories(r);
        sh(r, "hg init --config format.use-internal-phase=yes .\n"
                + "echo a > a; hg commit -A -m base -d '0 0' >/dev/null\n"
                + "echo b > b; hg commit -A -m left -d '0 0' >/dev/null\n"
                + "hg up -q 0; echo c > c; hg commit -A -m right -d '0 0' " + p2Phase + " >/dev/null\n"
                + (newCommit == null ? "" : "printf '[phases]\\nnew-commit=" + newCommit + "\\n' > .hg/hgrc\n"));
        String p1 = sh(r, "hg log -r 1 -T '{node}'");
        String p2 = sh(r, "hg log -r 2 -T '{node}'");
        return new String[] {r.toString(), p1, p2};
    }

    private static String mergePhase(String[] repo, boolean publish) throws Exception {
        try (Hg hg = Hg.open(Path.of(repo[0])).includingSecret()) {
            MergeOutcome out = hg.merge().setP1(NodeId.fromHex(repo[1])).setP2(NodeId.fromHex(repo[2])).setUser(USER).setMessage("m").setDate(WHEN)
                    .setLanding(publish ? new Landing(null, null, true, null) : null).call();
            String node = ((MergeOutcome.Created) out).node().toHex();
            assertThat(sh(Path.of(repo[0]), "hg verify -q; echo rc=$?")).endsWith("rc=0");
            return sh(Path.of(repo[0]), "hg log -r " + node + " -T '{phase}'");
        }
    }

    @Test
    void internal_phase_저장소의_병합_phase_기본값과_설정() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("ip");
        try {
            assertThat(sh(work, "true")).isEmpty();
            String[] a = repo(Files.createDirectory(work.resolve("a")), null, "");
            assertThat(Files.readString(Path.of(a[0], ".hg/store/requires"))).contains("internal-phase-2");
            assertThat(mergePhase(a, false)).as("기본값 draft").isEqualTo("draft");
            String[] b = repo(Files.createDirectory(work.resolve("b")), "secret", "");
            assertThat(mergePhase(b, false)).isEqualTo("secret");
            String[] c = repo(Files.createDirectory(work.resolve("c")), "public", "");
            assertThat(mergePhase(c, false)).as("p1, p2 가 draft 이므로 draft 이상").isEqualTo("draft");
            String[] d = repo(Files.createDirectory(work.resolve("d")), null, "--secret");
            assertThat(mergePhase(d, false)).as("p2 가 secret 이면 secret").isEqualTo("secret");
            String[] e = repo(Files.createDirectory(work.resolve("e")), "0", "");
            assertThat(mergePhase(e, true)).as("게시 선택").isEqualTo("public");
            assertThat(sh(Path.of(e[0]), "hg log -T '{phase} '")).isEqualTo("public public public public");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
