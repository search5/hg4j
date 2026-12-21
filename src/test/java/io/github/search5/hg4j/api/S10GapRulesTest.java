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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** S10 gap filling: B-29, B-30, B-31 (N02 implementation test items 1 to 5) phase rules of file unbundle, B-9 phases.new-commit and unbundle, B-21 pull does not change the phase of the source. */
class S10GapRulesTest {
    private static RepoBundle repos;
    private Path work;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")), "hg 가 없다");
        synchronized (S10GapRulesTest.class) {
            if (repos == null) {
                repos = Vectors.bundle("S08", "repos.tar.xz");
            }
        }
        work = SafeFiles.newTempDir("s10gap-");
    }

    @AfterEach
    void tearDown() throws IOException {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private Path copy(String name, String as) throws IOException {
        Path src = repos.master().resolve(name);
        if (Files.isDirectory(src)) {
            S08VectorTest.copyTree(src, work.resolve(as));
        } else {
            Files.copy(src, work.resolve(as));
        }
        return work.resolve(as);
    }

    private Map<String, String> phases(Path repo) throws Exception {
        S08VectorTest.Run r = S08VectorTest.hg(work, S08VectorTest.repoArgs(repo, "log", "--hidden", "-r", "sort(all(), node)", "-T",
                "{node} {phase}\n"));
        Map<String, String> m = new LinkedHashMap<>();
        for (String l : r.out().split("\n")) {
            if (!l.isBlank()) {
                String[] w = l.split(" ");
                m.put(w[0], w[1]);
            }
        }
        return m;
    }

    private Map<String, String> unbundle(String dstName, String bundleName) throws Exception {
        Path dst = copy(dstName, "dst-" + dstName + "-" + bundleName);
        Path bundle = copy(bundleName, bundleName + "-" + dstName);
        Map<String, String> before = phases(dst);
        try (Hg h = Hg.open(dst)) {
            h.unbundle().setSource(bundle).call();
        }
        Map<String, String> after = phases(dst);
        // B-29, B-31: the phase of a changeset that already existed is neither raised nor lowered
        before.forEach((node, phase) -> assertThat(after.get(node)).as(dstName + " <- " + bundleName + " " + node).isEqualTo(phase));
        Map<String, String> added = new LinkedHashMap<>(after);
        before.keySet().forEach(added::remove);
        return added;
    }

    // ---- S10 B-29, B-31, N02 (implementation test items 1, 2, 3, 5): a file unbundle does not change the phase of a changeset that already existed
    @Test
    void b29b31FileUnbundleNeverChangesThePhaseOfExistingChangesets() throws Exception {
        for (String[] pair : new String[][] {{"secretdst", "b-v3.hg"}, {"secretdst", "b-v2.hg"}, {"drafts", "b-v3.hg"}, {"drafts", "b-np3.hg"},
                {"src", "b-np3.hg"}, {"src", "b-v3.hg"}, {"part", "b-v3.hg"}, {"part", "b-np3.hg"}}) {
            unbundle(pair[0], pair[1]);
        }
    }

    // ---- S10 B-30: a bundle without phase information (v2): new changesets are draft (they stay draft even in a publishing repository)
    @Test
    void b30NewChangesetsFromABundleWithoutPhaseInfoAreDraft() throws Exception {
        Map<String, String> added = unbundle("empty", "b-v2.hg");
        assertThat(added).isNotEmpty();
        assertThat(added.values()).containsOnly("draft");
    }

    // ---- S10 B-9: phases.new-commit applies only to commits (not to unbundle)
    @Test
    void b9PhasesNewCommitDoesNotApplyToUnbundle() throws Exception {
        Path dst = copy("empty", "dst-newcommit");
        Files.writeString(dst.resolve(".hg/hgrc"), "[phases]\nnew-commit = secret\n", java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND);
        Path bundle = copy("b-v2.hg", "b-v2-newcommit.hg");
        try (Hg h = Hg.open(dst)) {
            h.unbundle().setSource(bundle).call();
        }
        Map<String, String> after = phases(dst);
        assertThat(after).isNotEmpty();
        assertThat(after.values()).containsOnly("draft");
    }

    // ---- S10 B-21: pulling from a source does not change the phase of the source (server) repository
    @Test
    void b21PullingFromARepositoryDoesNotChangeItsPhases() throws Exception {
        for (String srcName : new String[] {"src", "drafts", "secretdst"}) {
            Path src = copy(srcName, "s-" + srcName);
            Path dst = copy("empty", "d-" + srcName);
            Map<String, String> before = phases(src);
            var env = io.github.search5.hg4j.HgEnvironment.builder()
                    .addressPolicy(io.github.search5.hg4j.transport.AddressPolicy.builder().allowLocalSources(true).build()).build();
            try (Hg h = Hg.open(dst, io.github.search5.hg4j.OpenOptions.defaults().environment(env))) {
                h.pull().setSource(src.toString()).call();
            }
            assertThat(phases(src)).as(srcName).isEqualTo(before);
        }
    }
}
