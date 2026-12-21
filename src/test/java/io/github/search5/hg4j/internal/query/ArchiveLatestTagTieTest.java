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
package io.github.search5.hg4j.internal.query;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S11 A-7, A-7a: a tie for the latest tag (same distance and same T timestamp) follows p1 regardless of N. The expected values come
 * from a real {@code hg archive} run on the same repository, so the tests need hg and are skipped without it.
 */
class ArchiveLatestTagTieTest {
    private static void commit(Path r, String file) throws Exception {
        Files.writeString(r.resolve(file), file + "\n");
        assertThat(TestHg.run(r, "ci", "-qAm", file, "-d", "0 0").rc()).isZero();
    }

    private static String node(Path r) throws Exception {
        return TestHg.run(r, "log", "-r", ".", "-T", "{node}").out().trim();
    }

    /** Builds one branch: commit T_k, a {@code .hgtags} commit, then {@code after} further commits. Returns the tip node and the tag line. */
    private static String[] branch(Path r, int k, int after) throws Exception {
        TestHg.run(r, "up", "-qC", "0");
        commit(r, "t" + k);
        String line = node(r) + " t" + k + "\n";
        Files.writeString(r.resolve(".hgtags"), line);
        assertThat(TestHg.run(r, "ci", "-qAm", "tag" + k, "-d", "0 0").rc()).isZero();
        for (int i = 0; i < after; i++) {
            commit(r, "after" + k + i);
        }
        return new String[] {node(r), line};
    }

    @Test
    void aTieFollowsTheFirstParent() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        // {number of commits after the tag on branch 1, number of commits after the tag on branch 2}
        int[][] shapes = {{0, 0}, {1, 0}, {0, 1}};
        List<String> failures = new ArrayList<>();
        for (int[] shape : shapes) {
            for (boolean firstIsOne : new boolean[] {true, false}) {
                Path work = SafeFiles.newTempDir("tie-");
                try {
                    TestHg.run(work, "init", "r");
                    Path r = work.resolve("r");
                    commit(r, "root");
                    String[] one = branch(r, 1, shape[0]);
                    String[] two = branch(r, 2, shape[1]);
                    TestHg.run(r, "up", "-qC", firstIsOne ? one[0] : two[0]);
                    TestHg.run(r, "merge", "-q", "--tool", ":other", firstIsOne ? two[0] : one[0]);
                    Files.writeString(r.resolve(".hgtags"), one[1] + two[1]);
                    assertThat(TestHg.run(r, "ci", "-qm", "merge", "-d", "0 0").rc()).isZero();
                    TestHg.run(r, "archive", "-r", ".", "-t", "files", "../out");
                    String want = Files.readString(work.resolve("out/.hg_archival.txt"));
                    Query q = Query.of(RepoState.of(OpenRepo.open(r, HgEnvironment.builder().build())), io.github.search5.hg4j.HgScope.VISIBLE);
                    String got = new String(ArchiveMeta.text(q, q.resolve("tip").rev()), StandardCharsets.UTF_8);
                    assertThat(want).contains("latesttag: " + (firstIsOne ? "t1" : "t2") + "\n");
                    if (!got.equals(want)) {
                        failures.add(shape[0] + "," + shape[1] + " p1=" + (firstIsOne ? 1 : 2) + " got [" + got + "] want [" + want + "]");
                    }
                } finally {
                    SafeFiles.deleteTree(work);
                }
            }
        }
        assertThat(failures).isEmpty();
    }

    /** Compares all 128 scenes of A-7a (0 or 1 commits before and after the tag, T timestamp 0 or 100, p1) with a real {@code hg archive}. */
    @Test
    @org.junit.jupiter.api.Tag("slow")
    void allScenesOfTheTieRuleMatchHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        List<String> failures = new ArrayList<>();
        for (int bits = 0; bits < 128; bits++) {
            Path work = SafeFiles.newTempDir("tie-all-");
            try {
                TestHg.run(work, "init", "r");
                Path r = work.resolve("r");
                commit(r, "root");
                String[][] ends = new String[2][];
                for (int k = 0; k < 2; k++) {
                    int before = bits >> k & 1;
                    int after = bits >> (2 + k) & 1;
                    int time = (bits >> (4 + k) & 1) * 100;
                    TestHg.run(r, "up", "-qC", "0");
                    for (int i = 0; i < before; i++) {
                        commit(r, "before" + k);
                    }
                    Files.writeString(r.resolve("t" + k), "t\n");
                    assertThat(TestHg.run(r, "ci", "-qAm", "t" + k, "-d", time + " 0").rc()).isZero();
                    String line = node(r) + " t" + k + "\n";
                    Files.writeString(r.resolve(".hgtags"), line);
                    assertThat(TestHg.run(r, "ci", "-qAm", "tag" + k, "-d", "0 0").rc()).isZero();
                    for (int i = 0; i < after; i++) {
                        commit(r, "after" + k);
                    }
                    ends[k] = new String[] {node(r), line};
                }
                int p1 = bits >> 6;
                TestHg.run(r, "up", "-qC", ends[p1][0]);
                TestHg.run(r, "merge", "-q", "--tool", ":other", ends[1 - p1][0]);
                Files.writeString(r.resolve(".hgtags"), ends[0][1] + ends[1][1]);
                assertThat(TestHg.run(r, "ci", "-qm", "merge", "-d", "0 0").rc()).isZero();
                TestHg.run(r, "archive", "-r", ".", "-t", "files", "../out");
                String want = Files.readString(work.resolve("out/.hg_archival.txt"));
                Query q = Query.of(RepoState.of(OpenRepo.open(r, HgEnvironment.builder().build())), io.github.search5.hg4j.HgScope.VISIBLE);
                String got = new String(ArchiveMeta.text(q, q.resolve("tip").rev()), StandardCharsets.UTF_8);
                if (!got.equals(want)) {
                    failures.add(bits + " got [" + got + "] want [" + want + "]");
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
        assertThat(failures).isEmpty();
    }
}
