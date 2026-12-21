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
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.txn.RepoLock;
import io.github.search5.hg4j.model.BookmarkResult;
import io.github.search5.hg4j.model.Changeset;
import io.github.search5.hg4j.model.CopySource;
import io.github.search5.hg4j.model.FileDiff;
import io.github.search5.hg4j.model.FileKind;
import io.github.search5.hg4j.model.FileStatus;
import io.github.search5.hg4j.model.GraftOutcome;
import io.github.search5.hg4j.model.LockState;
import io.github.search5.hg4j.model.PullResult;
import io.github.search5.hg4j.model.RawChangeset;
import io.github.search5.hg4j.model.RebuildFncacheResult;
import io.github.search5.hg4j.model.RecoverResult;
import io.github.search5.hg4j.model.RepositoryHealth;
import io.github.search5.hg4j.model.RepositoryInfo;
import io.github.search5.hg4j.model.RollbackMarker;
import io.github.search5.hg4j.model.SkippedSource;
import io.github.search5.hg4j.model.TreeEntry;
import io.github.search5.hg4j.query.DiffBody;
import io.github.search5.hg4j.query.DiffLimits;
import io.github.search5.hg4j.query.DiffLine;
import io.github.search5.hg4j.repo.OptionCatalog;
import io.github.search5.hg4j.repo.OptionDescriptor;
import io.github.search5.hg4j.repo.OptionRequirement;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.write.BookmarkExpectation;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.FileMode;
import io.github.search5.hg4j.write.Landing;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Checks, on results produced by real operations, the values of result record fields that no test read through their accessors. */
class ResultFieldValuesTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);

    private Path work;
    private Path dir;
    private Hg hg;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build());
    }

    @BeforeEach
    void open() throws Exception {
        work = SafeFiles.newTempDir("resf");
        dir = work.resolve("r");
        hg = Hg.init().setDirectory(dir).setOptions(options()).call();
    }

    @AfterEach
    void close() throws Exception {
        hg.close();
        SafeFiles.deleteTree(work);
    }

    private static FileContent text(String s) {
        return FileContent.of(s.getBytes(StandardCharsets.UTF_8));
    }

    private NodeId commit(ParentSpec parent, String message, FileChange... changes) throws Exception {
        CommitCommand c = hg.commit().setParent(parent).setUser(USER).setMessage(message).setDate(WHEN).setAllowEmpty(true);
        for (FileChange f : changes) {
            c.addChange(f);
        }
        return c.call().node();
    }

    private NodeId on(NodeId parent, String message, FileChange... changes) throws Exception {
        return commit(new ParentSpec.Node(parent), message, changes);
    }

    private static FileChange put(String path, String body) {
        return new FileChange.Put(path, text(body), null);
    }

    private static void run(Path d, String... args) throws Exception {
        TestHg.Out o = TestHg.run(d, args);
        assertThat(o.rc()).as(o.out()).isZero();
    }

    @Test
    void lockStateHealthAndBreakLockCarryTheLockFileOwner() throws Exception {
        commit(new ParentSpec.Root(), "a", put("a", "1\n"));
        String self = RepoLock.selfOwner();
        String host = self.substring(0, self.lastIndexOf(':'));
        Files.createSymbolicLink(dir.resolve(".hg/store/lock"), Path.of(host + ":2147483646"));
        Files.createSymbolicLink(dir.resolve(".hg/wlock"), Path.of("otherhost:77"));
        List<LockState> locks = hg.health().call().locks();
        assertThat(locks).containsExactly(new LockState(LockState.Kind.WORKING_COPY, "otherhost", 77L, false),
                new LockState(LockState.Kind.STORE, host, 2147483646L, true));
        assertThat(locks.get(1).kind()).isEqualTo(LockState.Kind.STORE);
        assertThat(locks.get(1).ownerHost()).isEqualTo(host);
        assertThat(locks.get(1).ownerPid()).isEqualTo(2147483646L);
        assertThat(hg.breakLock().setExpected(locks.get(1)).call().broken()).isEqualTo(locks.get(1));
        assertThat(hg.health().call().locks()).containsExactly(locks.get(0));
    }

    @Test
    void interruptedNameRollbackMarkerAndRecoverResult() throws Exception {
        commit(new ParentSpec.Root(), "a", put("a", "1\n"));
        Path marker = dir.resolve(".hg/store/rollback-incomplete");
        Files.write(marker, new byte[0]);
        Files.writeString(dir.resolve(".hg/store/journal"), "");
        Files.writeString(dir.resolve(".hg/journal.desc"), "1\ncommit\n");
        RepositoryHealth h = hg.health().call();
        assertThat(h.interrupted()).isTrue();
        assertThat(h.interruptedName()).isEqualTo("commit");
        RollbackMarker m = h.rollbackMarker();
        assertThat(m).isNotNull();
        assertThat(m.createdAt()).isEqualTo(Files.getLastModifiedTime(marker).toInstant());
        // S02 A-91 (comparing a stale lock with the undo lengths) is the only check in this library that leaves a marker
        assertThat(m.detectedBy()).isEqualTo("stale lock and undo length check");
        assertThat(hg.clearRollbackMarker().setExpected(m).call().cleared()).isEqualTo(m);
        assertThat(marker).doesNotExist();

        Files.write(marker, new byte[0]);
        RecoverResult r = hg.recover().call();
        assertThat(r.recovered()).isTrue();
        assertThat(r.markerCleared()).isTrue();
        assertThat(r.markerKept()).isFalse();
        assertThat(hg.recover().call().markerCleared()).isFalse();
        assertThat(hg.health().call().interruptedName()).isNull();
    }

    @Test
    void rebuildFncacheCountsAddedAndRemovedLines() throws Exception {
        commit(new ParentSpec.Root(), "a", put("a", "1\n"), put("b", "2\n"));
        Path fncache = dir.resolve(".hg/store/fncache");
        Files.writeString(fncache, "data/a.i\ndata/ghost1.i\ndata/ghost2.i\n");
        RebuildFncacheResult r = hg.rebuildFncache().call();
        assertThat(r.added()).isEqualTo(1);
        assertThat(r.removed()).isEqualTo(2);
        assertThat(hg.rebuildFncache().call()).isEqualTo(new RebuildFncacheResult(0, 0));
    }

    @Test
    void deletingABookmarkKeepsItsDivergentNamesAndMovingItForwardReportsTheRemovedOnes() throws Exception {
        NodeId c1 = commit(new ParentSpec.Root(), "a", put("a", "1\n"));
        NodeId c2 = on(c1, "b", put("a", "2\n"));
        hg.bookmark().setName("m").setTarget(c1).call();
        hg.bookmark().setName("m@1").setTarget(c2).setForce(true).call();
        BookmarkResult moved = hg.bookmark().setName("m").setTarget(c2).call();
        assertThat(moved.removedDivergent()).containsExactly("m@1");
        assertThat(moved.moves()).extracting(v -> v.name()).contains("m");
    }

    @Test
    void statusKindsCopySourceAndTreeEntryFields() throws Exception {
        NodeId c1 = commit(new ParentSpec.Root(), "a", put("d/f", "1\n"), put("x", "x\n"));
        NodeId c2 = on(c1, "b", new FileChange.Put("d/f", text("2\n"), FileMode.EXECUTABLE),
                new FileChange.Copy("x", "y", null, null));
        NodeId c3 = on(c2, "c", new FileChange.Delete("x"), new FileChange.Rename("y", "z", text("zz\n"), FileMode.EXECUTABLE));
        Map<String, FileStatus> st = new LinkedHashMap<>();
        try (var cur = hg.status().setFrom(c1).setTo(c3).call()) {
            for (FileStatus f : cur) {
                st.put(f.path(), f);
            }
        }
        assertThat(st.get("d/f").oldKind()).isEqualTo(FileKind.REGULAR);
        assertThat(st.get("d/f").newKind()).isEqualTo(FileKind.EXECUTABLE);
        assertThat(st.get("x").oldKind()).isEqualTo(FileKind.REGULAR);
        assertThat(st.get("x").newKind()).isNull();
        assertThat(st.get("z").oldKind()).isNull();
        assertThat(st.get("z").newKind()).isEqualTo(FileKind.EXECUTABLE);

        CopySource copy = hg.copySource().setRevision(c2).setPath("y").call();
        assertThat(copy).isNotNull();
        assertThat(copy.path()).isEqualTo("x");

        List<TreeEntry> tree = new ArrayList<>();
        try (var cur = hg.tree().setRevision(c3).setUnlimitedDepth().setIncludeLastChange(true).call()) {
            cur.forEach(tree::add);
        }
        assertThat(tree).extracting(TreeEntry::path).containsExactly("d", "d/f", "z");
        TreeEntry.Folder folder = (TreeEntry.Folder) tree.get(0);
        assertThat(folder.path()).isEqualTo("d");
        assertThat(folder.name()).isEqualTo("d");
        assertThat(folder.depth()).isEqualTo(1);
        assertThat(folder.lastChange()).isEqualTo(c2);
        TreeEntry.File file = (TreeEntry.File) tree.get(1);
        assertThat(file.depth()).isEqualTo(2);
        assertThat(file.name()).isEqualTo("f");
        assertThat(file.lastChange()).isEqualTo(c2);
        try (var cur = hg.manifest().setRevision(c3).call()) {
            for (var e : cur) {
                if (e.path().equals("d/f")) {
                    assertThat(file.fileNode()).isEqualTo(e.fileNode());
                }
            }
        }
        assertThat(((TreeEntry.File) tree.get(2)).lastChange()).isEqualTo(c3);
    }

    @Test
    void rawChangesetCarriesBranchAndExtraBytes() throws Exception {
        NodeId c1 = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("m").setDate(WHEN).setAllowEmpty(true)
                .setBranch(new io.github.search5.hg4j.BranchName("topic")).addExtra("k", new byte[] {1, (byte) 0xff}).call().node();
        try (var cur = hg.log().setStart(c1).setIncludeRaw(true).call()) {
            RawChangeset raw = cur.iterator().next().raw();
            assertThat(raw).isNotNull();
            assertThat(raw.branch()).isEqualTo("topic".getBytes(StandardCharsets.UTF_8));
            assertThat(raw.extra().get("k")).containsExactly(1, 0xff);
            assertThat(raw.user()).isEqualTo("t <t@x>".getBytes(StandardCharsets.UTF_8));
        }
        try (var cur = hg.log().setStart(c1).call()) {
            assertThat(cur.iterator().next().raw()).as("기본은 꺼짐").isNull();
        }
    }

    @Test
    void obsoleteIsTrueOnlyForThePrecursor() throws Exception {
        assumeTrue(TestHg.available());
        NodeId c1 = commit(new ParentSpec.Root(), "a", put("a", "1\n"));
        NodeId c2 = on(c1, "b", put("a", "2\n"));
        run(dir, "--config=experimental.evolution=all", "debugobsolete", c1.toString());
        Map<NodeId, Boolean> obsolete = new LinkedHashMap<>();
        try (var cur = hg.log().setStart(c2).call()) {
            for (Changeset c : cur) {
                obsolete.put(c.node(), c.obsolete());
            }
        }
        assertThat(obsolete).containsExactlyInAnyOrderEntriesOf(Map.of(c1, true, c2, false));
    }

    @Test
    void graftOutcomeFields() throws Exception {
        NodeId base = commit(new ParentSpec.Root(), "base", put("a", "1\n"));
        NodeId dest = on(base, "dest", put("a", "dest\n"));
        NodeId clean = on(base, "clean", put("b", "b\n"));
        NodeId clash = on(base, "clash", put("a", "clash\n"));
        NodeId later = on(base, "later", put("c", "c\n"));
        hg.bookmark().setName("land").setTarget(dest).call();

        GraftOutcome.Applied preview = (GraftOutcome.Applied) hg.graft().setDestination(dest).setSources(List.of(clean))
                .setUser(USER).setDryRun(true).call();
        assertThat(preview.written()).isFalse();
        assertThat(preview.published()).isFalse();
        assertThat(preview.steps().get(0).alreadyExisted()).isFalse();

        GraftOutcome.Conflicted conflicted = (GraftOutcome.Conflicted) hg.graft().setDestination(dest)
                .setSources(List.of(base, clean, clash, later)).setUser(USER).call();
        assertThat(conflicted.blockedSource()).isEqualTo(clash);
        assertThat(conflicted.unprocessed()).containsExactly(later);
        assertThat(conflicted.skipped()).containsExactly(new SkippedSource(base, SkippedSource.Reason.ANCESTOR));
        assertThat(conflicted.skipped().get(0).source()).isEqualTo(base);
        assertThat(conflicted.skipped().get(0).reason()).isEqualTo(SkippedSource.Reason.ANCESTOR);

        GraftOutcome.Applied applied = (GraftOutcome.Applied) hg.graft().setDestination(dest).setSources(List.of(clean))
                .setUser(USER).setLanding(new Landing("land", new BookmarkExpectation.At(dest), true, null)).call();
        assertThat(applied.written()).isTrue();
        assertThat(applied.published()).isTrue();
        assertThat(applied.bookmarkMoves()).extracting(m -> m.name()).containsExactly("land");

        GraftOutcome.Applied again = (GraftOutcome.Applied) hg.graft().setDestination(dest).setSources(List.of(clean))
                .setUser(USER).call();
        assertThat(again.steps().get(0).alreadyExisted()).isTrue();
        assertThat(again.published()).isFalse();

        GraftOutcome.NoChange none = (GraftOutcome.NoChange) hg.graft().setDestination(dest).setSources(List.of(base))
                .setUser(USER).call();
        assertThat(none.skipped()).containsExactly(new SkippedSource(base, SkippedSource.Reason.ANCESTOR));
    }

    @Test
    void pullReportsPhaseChangesOfChangesetsThatWereAlreadyThere() throws Exception {
        NodeId c1 = commit(new ParentSpec.Root(), "a", put("a", "1\n"));
        Files.writeString(dir.resolve(".hg/hgrc"), "[phases]\npublish = False\n");
        hg.close();
        hg = Hg.open(dir, options());
        Path dst = work.resolve("dst");
        try (Hg d = Hg.init().setDirectory(dst).setOptions(options()).call()) {
            d.pull().setSource(dir.toString()).call();
            hg.phase().setRevisions(List.of(c1)).setPhase(Phase.PUBLIC).call();
            // when the source is not a publishing repository, only the remote's public phase is reflected
            PullResult r = d.pull().setSource(dir.toString()).call();
            assertThat(r.newNodes()).isEmpty();
            assertThat(r.phaseChanges()).containsExactly(new PullResult.PhaseChange(c1, Phase.DRAFT, Phase.PUBLIC));
            assertThat(r.phaseChanges().get(0).node()).isEqualTo(c1);
            assertThat(r.phaseChanges().get(0).oldPhase()).isEqualTo(Phase.DRAFT);
            assertThat(r.phaseChanges().get(0).newPhase()).isEqualTo(Phase.PUBLIC);
        }
    }

    @Test
    void repositoryInfoLocations() throws Exception {
        RepositoryInfo i = hg.info();
        Path real = dir.toRealPath();
        assertThat(i.hgDir().toRealPath()).isEqualTo(real.resolve(".hg"));
        assertThat(i.storeDir().toRealPath()).isEqualTo(real.resolve(".hg/store"));
        // without largefiles or lfs in the requirements there is no object folder
        assertThat(i.largefilesDir()).isNull();
        assertThat(i.lfsObjectsDir()).isNull();
        Files.writeString(dir.resolve(".hg/requires"), Files.readString(dir.resolve(".hg/requires")) + "largefiles\n");
        RepositoryInfo withLarge = Hg.inspect(dir, options().environment());
        assertThat(withLarge.largefilesDir()).isEqualTo(withLarge.hgDir().resolve("largefiles"));
        assertThat(i.shareSourceDir()).isNull();
        assumeTrue(TestHg.available());
        commit(new ParentSpec.Root(), "a", put("a", "1\n"));
        run(work, "--config=extensions.share=", "share", "-U", "r", "shared");
        try (Hg s = Hg.open(work.resolve("shared"), options())) {
            assertThat(s.info().shareSourceDir().toRealPath()).isEqualTo(real.resolve(".hg"));
            assertThat(s.info().storeDir().toRealPath()).isEqualTo(real.resolve(".hg/store"));
        }
    }

    @Test
    void diffLineKindNewlineFlagAndTooLargeBinaryFlag() throws Exception {
        NodeId c1 = commit(new ParentSpec.Root(), "a", put("a", "k\no\n"));
        NodeId c2 = on(c1, "b", put("a", "k\nn"));
        List<DiffLine> lines = new ArrayList<>();
        try (var s = hg.diff().setFrom(c1).setTo(c2).call()) {
            for (FileDiff f : s) {
                ((DiffBody.Text) f.body()).hunks().forEach(h -> lines.addAll(h.lines()));
            }
        }
        assertThat(lines).extracting(DiffLine::kind)
                .containsExactly(DiffLine.Kind.CONTEXT, DiffLine.Kind.REMOVED, DiffLine.Kind.ADDED);
        assertThat(lines).extracting(DiffLine::noNewlineAtEnd).containsExactly(false, false, true);
        try (var s = hg.diff().setFrom(c1).setTo(c2).setLimits(DiffLimits.builder().sideMaxBytes(1L).build()).call()) {
            for (FileDiff f : s) {
                DiffBody.TooLarge t = (DiffBody.TooLarge) f.body();
                assertThat(t.limitValue()).isEqualTo(1);
                assertThat(t.binary()).as("크기만으로 판정하면 내용을 읽지 않아 모름이거나 글").isNotEqualTo(Boolean.TRUE);
            }
        }
    }

    @Test
    void theOptionCatalogDescribesItself() {
        List<OptionDescriptor> all = OptionCatalog.all();
        assertThat(all).extracting(OptionDescriptor::id).doesNotHaveDuplicates();
        for (OptionDescriptor d : all) {
            assertThat(d.id()).isNotBlank();
            assertThat(d.hgKey()).as(d.id()).isNotBlank();
            assertThat(OptionCatalog.of(d.group())).contains(d);
            assertThat(d.valueType()).as(d.id()).isNotNull();
            if (d.defaultValue() != null && !d.allowedValues().isEmpty()) {
                assertThat(d.allowedValues()).as(d.id()).contains(d.defaultValue());
            }
            if (d.summaryKey() != null) {
                assertThat(d.summaryKey()).as(d.id()).isNotBlank();
            }
            for (OptionRequirement r : d.requires()) {
                OptionDescriptor other = OptionCatalog.find(r.optionId());
                assertThat(other).as(d.id() + " -> " + r.optionId()).isNotNull();
                if (!other.allowedValues().isEmpty()) {
                    assertThat(other.allowedValues()).as(d.id()).contains(r.requiredValue());
                }
            }
        }
    }
}
