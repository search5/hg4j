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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * The init format settings table of S03: {@code Hg.init} reads the format setting keys and reflects them in the requirements list (public API layer). Keys it does not read are not reflected
 * ({@code format.exp-use-delta-info-flags} is in the same table; {@code experimental.single-head-per-branch} is in the table of S03 section 5 and S07 R-17).
 */
class S03InitKeysTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static TreeSet<String> requiresAfterInit(Path dir, String section, String name, String value) throws Exception {
        HgEnvironment.Builder b = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"));
        if (name != null) {
            b.configOverride(section, name, value);
        }
        Hg.init().setDirectory(dir).setOptions(OpenOptions.defaults().environment(b.build())).call().close();
        TreeSet<String> out = new TreeSet<>();
        for (String f : new String[] {".hg/requires", ".hg/store/requires"}) {
            if (Files.exists(dir.resolve(f))) {
                out.addAll(Files.readAllLines(dir.resolve(f)));
            }
        }
        return out;
    }

    @Test
    void S03_K_29_F_9_F_11_F_12_F_13_init_은_형식_키를_요구_목록에_반영한다() throws Exception {
        Path w = SafeFiles.newTempDir("s03init");
        try {
            assertThat(requiresAfterInit(w.resolve("base"), "format", null, null)).doesNotContain("delta-info-revlog", "bookmarksinstore",
                    "persistent-nodemap", "dirstate-v2");
            assertThat(requiresAfterInit(w.resolve("di"), "format", "use-delta-info-flags", "yes")).contains("delta-info-revlog");
            assertThat(requiresAfterInit(w.resolve("bk"), "format", "bookmarks-in-store", "yes")).contains("bookmarksinstore");
            assertThat(requiresAfterInit(w.resolve("nm"), "format", "use-persistent-nodemap", "yes")).contains("persistent-nodemap");
            assertThat(requiresAfterInit(w.resolve("d2"), "format", "use-dirstate-v2", "yes")).contains("dirstate-v2");
            // a key that is not read: even when enabled, the requirements list equals the default
            assertThat(requiresAfterInit(w.resolve("exp"), "format", "exp-use-delta-info-flags", "yes"))
                    .isEqualTo(requiresAfterInit(w.resolve("base2"), "format", null, null));
            assertThat(requiresAfterInit(w.resolve("exp2"), "experimental", "use-delta-info-flags", "yes"))
                    .isEqualTo(requiresAfterInit(w.resolve("base3"), "format", null, null));
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    @Test
    void S03_K_27_single_head_per_branch_는_읽지_않아_head_둘이_되는_커밋을_거절하지_않는다() throws Exception {
        Path w = SafeFiles.newTempDir("s03k27");
        try {
            Path repo = w.resolve("r");
            HgEnvironment env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build();
            Hg.init().setDirectory(repo).setOptions(OpenOptions.defaults().environment(env)).call().close();
            Files.writeString(repo.resolve(".hg/hgrc"), "[experimental]\nsingle-head-per-branch = true\n");
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(env))) {
                NodeId base = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("b").setDate(WHEN)
                        .addChange(new FileChange.Put("a", FileContent.of("a\n".getBytes(StandardCharsets.UTF_8)), null)).call().node();
                NodeId x = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("x").setDate(WHEN)
                        .addChange(new FileChange.Put("x", FileContent.of("x\n".getBytes(StandardCharsets.UTF_8)), null)).call().node();
                NodeId y = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("y").setDate(WHEN)
                        .addChange(new FileChange.Put("y", FileContent.of("y\n".getBytes(StandardCharsets.UTF_8)), null)).call().node();
                assertThat(hg.branches().setBranch(new io.github.search5.hg4j.BranchName("default")).call()).extracting(h -> h.node())
                        .containsExactlyInAnyOrder(x, y);
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }
}
