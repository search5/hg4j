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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.model.PullResult;
import io.github.search5.hg4j.query.DiffLimits;
import io.github.search5.hg4j.repo.NodemapMode;
import io.github.search5.hg4j.repo.RepositoryFormat;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * Reproduces three statements of the public Javadoc that used to carry an "as designed; not re-verified" tag: pull reads the
 * repository state again inside the lock, strict nodemap mode counts read-aborting damage as a verify error, and the diff
 * heap figure is not enforced by any limit setter.
 */
class MarkerClaimsClosureTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static RepoBundle repos;
    private Path work;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")), "hg is missing");
        synchronized (MarkerClaimsClosureTest.class) {
            if (repos == null) {
                repos = Vectors.bundle("S08", "repos.tar.xz");
            }
        }
        work = SafeFiles.newTempDir("marker-");
    }

    @AfterEach
    void tearDown() throws IOException {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private Path copy(String name, String as) throws IOException {
        S08VectorTest.copyTree(repos.master().resolve(name), work.resolve(as));
        return work.resolve(as);
    }

    private static Hg openLocal(Path repo) throws Exception {
        var env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build();
        return Hg.open(repo, OpenOptions.defaults().environment(env));
    }

    private static Set<String> heads(Path repo, Path home) throws Exception {
        String out = S08VectorTest.hg(home, S08VectorTest.repoArgs(repo, "log", "--hidden", "-r", "sort(all(), node)", "-T",
                "{node}\n")).out();
        return new HashSet<>(Arrays.asList(out.trim().split("\n")));
    }

    /** Runs {@code action} once, at the first progress event of the pull (the receiving phase, before the lock is taken). */
    private static final class OnceMonitor implements HgProgressMonitor {
        final Runnable action;
        final AtomicInteger runs = new AtomicInteger();

        OnceMonitor(Runnable action) {
            this.action = action;
        }

        @Override
        public void beginTask(String title, long totalWork) {
            if (runs.getAndIncrement() == 0) {
                action.run();
            }
        }

        @Override
        public void update(long completed) {}

        @Override
        public void endTask() {}

        @Override
        public boolean isCancelled() {
            return false;
        }
    }

    @Test
    void pullReadsTheStateAgainInsideTheLockSoAWriterDuringReceivingIsTakenIntoAccount() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("empty", "dst");
        try (Hg writer = openLocal(dst); Hg puller = openLocal(dst)) {
            List<NodeId> byWriter = new ArrayList<>();
            // The writer pulls the same source and commits an unrelated root while the outer pull is still receiving. Neither
            // would be possible if the outer pull held the repository lock during receiving.
            OnceMonitor mon = new OnceMonitor(() -> {
                try {
                    PullResult inner = writer.pull().setSource(src.toString()).call();
                    byWriter.addAll(inner.newNodes());
                    var c = writer.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("concurrent")
                            .setDate(OffsetDateTime.of(2023, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC))
                            .addChange(new FileChange.Put("w", FileContent.of("w\n".getBytes(StandardCharsets.UTF_8)), null))
                            .call();
                    byWriter.add(c.node());
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
            PullResult outer = puller.pull().setSource(src.toString()).setProgressMonitor(mon).call();
            assertThat(mon.runs.get()).isPositive();
            assertThat(byWriter).isNotEmpty();
            // The source changesets were already stored by the writer: the outer pull saw them inside the lock and added nothing.
            assertThat(outer.newNodes()).as("nodes already present when the lock was taken are not added twice").isEmpty();
            Set<String> after = heads(dst, work);
            for (NodeId n : byWriter) {
                assertThat(after).contains(n.toString());
            }
            assertThat(puller.verify().call().errorCount()).isZero();
        }
    }

    @Test
    void strictNodemapCountsReadAbortingDamageAsErrorAndPlainDamageAsWarning() throws Exception {
        Path dir = work.resolve("nm");
        List<NodeId> nodes = new ArrayList<>();
        var plain = OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
        var strict = OpenOptions.defaults().environment(HgEnvironment.builder().strictNodemap(true)
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
        try (Hg hg = Hg.init().setDirectory(dir)
                .setFormat(RepositoryFormat.builder().nodemap(NodemapMode.PERSISTENT).build()).setOptions(plain).call()) {
            NodeId prev = null;
            for (int i = 0; i < 15; i++) {
                var c = hg.commit().setParent(prev == null ? new ParentSpec.Root() : new ParentSpec.Node(prev)).setUser(USER)
                        .setMessage("c" + i).setDate(OffsetDateTime.of(2023, 1, 1 + i, 0, 0, 0, 0, ZoneOffset.UTC))
                        .addChange(new FileChange.Put("f", FileContent.of(("v" + i + "\n").getBytes(StandardCharsets.UTF_8)), null))
                        .call();
                prev = c.node();
                nodes.add(prev);
            }
        }
        byte[] docket = Files.readAllBytes(dir.resolve(".hg/store/00changelog.n"));
        String uid = new String(docket, 34, docket[1] & 0xff, StandardCharsets.ISO_8859_1);
        Path nd = dir.resolve(".hg/store/00changelog-" + uid + ".nd");
        byte[] data = Files.readAllBytes(nd);
        Arrays.fill(data, data.length - 64, data.length - 52, (byte) 0xff); // the first bytes of the root block: reads abort
        Files.write(nd, data);
        try (Hg hg = Hg.open(dir, strict)) {
            var r = hg.verify().call();
            assertThat(r.errorCount()).as(r.problems().toString()).isPositive();
            assertThat(r.warningCount()).isZero();
        }
        try (Hg hg = Hg.open(dir, plain)) {
            var r = hg.verify().call();
            assertThat(r.errorCount()).as(r.problems().toString()).isZero();
            assertThat(r.warningCount()).isPositive();
        }
    }

    @Test
    void diffHeapFigureIsNotEnforcedByAnyLimitSetting() {
        Long gib = 1L << 30;
        DiffLimits big = DiffLimits.builder().sideMaxBytes(gib).lineMaxBytes(gib).resultMaxBytes(gib).build();
        assertThat(big.sideMaxBytes()).isEqualTo(gib).isGreaterThan(256L << 20);
        DiffLimits none = DiffLimits.builder().sideMaxBytes(null).sideMaxLines(null).lineMaxBytes(null).build();
        assertThat(none.sideMaxBytes()).isNull();
        assertThat(none.sideMaxLines()).isNull();
        assertThat(none.lineMaxBytes()).isNull();
        assertThat(DiffLimits.defaults().sideMaxBytes()).isEqualTo(32L << 20);
    }
}
