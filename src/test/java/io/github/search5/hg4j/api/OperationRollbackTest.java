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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import vectors.SafeFiles;

/**
 * S02 7.3 (A-71): for each write operation of the server, "operation, rollback, compare with before the operation, verify". The library's rollback and real hg's
 * {@code rollback -f} are each applied to the state after the same operation, and the result must equal the files before the operation (excluding undo, locks, nodemap and empty files);
 * a failed or rejected operation must not change a single byte of the repository (A-41). The same comparison also shows that an operation touches no other files of {@code .hg}.
 */
class OperationRollbackTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private Path root;
    private Path repo;
    private Path other;
    private Path bundle;
    private NodeId a;
    private NodeId b;
    private NodeId c;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .addressPolicy(io.github.search5.hg4j.transport.AddressPolicy.builder().allowLocalSources(true).build()).build());
    }

    private static NodeId put(Hg hg, ParentSpec parent, String path, String text) throws Exception {
        return hg.commit().setParent(parent).setUser(USER).setMessage(text).setDate(WHEN)
                .addChange(new FileChange.Put(path, FileContent.of((text + "\n").getBytes(StandardCharsets.UTF_8)), null)).call().node();
    }

    @BeforeEach
    void setUp() throws Exception {
        root = SafeFiles.newTempDir("oprb");
        repo = root.resolve("r");
        other = root.resolve("o");
        bundle = root.resolve("o.hg");
        try (Hg hg = Hg.init().setDirectory(repo).setOptions(options()).call()) {
            a = put(hg, new ParentSpec.Root(), "a.txt", "a");
            b = put(hg, new ParentSpec.Node(a), "b.txt", "b");
            c = put(hg, new ParentSpec.Node(a), "c.txt", "c");
            hg.bookmark().setName("m").setTarget(a).call();
        }
        try (Hg hg = Hg.init().setDirectory(other).setOptions(options()).call()) {
            NodeId o = put(hg, new ParentSpec.Root(), "a.txt", "a");
            NodeId p = put(hg, new ParentSpec.Node(o), "d/e/deep.txt", "deep");
            hg.bookmark().setName("ob").setTarget(p).call();
            hg.bundle().setAll(true).setOutput(bundle).call();
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(root);
    }

    /** The comparison target: every file of {@code .hg} except undo, locks, nodemap, journal, caches, working-copy files and empty files (path to content). */
    static Map<String, String> state(Path repoRoot) throws IOException {
        Map<String, String> m = new TreeMap<>();
        Path hg = repoRoot.resolve(".hg");
        try (Stream<Path> s = Files.walk(hg)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = hg.relativize(p).toString();
                if (Files.isSymbolicLink(p) || !Files.isRegularFile(p) || rel.startsWith("cache") || rel.startsWith("wcache")
                        || rel.contains("undo") || rel.contains("journal") || rel.endsWith(".nd") || rel.endsWith(".n")
                        || rel.equals("dirstate") || rel.equals("branch") || rel.equals("last-message.txt")
                        || Files.size(p) == 0) {
                    continue;
                }
                m.put(rel, new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1));
            }
        }
        return m;
    }

    private Map<String, Callable<?>> ops(Hg hg) {
        Map<String, Callable<?>> m = new java.util.LinkedHashMap<>();
        m.put("commit", () -> put(hg, new ParentSpec.Node(b), "n/new.txt", "new"));
        m.put("tag", () -> hg.tag().setNames(List.of("t1")).setUser(USER).setDate(WHEN).setParent(new ParentSpec.Node(b)).call());
        m.put("bookmark-create", () -> hg.bookmark().setName("m2").setTarget(b).call());
        m.put("bookmark-move", () -> hg.bookmark().setName("m").setTarget(b).setForce(true).call());
        m.put("bookmark-delete", () -> hg.bookmark().setName("m").setDelete(true).call());
        m.put("phase", () -> hg.phase().setRevisions(List.of(a)).setPhase(Phase.PUBLIC).call());
        m.put("pull", () -> hg.pull().setSource(other.toString()).call());
        m.put("unbundle", () -> hg.unbundle().setSource(bundle).call());
        m.put("merge", () -> hg.merge().setP1(b).setP2(c).setUser(USER).setMessage("merge").setDate(WHEN).call());
        m.put("squash", () -> hg.squash().setP1(b).setP2(c).setUser(USER).setMessage("squash").setDate(WHEN).call());
        m.put("graft", () -> hg.graft().setDestination(b).setSources(List.of(c)).setUser(USER).setDate(WHEN).call());
        return m;
    }

    @ParameterizedTest
    @ValueSource(strings = {"commit", "tag", "bookmark-create", "bookmark-move", "bookmark-delete", "phase", "pull", "unbundle",
        "merge", "squash", "graft"})
    void rollbackAfterEachServerWriteRestoresExactlyTheFilesBeforeItBothInTheLibraryAndInRealHg(String op) throws Exception {
        Map<String, String> before = state(repo);
        try (Hg hg = Hg.open(repo, options())) {
            ops(hg).get(op).call();
        }
        Map<String, String> after = state(repo);
        assertThat(after).as("작업이 저장소를 바꿨다").isNotEqualTo(before);
        Path copy = root.resolve("copy");
        copyTree(repo, copy);
        try (Hg hg = Hg.open(repo, options())) {
            assertThat(hg.rollback().call().applied()).isTrue();
        }
        assertThat(state(repo)).as("라이브러리 rollback: %s".formatted(op)).isEqualTo(before);
        if (TestHg.available()) {
            var out = TestHg.run(copy, "rollback", "-f");
            assertThat(out.rc()).as(out.out()).isZero();
            assertThat(state(copy)).as("실제 hg rollback: %s".formatted(op)).isEqualTo(before);
            assertThat(TestHg.run(copy, "verify", "-q").rc()).isZero();
            assertThat(TestHg.run(repo, "verify", "-q").rc()).as("라이브러리 rollback 뒤 verify").isZero();
        }
    }

    @Test
    void aRejectedOrFailedWriteLeavesEveryFileUntouched() throws Exception {
        Map<String, String> before = state(repo);
        try (Hg hg = Hg.open(repo, options())) {
            HgHooks reject = HgHooks.builder().onPreCommitChangeset(ctx -> false).build();
            try {
                hg.commit().setParent(new ParentSpec.Node(b)).setUser(USER).setMessage("x").setDate(WHEN)
                        .addChange(new FileChange.Put("x/x.txt", FileContent.of("x".getBytes(StandardCharsets.UTF_8)), null))
                        .setHooks(reject).call();
                throw new AssertionError("거절되어야 한다");
            } catch (HgRejectedException expected) {
                // rejected by the hook
            }
            // rejected when the position differs from the expected one (a concurrent change)
            try {
                hg.bookmark().setName("m").setTarget(b).setExpectedTarget(c).call();
                throw new AssertionError("거절되어야 한다");
            } catch (io.github.search5.hg4j.errors.HgException expected) {
                // rejected
            }
        }
        assertThat(state(repo)).isEqualTo(before);
        assertThat(repo.resolve(".hg/store/journal")).doesNotExist();
        assertThat(Files.isSymbolicLink(repo.resolve(".hg/store/lock"))).isFalse();
    }

    static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> s = Files.walk(from)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Path d = to.resolve(from.relativize(p).toString());
                if (Files.isSymbolicLink(p)) {
                    Files.createSymbolicLink(d, Files.readSymbolicLink(p));
                } else if (Files.isDirectory(p)) {
                    Files.createDirectories(d);
                } else {
                    Files.copy(p, d);
                }
            }
        }
    }
}
