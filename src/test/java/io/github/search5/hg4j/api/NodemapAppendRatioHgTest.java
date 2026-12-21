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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S01 F-75a: the unused bytes of a nodemap docket are always below 10% of the data length (when that would be exceeded, the nodemap is rewritten from scratch). */
class NodemapAppendRatioHgTest {
    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    @Test
    void unusedBytesStayBelowTenPercentOfTheData() throws Exception {
        assumeTrue(TestHg.available());
        Path root = SafeFiles.newTempDir("nmratio");
        try {
            Path repo = root.resolve("r");
            TestHg.Out init = TestHg.run(root, "--config", "format.use-persistent-nodemap=true", "--config",
                    "storage.revlog.persistent-nodemap.slow-path=allow", "init", repo.toString());
            assertThat(init.rc()).as(init.out()).isZero();
            int appended = 0;
            try (Hg hg = Hg.open(repo, options())) {
                NodeId parent = null;
                for (int i = 0; i < 150; i++) {
                    parent = hg.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(parent))
                            .setUser(new HgUser("T <t@example.org>")).setMessage("c" + i)
                            .setDate(OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC))
                            .addChange(new FileChange.Put("f", FileContent.of(("v" + i + "\n").getBytes(StandardCharsets.UTF_8)), null))
                            .call().node();
                    for (String name : new String[] {"00changelog.n", "00manifest.n"}) {
                        if (!Files.exists(repo.resolve(".hg/store").resolve(name))) {
                            continue; // the manifest's nodemap appears only after the manifest has been split
                        }
                        ByteBuffer d = ByteBuffer.wrap(Files.readAllBytes(repo.resolve(".hg/store").resolve(name)));
                        long length = d.getLong(10);
                        long unused = d.getLong(18);
                        assertThat(unused * 10).as("%s after %d: unused %d of %d", name, i, unused, length).isLessThan(length);
                        if (unused > 0) {
                            appended++;
                        }
                    }
                }
            }
            assertThat(appended).as("이어 쓰기도 일어난다").isPositive();
            TestHg.Out c = TestHg.run(repo, "--config", "storage.revlog.persistent-nodemap.slow-path=allow", "debugnodemap", "--check");
            assertThat(c.rc()).as(c.out()).isZero();
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
