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

import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.CommitResult;
import io.github.search5.hg4j.model.TagResult;
import io.github.search5.hg4j.model.VerifyReport;
import io.github.search5.hg4j.repo.ServerFeatures;
import io.github.search5.hg4j.write.BookmarkExpectation;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Public API wiring (init, commit, tag, verify, configure, rollback, recover, health, breakLock, clearRollbackMarker, option catalog), cross-checked with real hg. */
class S14S15PublicApiTest {
    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    @Test
    void init_commit_tag_verify_가_실제_hg_와_맞는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("api");
        try {
            Path dir = work.resolve("proj/repo");
            try (Hg hg = Hg.init().setDirectory(dir).setOptions(options()).call()) {
                CommitResult first = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("first").setDate(WHEN)
                        .setBookmark("main", new BookmarkExpectation.Absent())
                        .addChange(new FileChange.Put("a.txt", FileContent.of("hello\n".getBytes(StandardCharsets.UTF_8)), null))
                        .addChange(new FileChange.Put("src/b.txt", FileContent.of("b\n".getBytes(StandardCharsets.UTF_8)), null))
                        .call();
                assertThat(first.alreadyExisted()).isFalse();
                assertThat(first.bookmarkMoves()).hasSize(1);
                CommitResult second = hg.commit().setParent(new ParentSpec.Bookmark("main"))
                        .setBookmark("main", new BookmarkExpectation.At(first.node())).setUser(USER).setMessage("second").setDate(WHEN)
                        .addChange(new FileChange.Rename("a.txt", "c.txt", null, null)).call();
                TagResult tag = hg.tag().setParent(new ParentSpec.Bookmark("main")).setNames(List.of("v1")).setTarget(first.node())
                        .setBookmark("main", new BookmarkExpectation.At(second.node())).setUser(USER).setDate(WHEN).call();
                assertThat(tag.changes()).hasSize(1);
                assertThatThrownBy(() -> hg.tag().setParent(new ParentSpec.Bookmark("main")).setNames(List.of("v1"))
                        .setTarget(first.node()).setUser(USER).setDate(WHEN).call()).isInstanceOfSatisfying(HgRejectedException.class,
                                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.TAGEXISTS));
                assertThatThrownBy(() -> hg.commit().setParent(new ParentSpec.Bookmark("main"))
                        .setBookmark("main", new BookmarkExpectation.At(first.node())).setUser(USER).setMessage("late")
                        .addChange(new FileChange.Delete("src/b.txt")).call()).isInstanceOfSatisfying(HgRejectedException.class,
                                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONCURRENT));
                VerifyReport rep = hg.verify().call();
                assertThat(rep.ok()).isTrue();
                assertThat(rep.changesets()).isEqualTo(3);
                assertThat(hg.health().call().interrupted()).isFalse();
            }
            TestHg.Out v = TestHg.run(dir, "verify");
            assertThat(v.rc()).as(v.out()).isZero();
            if (TestHg.rustAvailable()) {
                TestHg.Out rv = TestHg.runWith(TestHg.RUST, dir, "verify");
                assertThat(rv.rc()).as(rv.out()).isZero();
                assertThat(TestHg.runWith(TestHg.RUST, dir, "tags", "-T", "{tag}\n").out()).contains("v1");
            }
            TestHg.Out tags = TestHg.run(dir, "tags", "-T", "{tag}\n");
            assertThat(tags.out()).contains("v1");
            TestHg.Out log = TestHg.run(dir, "log", "-r", "main", "-T", "{desc}");
            assertThat(log.out()).startsWith("Added tag v1 for changeset ");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 이미_있는_저장소_init_은_ALREADY_EXISTS() throws Exception {
        Path work = SafeFiles.newTempDir("api");
        try {
            Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call().close();
            assertThatThrownBy(() -> Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call())
                    .isInstanceOfSatisfying(HgRepositoryException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.ALREADY_EXISTS));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void configure_는_hgrc_를_원자적으로_쓰고_같은_값은_바뀐_것으로_세지_않는다() throws Exception {
        Path work = SafeFiles.newTempDir("api");
        try {
            Path dir = work.resolve("r");
            try (Hg hg = Hg.init().setDirectory(dir).setOptions(options()).call()) {
                ServerFeatures f = ServerFeatures.builder().streamClone(true).publishing(false).largefilesMinSizeMiB(10).build();
                var first = hg.configure().setServerFeatures(f).setValue("ui", "username", "x").call();
                assertThat(first.changedKeys()).contains("server.uncompressed", "phases.publish", "largefiles.minsize", "ui.username");
                var again = hg.configure().setServerFeatures(f).call();
                assertThat(again.changedKeys()).isEmpty();
                assertThatThrownBy(() -> hg.configure().setValue("ui", "ssh", "ssh -x").call()).isInstanceOf(HgRejectedException.class);
            }
            assertThat(Files.readString(dir.resolve(".hg/hgrc"))).contains("[server]").contains("uncompressed = yes");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void rollback_recover_health_breakLock_clearMarker_가_연결되어_있다() throws Exception {
        Path work = SafeFiles.newTempDir("api");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("m").setDate(WHEN)
                    .addChange(new FileChange.Put("a", FileContent.of("a".getBytes(StandardCharsets.UTF_8)), null)).call();
            var dry = hg.rollback().setDryRun(true).call();
            assertThat(dry.applied()).isFalse();
            assertThat(dry.transactionName()).isEqualTo("commit");
            var done = hg.rollback().call();
            assertThat(done.applied()).isTrue();
            assertThat(done.removedChangesets()).isEqualTo(1);
            assertThat(hg.verify().call().changesets()).isZero();
            for (boolean preview : new boolean[] {false, true}) {
                assertThatThrownBy(() -> hg.rollback().setDryRun(preview).call()).as("dry=" + preview)
                        .isInstanceOfSatisfying(HgRejectedException.class, e -> {
                            assertThat(e.kind()).isEqualTo(io.github.search5.hg4j.errors.HgErrorKind.NOCHANGE);
                            assertThat(e.getMessage()).isEqualTo("no rollback information available");
                        });
            }
            assertThat(hg.recover().call().recovered()).isFalse();
            assertThat(hg.health().call().locks()).isEmpty();
            assertThatThrownBy(() -> hg.breakLock().setExpected(new io.github.search5.hg4j.model.LockState(
                    io.github.search5.hg4j.model.LockState.Kind.STORE, "nowhere", 1L, true)).call())
                    .isInstanceOf(HgRejectedException.class);
            assertThatThrownBy(() -> hg.clearRollbackMarker().setExpected(new io.github.search5.hg4j.model.RollbackMarker(
                    java.time.Instant.EPOCH, "x")).call()).isInstanceOf(HgRejectedException.class);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 낡은_잠금이_있는_저장소의_verify_는_잠금을_깨지_않고_무잠금으로_끝까지_검사한다() throws Exception {
        Path work = SafeFiles.newTempDir("api");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("m").setDate(WHEN)
                    .addChange(new FileChange.Put("a", FileContent.of("a".getBytes(StandardCharsets.UTF_8)), null)).call();
            Path lock = work.resolve("r/.hg/store/lock");
            String self = io.github.search5.hg4j.internal.txn.RepoLock.selfOwner();
            String stale = self.substring(0, self.lastIndexOf(':')) + ":2147483646";
            Files.createSymbolicLink(lock, Path.of(stale));
            VerifyReport rep = hg.verify().call();
            assertThat(rep.ok()).isTrue();
            assertThat(rep.lockless()).isTrue();
            assertThat(rep.warningCount()).isEqualTo(1);
            assertThat(Files.readSymbolicLink(lock).toString()).isEqualTo(stale);
            assertThat(Files.exists(work.resolve("r/.hg/store/rollback-incomplete"))).isFalse();
            assertThat(hg.health().call().locks()).extracting(l -> l.stale()).containsExactly(true);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 옵션_표는_지원_상태와_연동_조건을_담는다() {
        var all = io.github.search5.hg4j.repo.OptionCatalog.all();
        assertThat(all).isNotEmpty();
        var fncache = io.github.search5.hg4j.repo.OptionCatalog.find("usefncache");
        assertThat(fncache).isNotNull();
        assertThat(fncache.requires()).extracting(r -> r.optionId()).containsExactly("usestore");
        assertThat(io.github.search5.hg4j.repo.OptionCatalog.find("treemanifest").support())
                .isEqualTo(io.github.search5.hg4j.repo.OptionSupport.UNSUPPORTED);
        assertThat(io.github.search5.hg4j.repo.OptionCatalog.of(io.github.search5.hg4j.repo.OptionGroup.SERVER)).isNotEmpty();
    }

    /** S05 G-2, S15 11.2: the auto-generated clone bundle format option has no default; the application must supply it. */
    @Test
    void 자동_생성_bundle_형식_옵션에는_기본값이_없다() {
        assertThat(io.github.search5.hg4j.repo.OptionCatalog.find("clone-bundle-formats").defaultValue()).isNull();
    }

    @SuppressWarnings("unused")
    private static final Object UNUSED = new BranchName("x");

    @SuppressWarnings("unused")
    private static NodeId unused() {
        return NodeId.zero();
    }
}
