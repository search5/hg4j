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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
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
 * S01 F-59: every changelog revision is a full text (base == rev). Real hg 7.2 stores the changelog of the same 40 commits entirely as full texts
 * (100% snapshots, see {@code hg debugrevlog -c}). Suspected defect: a changelog written by this library mixes in revisions stored as a delta
 * against the previous revision.
 */
class ChangelogFullTextTest {
    @Test
    void S01_F_59_changelog_의_모든_개정은_전체_글이다() throws Exception {
        Path w = SafeFiles.newTempDir("clfull");
        try {
            Path repo = w.resolve("r");
            OpenOptions o = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            try (Hg hg = Hg.init().setDirectory(repo).setOptions(o).call()) {
                NodeId prev = null;
                for (int r = 0; r < 60; r++) {
                    prev = hg.commit().setParent(prev == null ? new ParentSpec.Root() : new ParentSpec.Node(prev)).setUser(new HgUser("t <t@x>"))
                            .setMessage("c" + r).setDate(OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC))
                            .addChange(new FileChange.Put("f", FileContent.of(("line " + r + "\n").getBytes(StandardCharsets.UTF_8)), null)).call().node();
                }
            }
            Revlog cl = Revlog.open(repo.resolve(".hg/store/00changelog.i"), repo.resolve(".hg/store/00changelog.d"));
            List<Integer> deltas = new ArrayList<>();
            for (int r = 0; r < cl.count(); r++) {
                if (cl.base(r) != r) {
                    deltas.add(r);
                }
            }
            assertThat(deltas).as("delta 로 저장된 changelog 개정").isEmpty();
            if (TestHg.available()) {
                // Real hg reads this repository: verify passes and there are 0 revisions that are not full texts (deltas)
                assertThat(TestHg.run(repo, "verify").rc()).as("hg verify").isZero();
                TestHg.Out d = TestHg.run(repo, "debugrevlog", "-c");
                assertThat(d.out()).containsPattern("snapshot\\s+:\\s+60 \\(100\\.00%\\)");
                assertThat(d.out()).containsPattern("deltas\\s+:\\s+0 \\( 0\\.00%\\)");
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }
}
