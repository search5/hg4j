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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** Tests of the hook follow-ups and specification corrections (S08 7.5, S14 C-46, S03 H-17a and others). */
class HookFollowupRulesTest {
    private static final String HG = "/usr/bin/hg";
    private static RepoBundle repos;
    private Path work;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Files.isExecutable(Path.of(HG)), "hg 가 없다");
        synchronized (HookFollowupRulesTest.class) {
            if (repos == null) {
                repos = Vectors.bundle("S08", "repos.tar.xz");
            }
        }
        work = SafeFiles.newTempDir("hkf-");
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

    private static Hg openLocal(Path repo) throws Exception {
        return Hg.open(repo, OpenOptions.defaults().environment(
                HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build()));
    }

    private static void hgrc(Path repo, String text) throws IOException {
        Files.writeString(repo.resolve(".hg/hgrc"), text, StandardOpenOption.APPEND, StandardOpenOption.CREATE);
    }

    private static final String PHASE_LOG = "[hooks]\n"
            + "pretxnclose-phase.t = echo \"pre|$HG_OLDPHASE|$HG_PHASE\" >> phase.log\n"
            + "txnclose-phase.t = echo \"post|$HG_OLDPHASE|$HG_PHASE\" >> phase.log\n";

    // ---- S08 7.5: HG_OLDPHASE of a new changeset is empty
    @Test
    void pullOfNewChangesetsHasEmptyOldPhase() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("empty", "dst");
        hgrc(dst, PHASE_LOG);
        try (Hg h = openLocal(dst)) {
            assertThat(h.pull().setSource(src.toString()).call().newNodes()).isNotEmpty();
        }
        List<String> lines = Files.readAllLines(dst.resolve("phase.log"));
        assertThat(lines).isNotEmpty();
        for (String l : lines) {
            assertThat(l).matches("(pre|post)\\|\\|(public|draft|secret)");
        }
    }

    @Test
    void unbundleOfNewChangesetsHasEmptyOldPhase() throws Exception {
        Path dst = copy("empty", "dst");
        Path bundle = copy("b-v3.hg", "b.hg");
        hgrc(dst, PHASE_LOG);
        try (Hg h = Hg.open(dst)) {
            assertThat(h.unbundle().setSource(bundle).call().newNodes()).isNotEmpty();
        }
        List<String> lines = Files.readAllLines(dst.resolve("phase.log"));
        assertThat(lines).isNotEmpty();
        for (String l : lines) {
            assertThat(l).matches("(pre|post)\\|\\|(public|draft|secret)");
        }
    }

    // ---- S08 8.2: a stream bundle is built only for all; calling without all, or together with a destination, is rejected
    @Test
    void streamBundleIsMadeOnlyForAllAndRefusesSelections() throws Exception {
        Path src = copy("src", "src");
        var stream = io.github.search5.hg4j.transport.BundleSpec.parse("none-v2;stream=v2");
        Path out = work.resolve("s.hg");
        try (Hg h = Hg.open(src)) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> h.bundle().setOutput(out).setSpec(stream).call())
                    .isInstanceOf(io.github.search5.hg4j.errors.HgRejectedException.class);
            assertThat(Files.exists(out)).isFalse();
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> h.bundle().setOutput(out).setSpec(stream).setAll(true)
                    .setDestinationPath(work.resolve("elsewhere")).call())
                    .isInstanceOf(io.github.search5.hg4j.errors.HgRejectedException.class);
            assertThat(Files.exists(out)).isFalse();
            assertThat(h.bundle().setOutput(out).setSpec(stream).setAll(true).call().written()).isTrue();
        }
        assertThat(Files.size(out)).isPositive();
    }
}
