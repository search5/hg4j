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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.model.MergeWarning;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.FileMode;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** O-9: warnings that are not conflicts (renamed under a different name, delete versus rename, an executable-bit difference with no base) are returned in the tree merge result. */
class MergeWarningsTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static Hg newRepo(Path dir) throws Exception {
        return Hg.init().setDirectory(dir).setOptions(OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build())).call();
    }

    private static String commit(Hg hg, String parent, String msg, FileChange... ch) throws Exception {
        var c = hg.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(NodeId.fromHex(parent))).setUser(USER)
                .setMessage(msg).setDate(WHEN);
        for (FileChange f : ch) {
            c.addChange(f);
        }
        return c.call().node().toHex();
    }

    private static FileContent t(String s) {
        return FileContent.of(s.getBytes());
    }

    @Test
    void 경고가_결과에_실린다() throws Exception {
        Path work = SafeFiles.newTempDir("mw");
        try (Hg hg = newRepo(work.resolve("r"))) {
            String base = commit(hg, null, "base", new FileChange.Put("a", t("1\n2\n3\n"), null), new FileChange.Put("k", t("k\n"), null));
            String left = commit(hg, base, "mv b", new FileChange.Rename("a", "b", null, null));
            String right = commit(hg, base, "mv z", new FileChange.Rename("a", "z", null, null));
            var r = hg.treeMerge().setOurs(NodeId.fromHex(left)).setTheirs(NodeId.fromHex(right)).call();
            assertThat(r.warnings()).extracting(MergeWarning::kind).contains(MergeWarning.Kind.RENAMED_DIFFERENTLY);
            String gone = commit(hg, base, "rm a", new FileChange.Delete("a"));
            var r2 = hg.treeMerge().setOurs(NodeId.fromHex(gone)).setTheirs(NodeId.fromHex(left)).call();
            assertThat(r2.warnings()).extracting(MergeWarning::kind).contains(MergeWarning.Kind.DELETE_VS_RENAME);
            String x1 = commit(hg, base, "add f", new FileChange.Put("f", t("same\n"), FileMode.EXECUTABLE));
            String x2 = commit(hg, base, "add f2", new FileChange.Put("f", t("same\n"), FileMode.REGULAR));
            var r3 = hg.treeMerge().setOurs(NodeId.fromHex(x1)).setTheirs(NodeId.fromHex(x2)).call();
            assertThat(r3.conflicts()).isEmpty();
            assertThat(r3.warnings()).extracting(MergeWarning::kind).containsExactly(MergeWarning.Kind.EXECUTABLE_BIT_DIFFERS);
            assertThat(r3.warnings().get(0).path()).isEqualTo("f");
            assertThat(hg.treeMerge().setOurs(NodeId.fromHex(x1)).setTheirs(NodeId.fromHex(left)).call().warnings()).isEmpty();
            assertThat(List.of(r.warnings().get(0).path())).containsAnyOf("a");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
