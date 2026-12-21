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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.OperationKind;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.spi.HgEvent;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * For the same write command, the operation kind in the PRE_TRANSACTION hook context and the operation kind of the {@code WRITE_COMPLETED} event have the same value, and that value
 * matches the command (PHASE for phase, BOOKMARK for bookmark, PULL for pull, UNBUNDLE for unbundle and so on; the values of the public enumeration are used without any workaround).
 */
class OperationKindEventTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private final List<String> pre = Collections.synchronizedList(new ArrayList<>());
    private final List<HgEvent> events = Collections.synchronizedList(new ArrayList<>());
    private volatile boolean armed;
    private volatile Path repoDir;

    private HgEnvironment env() {
        HgHooks hooks = HgHooks.builder().onPreTransaction(ctx -> {
            if (armed) {
                pre.add(ctx.operation().name());
            }
            return true;
        }).build();
        return HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .addressPolicy(AddressPolicy.builder().allowLocalSources(true).allow("127.0.0.1").build()).hooks(hooks)
                .eventListener(e -> {
                    if (armed && e.kind() == HgEvent.Kind.WRITE_COMPLETED) {
                        events.add(e);
                    }
                }).build();
    }

    private List<String> completed() {
        return events.stream().map(e -> e.operation().name()).toList();
    }

    private NodeId commit(Hg hg, NodeId parent, String name) throws Exception {
        return hg.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(parent)).setUser(USER).setMessage(name)
                .setDate(WHEN).addChange(new FileChange.Put(name, FileContent.of((name + "\n").getBytes(StandardCharsets.UTF_8)), null)).call()
                .node();
    }

    private interface Step {
        void run(Hg hg, NodeId base, NodeId a, NodeId b) throws Exception;
    }

    /** Builds the scene, arms the hooks, performs one write, and checks that the operation kinds of the hook context and of the event are each exactly {@code expected}. */
    private void check(String name, OperationKind expected, Step step) throws Exception {
        Path work = SafeFiles.newTempDir("opk");
        repoDir = work.resolve("r");
        try (Hg hg = Hg.init().setDirectory(repoDir).setOptions(OpenOptions.defaults().environment(env())).call()) {
            NodeId base = commit(hg, null, "base");
            NodeId a = commit(hg, base, "a");
            NodeId b = commit(hg, base, "b");
            pre.clear();
            events.clear();
            armed = true;
            step.run(hg, base, a, b);
            armed = false;
            assertThat(pre).as(name + " 훅 문맥").containsExactly(expected.name());
            assertThat(completed()).as(name + " WRITE_COMPLETED").containsExactly(expected.name());
        } finally {
            armed = false;
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void localWritesReportTheirOwnKind() throws Exception {
        check("commit", OperationKind.COMMIT, (hg, base, a, b) -> commit(hg, a, "c"));
        check("tag", OperationKind.TAG, (hg, base, a, b) -> hg.tag().setParent(new ParentSpec.Node(a)).setUser(USER).setMessage("t")
                .setDate(WHEN).setNames(List.of("v1")).setTarget(base).call());
        check("merge", OperationKind.MERGE, (hg, base, a, b) -> hg.merge().setP1(a).setP2(b).setUser(USER).setMessage("m").setDate(WHEN).call());
        check("squash", OperationKind.SQUASH, (hg, base, a, b) -> hg.squash().setP1(a).setP2(b).setUser(USER).setMessage("s").setDate(WHEN)
                .call());
        check("graft", OperationKind.GRAFT, (hg, base, a, b) -> hg.graft().setDestination(a).setSources(List.of(b)).call());
        check("bookmark 놓기", OperationKind.BOOKMARK, (hg, base, a, b) -> hg.bookmark().setName("x").setTarget(a).call());
        check("phase", OperationKind.PHASE, (hg, base, a, b) -> hg.phase().setRevisions(List.of(a)).setPhase(Phase.SECRET).setForce(true).call());
        check("rebuildFncache", OperationKind.REBUILD_FNCACHE, (hg, base, a, b) -> {
            Files.write(repoDir.resolve(".hg/store/fncache"), new byte[0]); // something must change for a notification to occur
            hg.rebuildFncache().call();
        });
    }

    @Test
    void bookmarkDeleteAndRenameReportBookmark() throws Exception {
        check("bookmark 지우기", OperationKind.BOOKMARK, (hg, base, a, b) -> {
            armed = false;
            hg.bookmark().setName("x").setTarget(a).call();
            armed = true;
            pre.clear();
            events.clear();
            hg.bookmark().setName("x").setDelete(true).call();
        });
        check("bookmark 이름 바꾸기", OperationKind.BOOKMARK, (hg, base, a, b) -> {
            armed = false;
            hg.bookmark().setName("x").setTarget(a).call();
            armed = true;
            pre.clear();
            events.clear();
            hg.bookmark().setName("x").setRename("y").call();
        });
    }

    @Test
    void rollbackAndRecoverReportTheirOwnKind() throws Exception {
        check("rollback", OperationKind.ROLLBACK, (hg, base, a, b) -> hg.rollback().call());
        check("recover", OperationKind.RECOVER, (hg, base, a, b) -> {
            Files.write(repoDir.resolve(".hg/store/journal"), new byte[0]);
            assertThat(hg.recover().call().recovered()).isTrue();
        });
    }

    @Test
    void pullAndUnbundleReportTheirOwnKind() throws Exception {
        Path src = SafeFiles.newTempDir("opk-src");
        try {
            Path bundle = src.resolve("s.hg");
            try (Hg s = Hg.init().setDirectory(src.resolve("s")).setOptions(OpenOptions.defaults().environment(
                    HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build())).call()) {
                NodeId r = commit(s, null, "base");
                commit(s, r, "other");
                s.bundle().setOutput(bundle).setAll(true).call();
            }
            check("로컬 pull", OperationKind.PULL, (hg, base, a, b) -> hg.pull().setSource(src.resolve("s").toString()).call());
            check("unbundle", OperationKind.UNBUNDLE, (hg, base, a, b) -> hg.unbundle().setSource(bundle).call());
        } finally {
            SafeFiles.deleteTree(src);
        }
    }

    @Test
    void remotePullReportsPull() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path src = SafeFiles.newTempDir("opk-remote");
        try {
            try (Hg s = Hg.init().setDirectory(src.resolve("s")).setOptions(OpenOptions.defaults().environment(
                    HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build())).call()) {
                commit(s, commit(s, null, "base"), "other");
            }
            try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(src, src.resolve("s"), List.of())) {
                check("원격 pull", OperationKind.PULL,
                        (hg, base, a, b) -> hg.pull().setSource("http://127.0.0.1:" + serve.port + "/").call());
            }
        } finally {
            SafeFiles.deleteTree(src);
        }
    }

    @Test
    void forkWritesOnlyTheNewRepositoryAndSignalsNothing() throws Exception {
        Path work = SafeFiles.newTempDir("opk-fork");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(OpenOptions.defaults().environment(env())).call()) {
            NodeId base = commit(hg, null, "base");
            commit(hg, base, "a");
            NodeId s = commit(hg, base, "s");
            hg.phase().setRevisions(List.of(s)).setPhase(Phase.SECRET).setForce(true).call(); // there is an invisible changeset, so this takes the rewrite path
            armed = true;
            hg.fork().setDestination(work.resolve("f")).call();
            armed = false;
            assertThat(completed()).as("fork 는 원본에 쓰지 않는다").isEmpty();
            assertThat(pre).as("fork 는 preTransaction 을 부르지 않는다").isEmpty();
        } finally {
            armed = false;
            SafeFiles.deleteTree(work);
        }
    }

    @SuppressWarnings("unused")
    private static void unused(Consumer<String> c) {}
}
