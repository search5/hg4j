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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S02 A-67, S03 5.3: with the setting {@code ui.rollback=false}, rollback, including a dry run, is rejected before the lock and the lock hooks. Real hg 7.2 prints
 * {@code abort: rollback is disabled because it is unsafe} and exits with 255, leaving the repository and the undo data unchanged (observed 2026-12-06).
 */
class RollbackDisabledTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final String LOG_HOOKS = "[hooks]\nprewlock = echo prewlock >> .hg/hooklog\nprelock = echo prelock >> .hg/hooklog\n";

    private Path root;
    private Path repo;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build());
    }

    private static NodeId put(Hg hg, ParentSpec parent, String text) throws Exception {
        return hg.commit().setParent(parent).setUser(USER).setMessage(text).setDate(WHEN)
                .addChange(new FileChange.Put("a.txt", FileContent.of((text + "\n").getBytes(StandardCharsets.UTF_8)), null)).call().node();
    }

    @BeforeEach
    void setUp() throws Exception {
        root = SafeFiles.newTempDir("rbdis");
        repo = root.resolve("r");
        try (Hg hg = Hg.init().setDirectory(repo).setOptions(options()).call()) {
            NodeId a = put(hg, new ParentSpec.Root(), "a");
            put(hg, new ParentSpec.Node(a), "b");
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(root);
    }

    private void config(String text) throws Exception {
        Files.writeString(repo.resolve(".hg/hgrc"), text + LOG_HOOKS, StandardCharsets.UTF_8);
    }

    @Test
    void falseRejectsBeforeAnyLockHookAndLeavesUndoAlone() throws Exception {
        config("[ui]\nrollback = false\n");
        for (boolean dry : new boolean[] {false, true}) {
            try (Hg hg = Hg.open(repo, options())) {
                assertThatThrownBy(() -> hg.rollback().setDryRun(dry).call()).as("dry=" + dry)
                        .isInstanceOfSatisfying(HgRejectedException.class, e -> {
                            assertThat(e.kind()).isEqualTo(HgErrorKind.USAGE);
                            assertThat(e.getMessage()).contains("rollback is disabled because it is unsafe");
                        });
            }
        }
        assertThat(repo.resolve(".hg/hooklog")).doesNotExist();
        assertThat(repo.resolve(".hg/store/undo")).exists();
    }

    @Test
    void realHgSaysTheSameAndRunsNoLockHook() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        config("[ui]\nrollback = false\n");
        for (String[] args : new String[][] {{"rollback"}, {"rollback", "-n"}}) {
            TestHg.Out out = TestHg.run(repo, args);
            assertThat(out.rc()).isEqualTo(255);
            assertThat(out.out()).startsWith("abort: rollback is disabled because it is unsafe\n");
        }
        assertThat(repo.resolve(".hg/hooklog")).doesNotExist();
    }

    @Test
    void trueAndAbsentStillRollBack() throws Exception {
        config("[ui]\nrollback = true\n");
        try (Hg hg = Hg.open(repo, options())) {
            assertThat(hg.rollback().call().applied()).isTrue();
        }
    }

    @Test
    void nothingToRollBackRunsLockHooksAndRejectsLikeHg() throws Exception {
        Path empty = root.resolve("empty");
        Hg.init().setDirectory(empty).setOptions(options()).call().close();
        Files.writeString(empty.resolve(".hg/hgrc"), LOG_HOOKS, StandardCharsets.UTF_8);
        try (Hg hg = Hg.open(empty, options())) {
            assertThatThrownBy(() -> hg.rollback().call())
                    .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.NOCHANGE));
        }
        assertThat(Files.readAllLines(empty.resolve(".hg/hooklog"))).containsExactly("prewlock", "prelock");
        assumeThat(TestHg.available()).isTrue();
        for (String[] args : new String[][] {{"rollback"}, {"rollback", "-n"}}) {
            TestHg.Out out = TestHg.run(empty, args);
            assertThat(out.rc()).isEqualTo(1);
            assertThat(out.out()).startsWith("no rollback information available\n");
        }
    }
}
