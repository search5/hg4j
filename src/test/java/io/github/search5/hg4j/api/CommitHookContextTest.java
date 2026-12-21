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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.OperationKind;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.hooks.CommitContext;
import io.github.search5.hg4j.hooks.HgHooks;

import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S03 J-15, J-3 / S14 H-8: the context received by an application Java hook (PRE_COMMIT_CHANGESET) of commit-like commands, and the view of the repository before it is closed. */
class CommitHookContextTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static Hg init(Path work) throws Exception {
        Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call();
        hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN).setAllowEmpty(true).call();
        return hg;
    }

    @Test
    void commitHookGetsTheNewChangesetAndAReadOnlyPendingRepository() throws Exception {
        Path work = SafeFiles.newTempDir("chc");
        try (Hg hg = init(work)) {
            NodeId base = hg.tip().call();
            List<CommitContext> seen = new ArrayList<>();
            List<NodeId> tips = new ArrayList<>();
            List<String> text = new ArrayList<>();
            HgHooks hooks = HgHooks.builder().onPreCommitChangeset(ctx -> {
                seen.add(ctx);
                tips.add(ctx.repository().tip().call());
                text.add(new String(ctx.repository().cat().setRevision(ctx.node()).setPath("a.txt").call(), StandardCharsets.UTF_8));
                assertThatThrownBy(() -> ctx.repository().commit()).isInstanceOf(IllegalStateException.class);
                return true;
            }).build();
            var result = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("m").setDate(WHEN)
                    .addChange(new FileChange.Put("a.txt", FileContent.of("hello".getBytes(StandardCharsets.UTF_8)), null))
                    .setHooks(hooks).call();
            assertThat(seen).hasSize(1);
            CommitContext c = seen.get(0);
            assertThat(c.node()).isEqualTo(result.node());
            assertThat(c.parents()).containsExactly(base);
            assertThat(c.branch()).isEqualTo("default");
            assertThat(c.user()).contains("Tester");
            assertThat(c.operation()).isEqualTo(OperationKind.COMMIT);
            assertThat(c.env()).containsEntry("HG_HOOKTYPE", "pretxncommit");
            assertThat(c.tagNames()).isEmpty();
            assertThat(c.tagTarget()).isNull();
            assertThat(tips).as("닫기 전에도 새 changeset 이 보인다").containsExactly(result.node());
            assertThat(text).containsExactly("hello");
            assertThatThrownBy(() -> c.repository().tip().call()).as("훅이 끝나면 쓸 수 없다").isInstanceOf(IllegalStateException.class);
            assertThat(hg.tip().call()).isEqualTo(result.node());
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void commitHookReturningFalseRejectsWithHookKindAndLeavesTheRepository() throws Exception {
        Path work = SafeFiles.newTempDir("chc");
        try (Hg hg = init(work)) {
            NodeId base = hg.tip().call();
            HgHooks hooks = HgHooks.builder().onPreCommitChangeset(ctx -> false).build();
            assertThatThrownBy(() -> hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("m").setDate(WHEN)
                    .addChange(new FileChange.Put("a.txt", FileContent.of("x".getBytes(StandardCharsets.UTF_8)), null))
                    .setHooks(hooks).call()).isInstanceOfSatisfying(HgRejectedException.class,
                            e -> assertThat(e.kind()).isEqualTo(HgErrorKind.HOOK));
            assertThat(hg.tip().call()).isEqualTo(base);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void tagCommitHookGetsTagNamesAndTarget() throws Exception {
        Path work = SafeFiles.newTempDir("chc");
        try (Hg hg = init(work)) {
            NodeId base = hg.tip().call();
            List<CommitContext> seen = new ArrayList<>();
            HgHooks hooks = HgHooks.builder().onPreCommitChangeset(ctx -> { seen.add(ctx); return true; }).build();
            hg.tag().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("Added tag v1").setDate(WHEN).setNames(List.of("v1")).setTarget(base)
                    .setHooks(hooks).call();
            assertThat(seen).hasSize(1);
            assertThat(seen.get(0).operation()).isEqualTo(OperationKind.TAG);
            assertThat(seen.get(0).tagNames()).containsExactly("v1");
            assertThat(seen.get(0).tagTarget()).isEqualTo(base);
            assertThat(seen.get(0).parents()).containsExactly(base);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static NodeId[] twoHeads(Hg hg) throws Exception {
        NodeId base = hg.tip().call();
        NodeId a = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("a").setDate(WHEN)
                .addChange(new FileChange.Put("a", FileContent.of("a\n".getBytes(StandardCharsets.UTF_8)), null)).call().node();
        NodeId b = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("b").setDate(WHEN)
                .addChange(new FileChange.Put("b", FileContent.of("b\n".getBytes(StandardCharsets.UTF_8)), null)).call().node();
        return new NodeId[] {base, a, b};
    }

    @Test
    void squashHookGetsACommitContextWithoutClassCastException() throws Exception {
        Path work = SafeFiles.newTempDir("chc");
        try (Hg hg = init(work)) {
            NodeId[] n = twoHeads(hg);
            List<CommitContext> seen = new ArrayList<>();
            List<NodeId> tips = new ArrayList<>();
            HgHooks hooks = HgHooks.builder().onPreCommitChangeset(ctx -> {
                seen.add(ctx);
                tips.add(ctx.repository().tip().call());
                return true;
            }).build();
            var out = hg.squash().setP1(n[1]).setP2(n[2]).setUser(USER).setMessage("s").setDate(WHEN).setHooks(hooks).call();
            NodeId made = ((io.github.search5.hg4j.model.MergeOutcome.Created) out).node();
            assertThat(seen).hasSize(1);
            assertThat(seen.get(0).operation()).isEqualTo(OperationKind.SQUASH);
            assertThat(seen.get(0).node()).isEqualTo(made);
            assertThat(seen.get(0).env()).containsEntry("HG_HOOKTYPE", "pretxncommit");
            assertThat(tips).containsExactly(made);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void graftHookGetsACommitContextWithoutClassCastException() throws Exception {
        Path work = SafeFiles.newTempDir("chc");
        try (Hg hg = init(work)) {
            NodeId[] n = twoHeads(hg);
            List<CommitContext> seen = new ArrayList<>();
            HgHooks hooks = HgHooks.builder().onPreCommitChangeset(ctx -> {
                seen.add(ctx);
                return true;
            }).build();
            var out = hg.graft().setDestination(n[1]).setSources(List.of(n[2])).setHooks(hooks).call();
            assertThat(out).isInstanceOf(io.github.search5.hg4j.model.GraftOutcome.Applied.class);
            assertThat(seen).hasSize(1);
            assertThat(seen.get(0).operation()).isEqualTo(OperationKind.GRAFT);
            assertThat(seen.get(0).parents()).containsExactly(n[1]);
            assertThat(seen.get(0).env()).containsEntry("HG_HOOKTYPE", "pretxncommit");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void mergeHookGetsTwoParentsAndThePendingMergeChangeset() throws Exception {
        Path work = SafeFiles.newTempDir("chc");
        try (Hg hg = init(work)) {
            NodeId base = hg.tip().call();
            NodeId a = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("a").setDate(WHEN)
                    .addChange(new FileChange.Put("a", FileContent.of("a\n".getBytes(StandardCharsets.UTF_8)), null)).call().node();
            NodeId b = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("b").setDate(WHEN)
                    .addChange(new FileChange.Put("b", FileContent.of("b\n".getBytes(StandardCharsets.UTF_8)), null)).call().node();
            List<CommitContext> seen = new ArrayList<>();
            List<NodeId> tips = new ArrayList<>();
            HgHooks hooks = HgHooks.builder().onPreCommitChangeset(ctx -> {
                seen.add(ctx);
                tips.add(ctx.repository().tip().call());
                return true;
            }).build();
            var out = hg.merge().setP1(a).setP2(b).setUser(USER).setMessage("m").setDate(WHEN).setHooks(hooks).call();
            assertThat(out).isInstanceOf(io.github.search5.hg4j.model.MergeOutcome.Created.class);
            NodeId merged = ((io.github.search5.hg4j.model.MergeOutcome.Created) out).node();
            assertThat(seen).hasSize(1);
            assertThat(seen.get(0).operation()).isEqualTo(OperationKind.MERGE);
            assertThat(seen.get(0).parents()).containsExactly(a, b);
            assertThat(seen.get(0).node()).isEqualTo(merged);
            assertThat(tips).containsExactly(merged);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
