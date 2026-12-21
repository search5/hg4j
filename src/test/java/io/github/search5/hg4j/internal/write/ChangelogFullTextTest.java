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
 * S01 F-59: changelog 의 모든 개정은 전체 글(base == rev)이다. 실제 hg 7.2 는 같은 커밋 40개의 changelog 를 전부 전체 글(snapshot 100%)로
 * 저장한다(`hg debugrevlog -c`). 결함 후보: 이 라이브러리가 만든 changelog 에는 앞 개정에 대한 delta 로 저장된 개정이 섞인다.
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
                // 실제 hg 가 이 저장소를 읽는다: verify 통과, 전체 글이 아닌 개정(delta) 0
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
