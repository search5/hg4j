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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.repo.NodemapMode;
import io.github.search5.hg4j.repo.RepositoryFormat;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Rewriting a persistent nodemap with a new uid deletes the old data file ({@code 00changelog-UID.nd}) (S01 F-75). The same holds when the reason for the rewrite
 * is "too much wasted space" (a docket judged unusable used to make the old uid get forgotten, which left the file behind).
 */
class NodemapOldFilesTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static List<String> dataFiles(Path repo) throws Exception {
        try (Stream<Path> s = Files.list(repo.resolve(".hg/store"))) {
            return s.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".nd")).sorted().toList();
        }
    }

    @Test
    void onlyTheCurrentDataFileRemainsAfterManyRewrites() throws Exception {
        Path work = SafeFiles.newTempDir("nodemap-old");
        Path repo = work.resolve("r");
        var env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build();
        try (Hg hg = Hg.init().setDirectory(repo).setFormat(RepositoryFormat.builder().nodemap(NodemapMode.PERSISTENT).build())
                .setOptions(OpenOptions.defaults().environment(env)).call()) {
            NodeId parent = null;
            List<Integer> counts = new ArrayList<>();
            for (int i = 0; i < 60; i++) {
                var c = hg.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(parent)).setUser(USER)
                        .setMessage("c" + i).setDate(WHEN.plusSeconds(i)).setAllowEmpty(true);
                parent = c.call().node();
                counts.add(dataFiles(repo).size());
            }
            assertThat(dataFiles(repo)).as(dataFiles(repo) + " " + counts).hasSize(1);
            assertThat(counts).doesNotContain(0).allMatch(n -> n <= 2); // at most two right after a commit, and exactly one once everything has finished, as asserted above
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void rollbackOfARewritingCommitStillLeavesAReadableVerifiedRepository() throws Exception {
        Path work = SafeFiles.newTempDir("nodemap-rb");
        Path repo = work.resolve("r");
        var env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build();
        try (Hg hg = Hg.init().setDirectory(repo).setFormat(RepositoryFormat.builder().nodemap(NodemapMode.PERSISTENT).build())
                .setOptions(OpenOptions.defaults().environment(env)).call()) {
            NodeId parent = null;
            boolean rolledBack = false;
            for (int i = 0; i < 60 && !rolledBack; i++) {
                List<String> before = i == 0 ? List.of() : dataFiles(repo);
                NodeId node = hg.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(parent)).setUser(USER)
                        .setMessage("c" + i).setDate(WHEN.plusSeconds(i))
                        .addChange(new io.github.search5.hg4j.write.FileChange.Put("f" + i, io.github.search5.hg4j.FileContent
                                .of(("v" + i).getBytes(java.nio.charset.StandardCharsets.UTF_8)), null))
                        .call().node();
                List<String> after = dataFiles(repo);
                if (i > 0 && !after.equals(before)) { // rewritten with a new uid
                    hg.rollback().call();
                    assertThat(hg.tip().call()).isEqualTo(parent);
                    var report = hg.verify().call();
                    assertThat(report.ok()).as(report.toString()).isTrue();
                    rolledBack = true;
                }
                parent = node;
            }
            assertThat(rolledBack).isTrue();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
