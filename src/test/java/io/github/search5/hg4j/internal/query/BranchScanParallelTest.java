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
package io.github.search5.hg4j.internal.query;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * The changelog scan behind {@code branches()}: splitting the read across several threads must produce the same branch list as
 * a single-threaded read. The splitting threshold is lowered to 1 so that a small repository exercises range splitting and the
 * merging of close markers.
 */
class BranchScanParallelTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private Path root;

    @AfterEach
    void tearDown() throws Exception {
        Query.parallelScanMin = 50_000;
        if (root != null) {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    void 나눠_읽어도_한_스레드로_읽은_branch_목록과_같다() throws Exception {
        root = SafeFiles.newTempDir("bsp");
        Path repo = root.resolve("r");
        OpenOptions opts = OpenOptions.defaults().environment(HgEnvironment.builder().build());
        try (Hg hg = Hg.init().setDirectory(repo).setOptions(opts).call()) {
            NodeId prev = null;
            for (int i = 0; i < 61; i++) {
                String br = i < 3 ? "default" : "br" + (i / 3);
                var c = hg.commit().setUser(USER).setMessage("c" + i)
                        .setDate(OffsetDateTime.of(2023, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC).plusMinutes(i))
                        .setParent(prev == null ? new ParentSpec.Root() : new ParentSpec.Node(prev))
                        .setBranch(new BranchName(br))
                        .addChange(new FileChange.Put("f" + i, FileContent.of(("v" + i + "\n").getBytes(StandardCharsets.UTF_8)), null));
                if (i % 3 == 2 && i % 2 == 0) {
                    c.setClose(true);
                }
                prev = c.call().node();
            }
        }
        String serial;
        try (Hg hg = Hg.open(repo, opts)) {
            serial = hg.branches().setIncludeClosed(true).call().toString();
        }
        Query.parallelScanMin = 1;
        String parallel;
        try (Hg hg = Hg.open(repo, opts)) {
            parallel = hg.branches().setIncludeClosed(true).call().toString();
        }
        assertThat(parallel).isEqualTo(serial);
        assertThat(serial).contains("CLOSED");
    }
}
