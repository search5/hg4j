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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S02 A-36a: permissions of files created outside a transaction (nodemap and undo copies follow the store, LFS objects get only the umask; existing files keep their mode). */
class InheritedModeOutsideTxnHgTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static int mode(Path p) throws IOException {
        return (Integer) Files.getAttribute(p, "unix:mode") & 07777;
    }

    private static NodeId commit(Hg hg, NodeId parent, String path, String text) throws Exception {
        return hg.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(parent)).setUser(USER)
                .setMessage("x").setDate(WHEN)
                .addChange(new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null)).call().node();
    }

    @Test
    void nodemapUndoCopiesAndLfsObjectsFollowTheStore() throws Exception {
        assumeTrue(TestHg.available());
        Path root = SafeFiles.newTempDir("imode2");
        try {
            Path repo = root.resolve("r");
            TestHg.Out init = TestHg.run(root, "--config", "format.use-persistent-nodemap=true", "--config",
                    "storage.revlog.persistent-nodemap.slow-path=allow", "init", repo.toString());
            assertThat(init.rc()).as(init.out()).isZero();
            Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nlfs=\n[lfs]\ntrack=path:big\n");
            // a value with only the umask applied (files and directories newly created by this JVM)
            Files.setAttribute(repo.resolve(".hg"), "unix:mode", 0750);
            Files.setAttribute(repo.resolve(".hg/store"), "unix:mode", 0770);
            Path store = repo.resolve(".hg/store");
            Path requires = store.resolve("requires");
            Files.setAttribute(requires, "unix:mode", 0640);
            try (Hg hg = Hg.open(repo, options())) {
                NodeId a = commit(hg, null, "a", "a\n");
                commit(hg, a, "big", "large\n");
            }
            assertThat(Files.readString(requires)).contains("lfs\n");
            assertThat(mode(requires)).as("있던 파일의 권한을 지킨다").isEqualTo(0640);
            List<Path> data;
            try (Stream<Path> s = Files.list(store)) {
                data = s.filter(p -> p.getFileName().toString().endsWith(".nd")
                        || p.getFileName().toString().endsWith(".n")
                        || p.getFileName().toString().startsWith("undo.backup.")).sorted().toList();
            }
            assertThat(data).anyMatch(p -> p.toString().endsWith(".nd")).anyMatch(p -> p.toString().endsWith("00changelog.n"))
                    .anyMatch(p -> p.getFileName().toString().startsWith("undo.backup."));
            for (Path p : data) {
                assertThat(Integer.toOctalString(mode(p))).as(p.getFileName().toString()).isEqualTo("660");
            }
            Path lfs = store.resolve("lfs");
            try (Stream<Path> s = Files.walk(lfs)) {
                for (Path p : s.toList()) {
                    assertThat(mode(p)).as(p.toString()).isEqualTo(Files.isDirectory(p) ? 0770 : 0660);
                }
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
