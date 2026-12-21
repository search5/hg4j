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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgAddressRejectedException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgFormatException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.ForkResult;
import io.github.search5.hg4j.model.PullResult;
import io.github.search5.hg4j.model.SkippedBookmark;
import io.github.search5.hg4j.model.UnbundleResult;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** Implementation tests for S08 (rules without recorded answers), written directly from the specification sentences. */
class S08RulesTest {
    private static final String HG = "/usr/bin/hg";
    private static RepoBundle repos;
    private Path work;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Files.isExecutable(Path.of(HG)), "hg 가 없다");
        synchronized (S08RulesTest.class) {
            if (repos == null) {
                repos = Vectors.bundle("S08", "repos.tar.xz");
            }
        }
        work = SafeFiles.newTempDir("s08r-");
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

    private static Hg open(Path repo, boolean allowLocal, java.util.function.Predicate<String> exclusion) throws Exception {
        var env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allowLocalSources(allowLocal).build());
        if (exclusion != null) {
            env.bookmarkExclusion(exclusion);
        }
        return Hg.open(repo, OpenOptions.defaults().environment(env.build()));
    }

    private List<String> log(Path repo) throws Exception {
        S08VectorTest.Run r = S08VectorTest.hg(work, S08VectorTest.repoArgs(repo, "log", "--hidden", "-r", "sort(all(), node)",
                "-T", "{node|short} {phase}\n"));
        return List.of(r.out().split("\n"));
    }

    private boolean verifies(Path repo) throws Exception {
        return S08VectorTest.hg(work, S08VectorTest.repoArgs(repo, "verify", "-q")).rc() == 0;
    }

    // ---- R-33
    @Test
    void localSourcesAreRejectedByDefault() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("empty", "dst");
        try (Hg h = open(dst, false, null)) {
            assertThatThrownBy(() -> h.pull().setSource(src.toString()).call()).isInstanceOf(HgAddressRejectedException.class);
        }
        assertThat(log(dst)).containsExactly("");
        try (Hg h = Hg.open(dst)) { // a default handle opened without an environment behaves the same
            assertThatThrownBy(() -> h.pull().setSource("file://" + src).call()).isInstanceOf(HgAddressRejectedException.class);
        }
    }

    // ---- R-70, N34: file paths are not put into error messages
    @Test
    void errorTextCarriesNoFilesystemPath() throws Exception {
        Path dst = copy("part", "dst");
        Path junk = copy("b-junk.hg", "b-junk.hg");
        try (Hg h = Hg.open(dst)) {
            assertThatThrownBy(() -> h.unbundle().setSource(junk).call()).isInstanceOf(HgFormatException.class)
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain(work.toString()).doesNotContain("b-junk"));
            assertThatThrownBy(() -> h.unbundle().setSource(junk).setSourceName("upload.hg").call())
                    .isInstanceOf(HgFormatException.class).hasMessageStartingWith("upload.hg: ")
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain(work.toString()));
        }
        assertThat(verifies(dst)).isTrue();
    }

    // ---- R-51: the remote is not trusted (the whole operation is cancelled when the content does not match the name)
    @Test
    void corruptedDeltaIsRejectedAndNothingChanges() throws Exception {
        Path dst = copy("empty", "dst");
        Path bundle = copy("b-none-v2.hg", "b.hg");
        byte[] b = Files.readAllBytes(bundle);
        b[b.length / 2] ^= 0x55;
        Files.write(bundle, b);
        List<String> before = log(dst);
        try (Hg h = Hg.open(dst)) {
            assertThatThrownBy(() -> h.unbundle().setSource(bundle).call()).isInstanceOf(HgFormatException.class);
        }
        assertThat(log(dst)).isEqualTo(before);
        assertThat(verifies(dst)).isTrue();
        assertThat(Files.exists(dst.resolve(".hg/journal"))).isFalse();
    }

    // ---- R-74: the bookmarks part of a bundle is only checked for format and never touches bookmarks
    private static byte[] bookmarksBundle(boolean mandatory, boolean truncate, byte[]... entries) {
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        for (byte[] e : entries) {
            payload.writeBytes(e);
        }
        byte[] data = payload.toByteArray();
        if (truncate) {
            data = java.util.Arrays.copyOf(data, data.length - 1);
        }
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes("HG20".getBytes(StandardCharsets.US_ASCII));
        o.writeBytes(new byte[] {0, 0, 0, 0});
        String type = mandatory ? "BOOKMARKS" : "bookmarks";
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        header.write(type.length());
        header.writeBytes(type.getBytes(StandardCharsets.US_ASCII));
        header.writeBytes(new byte[] {0, 0, 0, 0, 0, 0}); // part id (4 bytes), then the mandatory and advisory parameter counts
        o.writeBytes(be32(header.size()));
        o.writeBytes(header.toByteArray());
        o.writeBytes(be32(data.length));
        o.writeBytes(data);
        o.writeBytes(be32(0));
        o.writeBytes(be32(0));
        return o.toByteArray();
    }

    private static byte[] be32(int v) {
        return new byte[] {(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v};
    }

    private static byte[] entry(byte[] node, String name) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(node);
        o.write(name.length() >>> 8);
        o.write(name.length());
        o.writeBytes(name.getBytes(StandardCharsets.UTF_8));
        return o.toByteArray();
    }

    @Test
    void bookmarksPartIsCheckedButNeverApplied() throws Exception {
        Path dst = copy("part", "dst");
        byte[] known = java.util.HexFormat.of().parseHex("7bab1d0f6bcd".repeat(1) + "0".repeat(28));
        byte[] unknown = new byte[20];
        java.util.Arrays.fill(unknown, (byte) 0x11);
        byte[] deleted = new byte[20];
        java.util.Arrays.fill(deleted, (byte) 0xff);
        // obtain the full node of one revision in the repository with hg
        String full = S08VectorTest.hg(work, S08VectorTest.repoArgs(dst, "log", "-r", "0", "-T", "{node}")).out();
        known = java.util.HexFormat.of().parseHex(full);
        Path file = work.resolve("bm.hg");
        byte[] marksBefore = Files.readAllBytes(dst.resolve(".hg/store/bookmarks").toFile().exists()
                ? dst.resolve(".hg/store/bookmarks") : dst.resolve(".hg/bookmarks"));
        Path marksFile = dst.resolve(".hg/store/bookmarks").toFile().exists() ? dst.resolve(".hg/store/bookmarks")
                : dst.resolve(".hg/bookmarks");
        try (Hg h = Hg.open(dst)) {
            for (boolean mandatory : new boolean[] {false, true}) {
                Files.write(file, bookmarksBundle(mandatory, false, entry(known, "new"), entry(unknown, "ghost"),
                        entry(deleted, "main"), entry(known, "second"), entry(known, "")));
                UnbundleResult r = h.unbundle().setSource(file).call();
                assertThat(r.ignoredBookmarkEntries()).isEqualTo(5); // entries with an empty name are counted too
                assertThat(r.newNodes()).isEmpty();
                assertThat(Files.readAllBytes(marksFile)).isEqualTo(marksBefore);
            }
            Files.write(file, bookmarksBundle(false, true, entry(known, "new")));
            assertThatThrownBy(() -> h.unbundle().setSource(file).call()).isInstanceOf(HgFormatException.class);
            assertThat(Files.readAllBytes(marksFile)).isEqualTo(marksBefore);
        }
        assertThat(verifies(dst)).isTrue();
    }

    // ---- R-80, R-81: new changesets are secret from the start, and bookmarks are set in the same transaction
    @Test
    void newChangesetsAreSecretWithTheBookmarkInTheSameTransaction() throws Exception {
        Path dst = copy("topr1", "dst");
        Path bundle = copy("b-pr2.hg", "b.hg");
        try (Hg h = Hg.open(dst)) {
            UnbundleResult first = h.unbundle().setSource(bundle).setNewAsSecret(true).call();
            assertThat(first.newNodes()).isNotEmpty();
            NodeId head = first.newNodes().get(first.newNodes().size() - 1);
            Path again = copy("b-pr2.hg", "again.hg");
            UnbundleResult second = h.unbundle().setSource(again).setNewAsSecret(true)
                    .setBookmark("yona/pull/2/head", head, false).call();
            assertThat(second.newNodes()).isEmpty();
            assertThat(second.bookmarkMoves()).hasSize(1);
        }
        for (String line : log(dst)) {
            if (!line.isEmpty() && !line.contains("371688f8e1ed")) {
                assertThat(line).endsWith("secret");
            }
        }
        assertThat(verifies(dst)).isTrue();
    }

    // ---- R-58a: names excluded from the exchange are not created even when received
    @Test
    void excludedRemoteBookmarkIsSkippedAndReported() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("empty", "dst");
        String node = S08VectorTest.hg(work, S08VectorTest.repoArgs(src, "log", "-r", "1", "-T", "{node}")).out();
        Path marks = src.resolve(".hg/store/bookmarks").toFile().exists() ? src.resolve(".hg/store/bookmarks")
                : src.resolve(".hg/bookmarks");
        Files.writeString(marks, node + " yona/pull/9/head\n", java.nio.file.StandardOpenOption.APPEND);
        try (Hg h = open(dst, true, n -> n.startsWith("yona/"))) {
            PullResult r = h.pull().setSource(src.toString()).call();
            assertThat(r.skippedBookmarks()).extracting(SkippedBookmark::name).contains("yona/pull/9/head");
            assertThat(r.bookmarkMoves()).noneMatch(m -> m.name().startsWith("yona/"));
        }
        S08VectorTest.Run r = S08VectorTest.hg(work, S08VectorTest.repoArgs(dst, "bookmarks"));
        assertThat(r.out()).doesNotContain("yona/");
    }

    // ---- R-90: fetching objects is on by default and can be turned off
    @Test
    void objectFetchingDefaultsToOnAndCanBeSwitchedOff() throws Exception {
        Path src = copy("lfs", "src");
        Path on = copy("lfsdst", "on");
        Path off = copy("lfsdst", "off");
        try (Hg h = open(on, true, null)) {
            assertThat(h.pull().setSource(src.toString()).call().unfetchedObjects()).isEmpty();
        }
        try (Hg h = open(off, true, null)) {
            PullResult r = h.pull().setSource(src.toString()).setFetchObjects(false).call();
            assertThat(r.newNodes()).isNotEmpty();
        }
        assertThat(Files.isDirectory(on.resolve(".hg/store/lfs/objects"))).isTrue();
        assertThat(Files.exists(off.resolve(".hg/store/lfs/objects"))
                && Files.list(off.resolve(".hg/store/lfs/objects")).findAny().isPresent()).isFalse();
    }

    // ---- R-95, R-104a, R-104b
    @Test
    void forkRefusesNonEmptyDestinationWithoutLeakingPaths() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("part", "dst");
        try (Hg h = Hg.open(src)) {
            assertThatThrownBy(() -> h.fork().setDestination(dst).setDestinationName("repo-x").call())
                    .isInstanceOf(HgRepositoryException.class).hasMessageContaining("repo-x")
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain(work.toString()));
        }
    }

    @Test
    void forkRefusesASourceWithALeftoverJournalAndLeavesNothing() throws Exception {
        Path src = copy("src", "src");
        Files.writeString(src.resolve(".hg/store/journal"), "");
        Path dst = work.resolve("fork-dst");
        try (Hg h = Hg.open(src)) {
            assertThatThrownBy(() -> h.fork().setDestination(dst).call()).isInstanceOf(HgRepositoryException.class)
                    .extracting(e -> ((HgRepositoryException) e).kind()).isEqualTo(HgErrorKind.ABANDONED);
        }
        assertThat(Files.exists(dst)).isFalse();
    }

    @Test
    void forkRunsTheSourceHooksAndAPreoutgoingRejectionLeavesNothing() throws Exception {
        Path src = copy("src", "src");
        Files.writeString(src.resolve(".hg/hgrc"), "[hooks]\npreoutgoing.t = exit 1\n", java.nio.file.StandardOpenOption.APPEND);
        Path dst = work.resolve("fork-dst");
        try (Hg h = Hg.open(src)) {
            assertThatThrownBy(() -> h.fork().setDestination(dst).call()).isInstanceOf(HgRejectedException.class)
                    .extracting(e -> ((HgRejectedException) e).kind()).isEqualTo(HgErrorKind.HOOK);
        }
        assertThat(Files.exists(dst)).isFalse();
        // a failure of outgoing does not affect the result
        Path src2 = copy("src", "src2");
        Files.writeString(src2.resolve(".hg/hgrc"), "[hooks]\noutgoing.t = exit 1\n", java.nio.file.StandardOpenOption.APPEND);
        Path dst2 = work.resolve("fork-dst2");
        try (Hg h = Hg.open(src2)) {
            ForkResult r = h.fork().setDestination(dst2).call();
            assertThat(r.hardLinked()).isTrue();
        }
        assertThat(verifies(dst2)).isTrue();
    }

    // ---- R-99: objects not referenced by any changeset are not carried over to the fork
    @Test
    void forkCarriesOnlyReferencedLfsObjects() throws Exception {
        Path src = copy("lfs", "src");
        Path objects = src.resolve(".hg/store/lfs/objects");
        Path stray = objects.resolve("ab").resolve("c".repeat(62));
        Files.createDirectories(stray.getParent());
        Files.writeString(stray, "not referenced by any changeset");
        Path dst = work.resolve("fork-dst");
        try (Hg h = Hg.open(src)) {
            ForkResult r = h.fork().setDestination(dst).call();
            assertThat(r.unfetchedObjects()).isEmpty();
        }
        assertThat(Files.exists(dst.resolve(".hg/store/lfs/objects/ab/" + "c".repeat(62)))).isFalse();
        assertThat(Files.list(dst.resolve(".hg/store/lfs/objects")).count()).isGreaterThan(0);
    }

    // ---- R-2: the result is correct even when the same file is applied concurrently (re-checked inside the lock)
    @Test
    void concurrentUnbundlesOfTheSameFileLeaveOneConsistentResult() throws Exception {
        Path dst = copy("empty", "dst");
        Path bundle = copy("b-v3.hg", "b.hg");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> job = () -> {
                try (Hg h = Hg.open(dst)) {
                    return h.unbundle().setSource(bundle).call().newNodes().size();
                }
            };
            Future<Integer> a = pool.submit(job);
            Future<Integer> b = pool.submit(job);
            assertThat(a.get() + b.get()).isEqualTo(5);
        } finally {
            pool.shutdownNow();
        }
        assertThat(verifies(dst)).isTrue();
        assertThat(Map.of("n", log(dst).size())).containsEntry("n", 5);
    }

    // ---- N33: the result is correct even when the same source is received concurrently (what arrived meanwhile is re-checked inside the lock after receiving)
    @Test
    void concurrentPullsOfTheSameSourceLeaveOneConsistentResult() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("empty", "dst");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> job = () -> {
                try (Hg h = open(dst, true, null)) {
                    return h.pull().setSource(src.toString()).call().newNodes().size();
                }
            };
            Future<Integer> a = pool.submit(job);
            Future<Integer> b = pool.submit(job);
            assertThat(a.get() + b.get()).isEqualTo(5);
        } finally {
            pool.shutdownNow();
        }
        assertThat(verifies(dst)).isTrue();
        assertThat(log(dst)).hasSize(5);
        assertThat(Files.exists(dst.resolve(".hg/journal"))).isFalse();
    }

    // ---- S03 H-23a: the hooks of the source are run (bundle creation, pull from a local source)
    @Test
    void bundleAndLocalPullRunTheSourceOutgoingHooks() throws Exception {
        Path src = copy("src", "src");
        Files.writeString(src.resolve(".hg/hgrc"),
                "[hooks]\noutgoing.t = printf \"%s %s\\n\" \"$HG_SOURCE\" \"$HG_NODE\" >> hooks.log\n",
                java.nio.file.StandardOpenOption.APPEND);
        Path out = work.resolve("out.hg");
        try (Hg h = Hg.open(src)) {
            assertThat(h.bundle().setOutput(out).setAll(true).call().written()).isTrue();
        }
        Path dst = copy("empty", "dst");
        try (Hg h = open(dst, true, null)) {
            h.pull().setSource(src.toString()).call();
        }
        List<String> lines = Files.readAllLines(src.resolve("hooks.log"));
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0)).matches("bundle [0-9a-f]{40}");
        assertThat(lines.get(1)).matches("pull [0-9a-f]{40}");
        // if preoutgoing rejects, nothing is created
        Path src2 = copy("src", "src2");
        Files.writeString(src2.resolve(".hg/hgrc"), "[hooks]\npreoutgoing.t = exit 1\n", java.nio.file.StandardOpenOption.APPEND);
        Path out2 = work.resolve("out2.hg");
        try (Hg h = Hg.open(src2)) {
            assertThatThrownBy(() -> h.bundle().setOutput(out2).setAll(true).call()).isInstanceOf(HgRejectedException.class);
        }
        assertThat(Files.exists(out2)).isFalse();
        Path dst2 = copy("empty", "dst2");
        try (Hg h = open(dst2, true, null)) {
            assertThatThrownBy(() -> h.pull().setSource(src2.toString()).call()).isInstanceOf(HgRejectedException.class);
        }
        assertThat(log(dst2)).containsExactly("");
    }

    // ---- R-66 exact, R-61 force
    @Test
    void exactBundlesTakeBaseFromTheSelectionAndForceBundlesAnUnrelatedDestination() throws Exception {
        Path lfs = copy("lfs", "lfs");
        Path out = work.resolve("exact.hg");
        try (Hg h = Hg.open(lfs)) {
            var r = h.bundle().setOutput(out).setExact(true)
                    .setRevisions(List.of(new io.github.search5.hg4j.RevisionSelector.Rev(0),
                            new io.github.search5.hg4j.RevisionSelector.Rev(2)))
                    .setSpec(io.github.search5.hg4j.transport.BundleSpec.parse("none-v3")).call();
            assertThat(r.changesetCount()).isEqualTo(1); // ancestor 1 is not in the selection, so it becomes the base and {0} and {1} are left out
        }
        Path src = copy("src", "src");
        Path unrel = copy("unrel", "unrel");
        Path all = work.resolve("forced.hg");
        try (Hg h = Hg.open(src)) {
            assertThatThrownBy(() -> h.bundle().setOutput(all).setDestinationPath(unrel).call())
                    .isInstanceOf(io.github.search5.hg4j.errors.HgTransportException.class);
            assertThat(h.bundle().setOutput(all).setDestinationPath(unrel).setForce(true).call().changesetCount()).isEqualTo(5);
        }
        assertThat(S08VectorTest.hg(work, List.of("debugbundle", all.toString())).rc()).isZero();
    }

    // ---- S04 E-57: a stream bundle of a repository containing secret changesets is rejected with SECRET
    @Test
    void streamBundleOfARepositoryWithSecretChangesetsIsRefused() throws Exception {
        Path np = copy("np", "np");
        Path out = work.resolve("stream.hg");
        try (Hg h = Hg.open(np)) {
            assertThatThrownBy(() -> h.bundle().setOutput(out)
                    .setSpec(io.github.search5.hg4j.transport.BundleSpec.parse("none-v2;stream=v2")).setAll(true).call())
                    .isInstanceOf(HgRejectedException.class)
                    .extracting(e -> ((HgRejectedException) e).kind()).isEqualTo(HgErrorKind.SECRET);
        }
        assertThat(Files.exists(out)).isFalse();
    }

    // ---- R-81: pull also places bookmarks in the same transaction
    @Test
    void pullPlacesTheBookmarkInTheSameTransactionAsTheSecretChangesets() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("empty", "dst");
        String node = S08VectorTest.hg(work, S08VectorTest.repoArgs(src, "log", "-r", "4", "-T", "{node}")).out();
        try (Hg h = open(dst, true, null)) {
            PullResult r = h.pull().setSource(src.toString()).setNewAsSecret(true)
                    .setBookmark("yona/pull/7/head", NodeId.fromHex(node), false).call();
            assertThat(r.newNodes()).hasSize(5);
            assertThat(r.bookmarkMoves()).extracting(m -> m.name()).containsExactly("yona/pull/7/head");
        }
        S08VectorTest.Run b = S08VectorTest.hg(work, S08VectorTest.repoArgs(dst, "bookmarks"));
        assertThat(b.out()).contains("yona/pull/7/head");
        assertThat(S08VectorTest.hg(work, S08VectorTest.repoArgs(dst, "log", "-r", "yona/pull/7/head", "-T", "{phase}")).out())
                .isEqualTo("secret");
        assertThat(verifies(dst)).isTrue();
    }
}
