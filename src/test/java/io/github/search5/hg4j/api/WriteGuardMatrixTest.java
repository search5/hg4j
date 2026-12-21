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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S02 A-43, A-78, A-91: every operation that would write gets the same refusal. A leftover transaction (journal) gives {@code
 * ABANDONED}, and a marker of an interrupted rollback gives {@code ROLLBACK_INCOMPLETE}; a refused operation leaves the repository
 * unchanged and leaves no lock, and reads continue to work (A-44). This includes the source of a fork (A-78). rollback and recover are
 * not covered by this matrix.
 */
class WriteGuardMatrixTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private Path root;
    private Path repo;
    private Path other;
    private Path bundle;
    private NodeId base;
    private NodeId otherTip;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .addressPolicy(io.github.search5.hg4j.transport.AddressPolicy.builder().allowLocalSources(true).build()).build());
    }

    private static NodeId put(Hg hg, ParentSpec parent, String name) throws Exception {
        return hg.commit().setParent(parent).setUser(USER).setMessage(name).setDate(WHEN)
                .addChange(new FileChange.Put(name + ".txt", FileContent.of((name + "\n").getBytes(StandardCharsets.UTF_8)), null))
                .call().node();
    }

    @BeforeEach
    void setUp() throws Exception {
        root = SafeFiles.newTempDir("wgm");
        repo = root.resolve("r");
        other = root.resolve("o");
        bundle = root.resolve("o.hg");
        try (Hg hg = Hg.init().setDirectory(repo).setOptions(options()).call()) {
            base = put(hg, new ParentSpec.Root(), "a");
        }
        try (Hg hg = Hg.init().setDirectory(other).setOptions(options()).call()) {
            NodeId o = put(hg, new ParentSpec.Root(), "a"); // the same first changeset (same node): a related repository
            otherTip = put(hg, new ParentSpec.Node(o), "y");
            hg.bundle().setAll(true).setOutput(bundle).call();
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(root);
    }

    private HgErrorKind kindOf(Callable<?> op) {
        try {
            op.call();
        } catch (HgException e) {
            return e.kind();
        } catch (Exception e) {
            throw new AssertionError("예상 밖의 예외", e);
        }
        return null;
    }

    private Map<String, Callable<?>> writes(Hg hg) {
        Path fork = root.resolve("fork-out");
        Map<String, Callable<?>> m = new java.util.LinkedHashMap<>();
        m.put("tag", () -> hg.tag().setNames(List.of("t")).setUser(USER).setDate(WHEN).setParent(new ParentSpec.Node(base)).call());
        m.put("commit", () -> put(hg, new ParentSpec.Node(base), "b"));
        m.put("bookmark", () -> hg.bookmark().setName("m").setTarget(base).call());
        m.put("phase", () -> hg.phase().setRevisions(List.of(base)).setPhase(Phase.PUBLIC).call());
        m.put("pull", () -> hg.pull().setSource(other.toString()).call());
        m.put("unbundle", () -> hg.unbundle().setSource(bundle).call());
        m.put("rebuildFncache", () -> hg.rebuildFncache().call());
        m.put("warmBranchCache", () -> hg.warmBranchCache().call());
        m.put("fork", () -> hg.fork().setDestination(fork).call());
        return m;
    }

    private void assertEveryWriteRefused(HgErrorKind expected) throws Exception {
        try (Hg hg = Hg.open(repo, options())) {
            for (var e : writes(hg).entrySet()) {
                assertThat(kindOf(e.getValue())).as(e.getKey()).isEqualTo(expected);
            }
            assertThat(hg.tip().call()).as("읽기는 막지 않는다(A-44)").isEqualTo(base);
        }
        assertThat(root.resolve("fork-out")).as("fork 는 아무것도 만들지 않는다").doesNotExist();
        assertThat(repo.resolve(".hg/store/lock")).as("잠금을 남기지 않는다").doesNotExist();
        assertThat(repo.resolve(".hg/wlock")).doesNotExist();
    }

    @Test
    void everyWriteIsRefusedWhileAJournalIsLeftOver() throws Exception {
        Files.writeString(repo.resolve(".hg/store/journal"), "");
        assertEveryWriteRefused(HgErrorKind.ABANDONED);
    }

    @Test
    void everyWriteIsRefusedWhileTheRollbackMarkerExists() throws Exception {
        Files.writeString(repo.resolve(".hg/store/rollback-incomplete"), "");
        assertEveryWriteRefused(HgErrorKind.ROLLBACK_INCOMPLETE);
    }

    @Test
    void withoutLeftoversTheSameWritesSucceed() throws Exception {
        try (Hg hg = Hg.open(repo, options())) {
            for (var e : writes(hg).entrySet()) {
                assertThat(kindOf(e.getValue())).as(e.getKey()).isNull();
            }
            assertThat(hg.tip().call()).isNotEqualTo(base);
        }
    }
}
