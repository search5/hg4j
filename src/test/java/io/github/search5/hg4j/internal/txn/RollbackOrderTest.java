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
package io.github.search5.hg4j.internal.txn;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * A-38: a rollback (rollback, recover, abort) truncates the changelog index to its previous length <b>first</b>. If copies such as {@code phaseroots} were restored first,
 * a reader during the rollback would see the new changeset with the old phase (public because no root exists), which would leak a secret changeset as public. The system-call order is
 * recorded with {@code strace -y} and the test checks that the call truncating the index precedes every copy restore (a deterministic test; the concurrent-read test is {@code ConcurrentReadRollbackTest}).
 */
@Tag("serial")
class RollbackOrderTest {
    private Path root;
    private Path repo;

    @BeforeEach
    void setUp() throws Exception {
        assumeThat(ProcSupport.straceAvailable()).isTrue();
        root = SafeFiles.newTempDir("rbo");
        repo = root.resolve("r");
        try (Hg hg = Hg.init().setDirectory(repo).setOptions(ProcSupport.options()).call().includingSecret()) {
            NodeId one = ProcSupport.libCommit(hg, null, "a.txt", "a\n", null);
            hg.commit().setParent(new ParentSpec.Node(one)).setUser(ProcSupport.USER).setMessage("s").setDate(ProcSupport.WHEN)
                    .setPhase(Phase.SECRET).addChange(new FileChange.Put("s.txt", FileContent.of("s\n".getBytes(StandardCharsets.UTF_8)), null))
                    .call();
        }
        assertThat(Files.readString(repo.resolve(".hg/store/phaseroots"))).isNotBlank();
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(root);
    }

    /** Lines of the strace record limited to changing calls ({@code -y} so that paths are visible). */
    private List<String> trace(String childMode) throws Exception {
        Path log = root.resolve("trace.log");
        List<String> cmd = new ArrayList<>(List.of("strace", "-f", "-qq", "-y", "-o", log.toString(), "-e", "trace=" + ProcSupport.MUTATING));
        cmd.addAll(ProcSupport.javaCommand(ProcSupport.Child.class, childMode, repo.toString()));
        ProcSupport.Out o = ProcSupport.run(ProcSupport.env(new ProcessBuilder(cmd), root), 120);
        assertThat(o.rc()).as(o.out()).isZero();
        return Files.readAllLines(log, StandardCharsets.ISO_8859_1);
    }

    private static int firstIndex(List<String> lines, String... needles) {
        for (int i = 0; i < lines.size(); i++) {
            String l = lines.get(i);
            if (l.contains("/.hg/") && !l.contains("ENOENT") && !l.contains("EEXIST")) {
                for (String n : needles) {
                    if (l.contains(n)) {
                        return i;
                    }
                }
            }
        }
        return -1;
    }

    @Test
    void rollbackTruncatesTheChangelogIndexBeforeRestoringPhaserootsOrBookmarks() throws Exception {
        List<String> t = trace("rollback");
        // the call that truncates the index: ftruncate on an fd whose path is visible (or a rename that swaps in a new file instead of truncating)
        int index = firstIndex(t, "ftruncate(", "truncate(");
        int phaseroots = firstIndex(t, "phaseroots");
        int bookmarks = firstIndex(t, "/.hg/bookmarks");
        assertThat(index).as("색인을 자르는 호출이 기록에 있음\n" + String.join("\n", t)).isGreaterThanOrEqualTo(0);
        assertThat(t.get(index)).contains("00changelog.i");
        assertThat(phaseroots).as("phaseroots 복원이 기록에 있음").isGreaterThanOrEqualTo(0);
        assertThat(index).as("색인 자르기가 phaseroots 복원보다 앞서야 함\n" + String.join("\n", t)).isLessThan(phaseroots);
        if (bookmarks >= 0) {
            assertThat(index).as("색인 자르기가 bookmarks 복원보다 앞서야 함").isLessThan(bookmarks);
        }
    }
}
