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
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.model.TreeMergeResult;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S13 M-8 / T17-5 (many-files): merging a repository whose manifest is large (100,000 files) finishes under {@code -Xmx256m} without creating an object per file.
 * S13 M-7 / T17-8 (many-conflicts): even with 20,000 conflicting files the merge does not keep all contents and still reports the complete conflict list (O-7). Tagged heavy (256 MiB heap).
 */
class MergeManyFilesHeavyTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static FileChange put(String path, String text) {
        return new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null);
    }

    @Test
    @Tag("heavy")
    void S13_M_8_T17_5_파일_10만_개_저장소의_병합은_큰_힙_없이_끝난다() throws Exception {
        int files = 100_000;
        Path w = SafeFiles.newTempDir("many-files");
        try (Hg hg = Hg.init().setDirectory(w.resolve("r")).setOptions(options()).call()) {
            // the base is built from ten commits of 10,000 files each (the test targets the manifest comparison of a merge; a single 100,000-file commit is covered by CommitManyFilesHeavyTest)
            int batch = 10_000;
            NodeId b = null;
            for (int from = 0; from < files; from += batch) {
                var c = hg.commit().setParent(b == null ? new ParentSpec.Root() : new ParentSpec.Node(b)).setUser(USER).setMessage("base " + from).setDate(WHEN);
                for (int i = from; i < from + batch; i++) {
                    c.addChange(put(String.format("d%03d/f%06d", i % 1000, i), "base " + i + "\n"));
                }
                b = c.call().node();
            }
            NodeId p1 = hg.commit().setParent(new ParentSpec.Node(b)).setUser(USER).setMessage("p1").setDate(WHEN)
                    .addChange(put(String.format("d%03d/f%06d", 0, 0), "ours\n")).call().node();
            NodeId p2 = hg.commit().setParent(new ParentSpec.Node(b)).setUser(USER).setMessage("p2").setDate(WHEN)
                    .addChange(put(String.format("d%03d/f%06d", (files - 1) % 1000, files - 1), "theirs\n")).call().node();
            TreeMergeResult t = hg.treeMerge().setOurs(p1).setTheirs(p2).call();
            assertThat(t.conflicts()).isEmpty();
            assertThat(t.additions()).hasSize(1);
            MergeOutcome m = hg.merge().setP1(p1).setP2(p2).setUser(USER).setMessage("m").setDate(WHEN).call();
            assertThat(m).isInstanceOf(MergeOutcome.Created.class);
            // a graft in the same repository also finishes within the same heap
            assertThat(hg.graft().setDestination(p1).setSources(java.util.List.of(p2)).setUser(USER).setDate(WHEN).call())
                    .isInstanceOf(io.github.search5.hg4j.model.GraftOutcome.Applied.class);
            // a squash in the same repository also finishes within the same heap (M-8 is thereby confirmed for merge, graft and squash alike)
            assertThat(hg.squash().setP1(p1).setP2(p2).setUser(USER).setMessage("sq").setDate(WHEN).call())
                    .isInstanceOf(MergeOutcome.Created.class);
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    @Test
    @Tag("heavy")
    void S13_M_7_T17_8_충돌_파일_2만_개도_충돌_목록_전부를_낸다() throws Exception {
        int files = 20_000;
        Path w = SafeFiles.newTempDir("many-conflicts");
        try (Hg hg = Hg.init().setDirectory(w.resolve("r")).setOptions(options()).call()) {
            var base = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN);
            for (int i = 0; i < files; i++) {
                base.addChange(put(String.format("c/f%05d", i), "l1\nl2\nl3\n"));
            }
            NodeId b = base.call().node();
            var ours = hg.commit().setParent(new ParentSpec.Node(b)).setUser(USER).setMessage("ours").setDate(WHEN);
            var theirs = hg.commit().setParent(new ParentSpec.Node(b)).setUser(USER).setMessage("theirs").setDate(WHEN);
            for (int i = 0; i < files; i++) {
                ours.addChange(put(String.format("c/f%05d", i), "ours\nl2\nl3\n"));
                theirs.addChange(put(String.format("c/f%05d", i), "theirs\nl2\nl3\n"));
            }
            NodeId p1 = ours.call().node();
            NodeId p2 = theirs.call().node();
            TreeMergeResult t = hg.treeMerge().setOurs(p1).setTheirs(p2).call();
            assertThat(t.conflicts()).hasSize(files);
            MergeOutcome m = hg.merge().setP1(p1).setP2(p2).setUser(USER).setMessage("m").setDate(WHEN).call();
            assertThat(m).isInstanceOf(MergeOutcome.Conflicted.class);
            assertThat(((MergeOutcome.Conflicted) m).files()).hasSize(files);
        } finally {
            SafeFiles.deleteTree(w);
        }
    }
}
