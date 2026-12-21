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
package io.github.search5.hg4j.internal.merge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.write.BookmarkExpectation;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.Landing;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S13 rules that have no golden value (implementation test items): an already existing node (X-10), bookmark selection (W-2, W-8), publishing (W-3), a single transaction (X-2), undo name, and no change. */
class MergeRulesTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static Hg newRepo(Path dir) throws Exception {
        return Hg.init().setDirectory(dir).setOptions(OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build())).call();
    }

    private static String commit(Hg hg, ParentSpec parent, String msg, String file, String text) throws Exception {
        return hg.commit().setParent(parent).setUser(USER).setMessage(msg).setDate(WHEN)
                .addChange(new FileChange.Put(file, FileContent.of(text.getBytes()), null)).call().node().toHex();
    }

    /** Two heads diverged from base: ours adds a, theirs adds b. */
    private record Fork(String base, String ours, String theirs) {}

    private static Fork fork(Hg hg) throws Exception {
        String base = commit(hg, new ParentSpec.Root(), "base", "k", "k\n");
        String ours = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "ours", "a", "a\n");
        String theirs = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "theirs", "b", "b\n");
        return new Fork(base, ours, theirs);
    }

    private static io.github.search5.hg4j.api.MergeCommand merge(Hg hg, Fork f) {
        return hg.merge().setP1(NodeId.fromHex(f.ours())).setP2(NodeId.fromHex(f.theirs())).setUser(USER).setMessage("m").setDate(WHEN);
    }

    @Test
    void 비_UTF8_파일_이름의_병합은_바이트를_유지하고_원본_hg_verify_를_통과한다() throws Exception {
        Path work = SafeFiles.newTempDir("mr");
        try (Hg hg = newRepo(work.resolve("r"))) {
            io.github.search5.hg4j.RepoPath ours = io.github.search5.hg4j.RepoPath.ofBytes(new byte[] {(byte) 0xff, 'a', '/', (byte) 0xc3, 0x28});
            io.github.search5.hg4j.RepoPath theirs = io.github.search5.hg4j.RepoPath.ofBytes(new byte[] {(byte) 0xfe, 'b'});
            NodeId base = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN)
                    .addChange(new FileChange.Put(io.github.search5.hg4j.RepoPath.ofBytes(new byte[] {'k', (byte) 0x80}),
                            FileContent.of("k\n".getBytes()), null)).call().node();
            NodeId o = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("ours").setDate(WHEN)
                    .addChange(new FileChange.Put(ours, FileContent.of("a\n".getBytes()), null)).call().node();
            NodeId t = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("theirs").setDate(WHEN)
                    .addChange(new FileChange.Put(theirs, FileContent.of("b\n".getBytes()), null)).call().node();
            MergeOutcome.Created c = (MergeOutcome.Created) hg.merge().setP1(o).setP2(t).setUser(USER).setMessage("m").setDate(WHEN).call();
            assertThat(hg.cat().setRevision(c.node()).setPath(theirs).call()).isEqualTo("b\n".getBytes());
            assertThat(hg.cat().setRevision(c.node()).setPath(ours).call()).isEqualTo("a\n".getBytes());
            assertThat(MergePublicApiTest.hg(work.resolve("r"), "verify", "-q")).isEqualTo("#0");
            assertThat(MergePublicApiTest.hg(work.resolve("r"), "files", "-r", "tip", "-T", "{path|hex}\\n"))
                    .isEqualTo("6b80\nfe62\nff612fc328\n#0");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 이미_있는_node_는_새로_쓰지_않고_undo_를_덮지_않는다() throws Exception {
        Path work = SafeFiles.newTempDir("mr");
        try (Hg hg = newRepo(work.resolve("r"))) {
            Fork f = fork(hg);
            MergeOutcome.Created first = (MergeOutcome.Created) merge(hg, f).call();
            assertThat(first.written()).isTrue();
            assertThat(first.alreadyExisted()).isFalse();
            Path undo = work.resolve("r/.hg/store/undo");
            byte[] undoBefore = Files.exists(undo) ? Files.readAllBytes(undo) : new byte[0];
            String snap = MergePublicApiTest.snapshot(work.resolve("r"));
            MergeOutcome.Created again = (MergeOutcome.Created) merge(hg, f).call();
            assertThat(again.node()).isEqualTo(first.node());
            assertThat(again.alreadyExisted()).isTrue();
            assertThat(again.written()).isFalse();
            assertThat(MergePublicApiTest.snapshot(work.resolve("r"))).as("새 changeset 이 없으면 저장소와 undo 가 그대로").isEqualTo(snap);
            assertThat(Files.exists(undo) ? Files.readAllBytes(undo) : new byte[0]).isEqualTo(undoBefore);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void bookmark_는_기대_대상이_맞을_때만_옮기고_갈라진_이름을_지운다() throws Exception {
        Path work = SafeFiles.newTempDir("mr");
        try (Hg hg = newRepo(work.resolve("r"))) {
            Fork f = fork(hg);
            hg.bookmark().setName("main").setTarget(NodeId.fromHex(f.ours())).call();
            hg.bookmark().setName("main@old").setTarget(NodeId.fromHex(f.base())).call();
            hg.bookmark().setName("other@x").setTarget(NodeId.fromHex(f.base())).call();
            String snap = MergePublicApiTest.snapshot(work.resolve("r"));
            // a different expectation target is reported as concurrent before any computation, and the repository stays unchanged (W-8)
            assertThatThrownBy(() -> merge(hg, f).setLanding(new Landing("main", new BookmarkExpectation.At(NodeId.fromHex(f.theirs())), false, null)).call())
                    .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONCURRENT));
            assertThat(MergePublicApiTest.snapshot(work.resolve("r"))).isEqualTo(snap);
            MergeOutcome.Created c = (MergeOutcome.Created) merge(hg, f)
                    .setLanding(new Landing("main", new BookmarkExpectation.At(NodeId.fromHex(f.ours())), false, null)).call();
            String bm = Files.readString(work.resolve("r/.hg/bookmarks"));
            assertThat(bm).contains(c.node().toHex() + " main").doesNotContain("main@old").contains("other@x");
            assertThat(c.bookmarkMoves()).extracting(m -> m.name()).contains("main", "main@old");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 게시를_고르면_결과와_조상이_public_이고_한_번의_rollback_으로_되돌아간다() throws Exception {
        Path work = SafeFiles.newTempDir("mr");
        try (Hg hg = newRepo(work.resolve("r"))) {
            Fork f = fork(hg);
            MergeOutcome.Created c = (MergeOutcome.Created) merge(hg, f).setLanding(new Landing(null, null, true, null)).call();
            assertThat(c.published()).isTrue();
            assertThat(Files.readString(work.resolve("r/.hg/store/phaseroots"))).isEmpty();
            var rb = hg.rollback().call();
            assertThat(rb).isNotNull();
            assertThat(MergePublicApiTest.hg(work.resolve("r"), "heads", "--template", "{node}\n")).contains(f.ours()).contains(f.theirs());
            assertThat(Files.readString(work.resolve("r/.hg/store/phaseroots"))).as("rollback 한 번으로 요청 전과 같다").doesNotContain(c.node().toHex());
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void squash_의_변화_없음은_거절이_아니라_결과이고_저장소는_그대로이다() throws Exception {
        Path work = SafeFiles.newTempDir("mr");
        try (Hg hg = newRepo(work.resolve("r"))) {
            String base = commit(hg, new ParentSpec.Root(), "base", "k", "k\n");
            String a = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "a", "a", "a\n");
            // p2 is an ancestor of p1 (allowed selection): the result tree equals p1
            String snap = MergePublicApiTest.snapshot(work.resolve("r"));
            MergeOutcome o = hg.squash().setP1(NodeId.fromHex(a)).setP2(NodeId.fromHex(base)).setUser(USER).setMessage("m").setDate(WHEN)
                    .setAllowAncestorMerge(true).call();
            assertThat(o).isInstanceOf(MergeOutcome.NoChange.class);
            assertThat(MergePublicApiTest.snapshot(work.resolve("r"))).isEqualTo(snap);
            assertThatThrownBy(() -> hg.merge().setP1(NodeId.fromHex(a)).setP2(NodeId.fromHex(a)).setUser(USER).setMessage("m").setDate(WHEN).call())
                    .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.ANCESTOR));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 병합_결과는_실제_hg_가_읽고_undo_이름은_commit_이다() throws Exception {
        Path work = SafeFiles.newTempDir("mr");
        try (Hg hg = newRepo(work.resolve("r"))) {
            Fork f = fork(hg);
            MergeOutcome.Created c = (MergeOutcome.Created) merge(hg, f).call();
            assertThat(Files.readString(work.resolve("r/.hg/undo.desc"))).contains("commit");
            assertThat(MergePublicApiTest.hg(work.resolve("r"), "verify", "-q")).endsWith("#0");
            assertThat(MergePublicApiTest.hg(work.resolve("r"), "log", "-r", c.node().toHex(), "--template", "{p1node} {p2node}"))
                    .startsWith(f.ours() + " " + f.theirs());
            assertThat(Files.exists(work.resolve("r/.hg/last-message.txt"))).isFalse();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 기대_내용_secret_입력은_명시_없이는_unknown() throws Exception {
        Path work = SafeFiles.newTempDir("mr");
        try (Hg hg = newRepo(work.resolve("r"))) {
            String base = commit(hg, new ParentSpec.Root(), "base", "k", "k\n");
            String secret = hg.commit().setParent(new ParentSpec.Node(NodeId.fromHex(base))).setUser(USER).setMessage("s").setDate(WHEN)
                    .setPhase(io.github.search5.hg4j.Phase.SECRET).addChange(new FileChange.Put("s", FileContent.of("s\n".getBytes()), null)).call().node().toHex();
            String other = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "o", "o", "o\n");
            assertThatThrownBy(() -> hg.treeMerge().setOurs(NodeId.fromHex(other)).setTheirs(NodeId.fromHex(secret)).call())
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain("s\n"));
            var tr = hg.includingSecret().treeMerge().setOurs(NodeId.fromHex(other)).setTheirs(NodeId.fromHex(secret)).call();
            assertThat(tr.additions()).hasSize(1);
            MergeOutcome.Created c = (MergeOutcome.Created) hg.includingSecret().merge().setP1(NodeId.fromHex(other)).setP2(NodeId.fromHex(secret))
                    .setUser(USER).setMessage("m").setDate(WHEN).call();
            assertThat(MergePublicApiTest.hg(work.resolve("r"), "log", "-r", c.node().toHex(), "--template", "{phase}")).startsWith("secret");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 입력_거절은_저장소를_바꾸지_않고_종류가_구별된다() throws Exception {
        Path work = SafeFiles.newTempDir("mr");
        try (Hg hg = newRepo(work.resolve("r"))) {
            Fork f = fork(hg);
            String snap = MergePublicApiTest.snapshot(work.resolve("r"));
            record Case(HgErrorKind kind, java.util.function.Supplier<io.github.search5.hg4j.api.MergeCommand> cmd) {}
            List<Case> cases = List.of(
                    new Case(HgErrorKind.EXTRA, () -> merge(hg, f).addExtra("branch", new byte[] {'x'})),
                    new Case(HgErrorKind.EXTRA, () -> merge(hg, f).addExtra("a:b", new byte[] {'x'})),
                    new Case(HgErrorKind.BRANCH, () -> merge(hg, f).setBranch(new io.github.search5.hg4j.BranchName("tip"))),
                    new Case(HgErrorKind.USER, () -> merge(hg, f).setUser(new HgUser("  "))),
                    new Case(HgErrorKind.MESSAGE, () -> merge(hg, f).setMessage("  \n ")),
                    new Case(HgErrorKind.UNKNOWN, () -> merge(hg, f).setP2(NodeId.fromHex("1".repeat(40)))));
            for (Case c : cases) {
                assertThatThrownBy(() -> c.cmd().get().call()).as(c.kind().name()).satisfies(e -> assertThat(
                        e instanceof io.github.search5.hg4j.errors.HgException h ? kindOf(h) : null).isEqualTo(c.kind()));
            }
            assertThat(MergePublicApiTest.snapshot(work.resolve("r"))).isEqualTo(snap);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static HgErrorKind kindOf(io.github.search5.hg4j.errors.HgException e) {
        if (e instanceof HgRejectedException r) {
            return r.kind();
        }
        if (e instanceof io.github.search5.hg4j.errors.HgLookupException l) {
            return l.kind();
        }
        return null;
    }

    @Test
    void 같은_기대_대상의_동시_병합은_정확히_하나만_성공한다() throws Exception {
        Path work = SafeFiles.newTempDir("mr");
        try (Hg hg = newRepo(work.resolve("r"))) {
            Fork f = fork(hg);
            hg.bookmark().setName("main").setTarget(NodeId.fromHex(f.ours())).call();
            int n = 4;
            java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(n);
            java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
            List<java.util.concurrent.Future<String>> results = new java.util.ArrayList<>();
            for (int i = 0; i < n; i++) {
                String msg = "m" + i;
                results.add(pool.submit(() -> {
                    go.await();
                    try {
                        hg.merge().setP1(NodeId.fromHex(f.ours())).setP2(NodeId.fromHex(f.theirs())).setUser(USER).setMessage(msg).setDate(WHEN)
                                .setLanding(new Landing("main", new BookmarkExpectation.At(NodeId.fromHex(f.ours())), false, null)).call();
                        return "ok";
                    } catch (HgRejectedException e) {
                        return e.kind().name();
                    }
                }));
            }
            go.countDown();
            int ok = 0;
            int concurrent = 0;
            for (var r : results) {
                String v = r.get();
                ok += v.equals("ok") ? 1 : 0;
                concurrent += v.equals("CONCURRENT") ? 1 : 0;
            }
            pool.shutdown();
            assertThat(ok).isEqualTo(1);
            assertThat(concurrent).isEqualTo(n - 1);
            assertThat(MergePublicApiTest.hg(work.resolve("r"), "verify", "-q")).endsWith("#0");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 남은_journal_이_있으면_쓰기는_abandoned_로_거절하고_미리_보기는_허용한다() throws Exception {
        Path work = SafeFiles.newTempDir("mr");
        try (Hg hg = newRepo(work.resolve("r"))) {
            Fork f = fork(hg);
            Files.write(work.resolve("r/.hg/store/journal"), new byte[] {'x'});
            String snap = MergePublicApiTest.snapshot(work.resolve("r"));
            MergeOutcome dry = merge(hg, f).setDryRun(true).call();
            assertThat(dry).isInstanceOf(MergeOutcome.Created.class);
            assertThatThrownBy(() -> merge(hg, f).call()).isInstanceOfSatisfying(io.github.search5.hg4j.errors.HgRepositoryException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.ABANDONED));
            assertThat(MergePublicApiTest.snapshot(work.resolve("r"))).as("거절은 아무것도 바꾸지 않는다").isEqualTo(snap);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
