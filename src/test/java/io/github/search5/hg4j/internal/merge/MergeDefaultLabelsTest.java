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

import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.ConflictedFile;
import io.github.search5.hg4j.model.GraftOutcome;
import io.github.search5.hg4j.model.MergeOutcome;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * The default conflict marker labels are the ones Mercurial 7.2 uses for the corresponding command (observed with a one-line
 * conflict): merge and squash {@code working copy}/{@code merge rev}, graft {@code local}/{@code graft}. A label that the
 * application passes is used as given, an empty one stays empty, and {@code null} means the command's default.
 */
class MergeDefaultLabelsTest {
    private Path dir;
    private Path repo;
    private NodeId left;
    private NodeId right;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        dir = SafeFiles.newTempDir("deflabels-");
        repo = dir.resolve("r");
        assertThat(TestHg.run(dir, "init", repo.toString()).rc()).isZero();
        Files.writeString(repo.resolve("f"), "a\nbase\nz\n");
        assertThat(TestHg.run(repo, "ci", "-qAm", "base", "-d", "0 0").rc()).isZero();
        Files.writeString(repo.resolve("f"), "a\nleft\nz\n");
        assertThat(TestHg.run(repo, "ci", "-qm", "left", "-d", "1 0").rc()).isZero();
        assertThat(TestHg.run(repo, "up", "-q", "0").rc()).isZero();
        Files.writeString(repo.resolve("f"), "a\nright\nz\n");
        assertThat(TestHg.run(repo, "ci", "-qm", "right", "-d", "2 0").rc()).isZero();
        left = NodeId.fromHex(TestHg.run(repo, "log", "-r", "1", "-T", "{node}").out().trim());
        right = NodeId.fromHex(TestHg.run(repo, "log", "-r", "2", "-T", "{node}").out().trim());
    }

    @AfterEach
    void tearDown() throws Exception {
        if (dir != null) {
            SafeFiles.deleteTree(dir);
        }
    }

    private static String text(List<ConflictedFile> files) throws Exception {
        assertThat(files).hasSize(1);
        try (java.io.InputStream in = files.get(0).openMarkedText()) {
            return new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    private static String marked(String ours, String theirs) {
        return "a\n<<<<<<< " + ours + "\nleft\n=======\nright\n>>>>>>> " + theirs + "\nz\n";
    }

    private static final HgUser USER = new HgUser("t <t@x>");

    @Test
    void mergeUsesWorkingCopyAndMergeRev() throws Exception {
        try (Hg hg = Hg.open(repo)) {
            MergeOutcome o = hg.merge().setP1(left).setP2(right).setUser(USER).setMessage("m").setDate(java.time.OffsetDateTime.of(1970, 1, 1, 0, 0, 5, 0, java.time.ZoneOffset.UTC)).call();
            assertThat(text(((MergeOutcome.Conflicted) o).files())).isEqualTo(marked("working copy", "merge rev"));
            MergeOutcome dry = hg.merge().setP1(left).setP2(right).setUser(USER).setMessage("m").setDate(java.time.OffsetDateTime.of(1970, 1, 1, 0, 0, 5, 0, java.time.ZoneOffset.UTC)).setDryRun(true).call();
            assertThat(text(((MergeOutcome.Conflicted) dry).files())).isEqualTo(marked("working copy", "merge rev"));
        }
    }

    @Test
    void squashUsesTheMergeLabels() throws Exception {
        try (Hg hg = Hg.open(repo)) {
            MergeOutcome o = hg.squash().setP1(left).setP2(right).setUser(USER).setMessage("m").setDate(java.time.OffsetDateTime.of(1970, 1, 1, 0, 0, 5, 0, java.time.ZoneOffset.UTC)).call();
            assertThat(text(((MergeOutcome.Conflicted) o).files())).isEqualTo(marked("working copy", "merge rev"));
        }
    }

    @Test
    void treeMergeUsesTheMergeLabels() throws Exception {
        try (Hg hg = Hg.open(repo)) {
            assertThat(text(hg.treeMerge().setOurs(left).setTheirs(right).call().conflicts()))
                    .isEqualTo(marked("working copy", "merge rev"));
        }
    }

    @Test
    void graftUsesLocalAndGraft() throws Exception {
        try (Hg hg = Hg.open(repo)) {
            GraftOutcome o = hg.graft().setDestination(left).setSources(List.of(right)).setUser(USER).call();
            assertThat(text(((GraftOutcome.Conflicted) o).files())).isEqualTo(marked("local", "graft"));
        }
    }

    @Test
    void labelsFromTheApplicationAreUsedAsGivenAndNullMeansTheDefault() throws Exception {
        try (Hg hg = Hg.open(repo)) {
            assertThat(text(hg.treeMerge().setOurs(left).setTheirs(right).setMarkerLabels("Yours", "Theirs").call().conflicts()))
                    .isEqualTo(marked("Yours", "Theirs"));
            assertThat(text(hg.treeMerge().setOurs(left).setTheirs(right).setMarkerLabels(null, "T").call().conflicts()))
                    .isEqualTo(marked("working copy", "T"));
            assertThat(text(hg.treeMerge().setOurs(left).setTheirs(right).setMarkerLabels(null, null).call().conflicts()))
                    .isEqualTo(marked("working copy", "merge rev"));
            assertThat(text(hg.treeMerge().setOurs(left).setTheirs(right).setMarkerLabels("", "").call().conflicts()))
                    .isEqualTo("a\n<<<<<<<\nleft\n=======\nright\n>>>>>>>\nz\n");
            MergeOutcome o = hg.squash().setP1(left).setP2(right).setUser(USER).setMessage("m").setDate(java.time.OffsetDateTime.of(1970, 1, 1, 0, 0, 5, 0, java.time.ZoneOffset.UTC)).setMarkerLabels("A", null).call();
            assertThat(text(((MergeOutcome.Conflicted) o).files())).isEqualTo(marked("A", "merge rev"));
            GraftOutcome g = hg.graft().setDestination(left).setSources(List.of(right)).setUser(USER).setMarkerLabels(null, "G").call();
            assertThat(text(((GraftOutcome.Conflicted) g).files())).isEqualTo(marked("local", "G"));
        }
    }

    @Test
    void theInternalRequestDefaultsAreTheMergeLabelsToo() {
        assertThat(new TreeMerge.Options().labelOurs).isEqualTo("working copy".getBytes(StandardCharsets.US_ASCII));
        assertThat(new TreeMerge.Options().labelTheirs).isEqualTo("merge rev".getBytes(StandardCharsets.US_ASCII));
        assertThat(new MergeLander.Request().labelOurs).isEqualTo("working copy".getBytes(StandardCharsets.US_ASCII));
        assertThat(new MergeLander.Request().labelTheirs).isEqualTo("merge rev".getBytes(StandardCharsets.US_ASCII));
    }
}
