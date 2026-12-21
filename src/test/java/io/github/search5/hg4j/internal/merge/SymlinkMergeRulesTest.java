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
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.ConflictedFile;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.FileMode;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S13 F-10 consistency: link versus link is a {@code symlink} conflict <b>only when the link target texts differ</b>; when they are equal the result is a new revision with two parents,
 * regardless of the base. The three texts are not merged 3-way (even if one side is a new revision whose text equals the base, it is still a conflict). This matches what real hg 7.2 gave when run as a black box
 * (base link a, this side a new revision reverted to a, other side b: {@code unresolved} in both directions; when the base is a regular file and both link texts are equal, the merge succeeds).
 */
class SymlinkMergeRulesTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static Hg newRepo(Path dir) throws Exception {
        return Hg.init().setDirectory(dir).setOptions(OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build())).call();
    }

    private static String link(Hg hg, String parent, String text) throws Exception {
        return put(hg, parent, text, FileMode.SYMLINK);
    }

    private static String put(Hg hg, String parent, String text, FileMode mode) throws Exception {
        ParentSpec p = parent == null ? new ParentSpec.Root() : new ParentSpec.Node(NodeId.fromHex(parent));
        return hg.commit().setParent(p).setUser(USER).setMessage(text).setDate(WHEN).setAllowEmpty(parent != null)
                .addChange(new FileChange.Put("f", FileContent.of(text.getBytes(StandardCharsets.UTF_8)), mode)).call().node().toHex();
    }

    private static MergeOutcome merge(Hg hg, String ours, String theirs) throws Exception {
        return hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m").setDate(WHEN)
                .setDryRun(true).call();
    }

    private static void assertSymlinkConflict(MergeOutcome o) {
        assertThat(o).isInstanceOf(MergeOutcome.Conflicted.class);
        var files = ((MergeOutcome.Conflicted) o).files();
        assertThat(files).hasSize(1);
        assertThat(files.get(0).kind()).isEqualTo(ConflictedFile.Kind.SYMLINK);
    }

    @Test
    void 한쪽_글이_기준과_같은_새_개정이어도_글이_다르면_충돌이다() throws Exception {
        Path work = SafeFiles.newTempDir("sl");
        try (Hg hg = newRepo(work.resolve("r"))) {
            String base = link(hg, null, "a");
            String z = link(hg, base, "z");
            String back = link(hg, z, "a"); // a new revision whose text equals the base
            String other = link(hg, base, "b");
            assertSymlinkConflict(merge(hg, back, other));
            assertSymlinkConflict(merge(hg, other, back));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 글이_같고_node_만_다르면_기준과_무관하게_충돌_없이_부모_둘의_새_개정이다() throws Exception {
        Path work = SafeFiles.newTempDir("sl");
        try (Hg hg = newRepo(work.resolve("r"))) {
            String base = put(hg, null, "plain\n", FileMode.REGULAR);
            String ours = link(hg, base, "x");
            String y = link(hg, base, "y");
            String theirs = link(hg, y, "x");
            MergeOutcome o = merge(hg, ours, theirs);
            assertThat(o).isInstanceOf(MergeOutcome.Created.class);
            // the same holds when the base is a link
            String lbase = link(hg, null, "a");
            String lo = link(hg, lbase, "x");
            String ly = link(hg, lbase, "y");
            String lt = link(hg, ly, "x");
            assertThat(merge(hg, lo, lt)).isInstanceOf(MergeOutcome.Created.class);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 글이_같으면_실제_hg_와_같은_부모_둘의_filelog_개정을_쓴다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("sl");
        try (Hg hg = newRepo(work.resolve("r"))) {
            String base = put(hg, null, "plain\n", FileMode.REGULAR);
            String ours = link(hg, base, "x");
            String y = link(hg, base, "y");
            String theirs = link(hg, y, "x");
            var m = (MergeOutcome.Created) hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER)
                    .setMessage("m").setDate(WHEN).call();
            Path repo = work.resolve("r");
            TestHg.Out v = TestHg.run(repo, "verify", "-q");
            assertThat(v.rc()).as(v.out()).isZero();
            TestHg.Out idx = TestHg.run(repo, "debugindex", "f");
            // the last revision has p1 = this side's revision and p2 = the other side's revision (neither parent is 0)
            String last = idx.out().lines().reduce((a, b) -> b).orElse("");
            assertThat(last).doesNotContain("000000000000 000000000000");
            assertThat(TestHg.run(repo, "cat", "-r", m.node().toHex(), "f").out()).isEqualTo("x");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
