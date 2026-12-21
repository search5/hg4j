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
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.txn.RepoLock;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S02 A-16a, S03 H-26c: like hg, the local {@code phase} command takes only the repository lock and calls only the {@code prelock} hook. Observed with real hg 7.2:
 * {@code hg phase -p} runs {@code prelock}, {@code pretxnopen}, {@code pretxnclose-phase}, {@code pretxnclose},
 * {@code txnclose-phase} and {@code txnclose} in that order, and {@code prewlock} does not run. The repository lock is still required.
 */
class PhaseCommandLocksTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final String HOOKS = "[ui]\ntimeout = 1\n[hooks]\n" + hook("prewlock") + hook("prelock") + hook("pretxnopen")
            + hook("pretxnclose-phase") + hook("pretxnclose") + hook("txnclose-phase") + hook("txnclose");

    private static String hook(String name) {
        return name + " = echo " + name + " >> .hg/hooklog\n";
    }

    private interface Body {
        void run(Hg hg, Path repo, NodeId draft) throws Exception;
    }

    private static void withRepo(Body body) throws Exception {
        Path work = SafeFiles.newTempDir("phlock");
        try {
            Path repo = work.resolve("r");
            HgEnvironment env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                    .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build();
            Hg.init().setDirectory(repo).setOptions(OpenOptions.defaults().environment(env)).call().close();
            Files.writeString(repo.resolve(".hg/hgrc"), HOOKS, StandardCharsets.UTF_8);
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(env))) {
                NodeId base = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN)
                        .setAllowEmpty(true).call().node();
                NodeId draft = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("d").setDate(WHEN)
                        .addChange(new FileChange.Put("d", FileContent.of("d\n".getBytes(StandardCharsets.UTF_8)), null)).call().node();
                Files.deleteIfExists(repo.resolve(".hg/hooklog"));
                body.run(hg, repo, draft);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void aPhaseMoveCallsPrelockButNotPrewlock() throws Exception {
        withRepo((hg, repo, draft) -> {
            assertThat(hg.phase().setRevisions(List.of(draft)).setPhase(Phase.PUBLIC).call().changed()).isEqualTo(2);
            assertThat(Files.readAllLines(repo.resolve(".hg/hooklog"))).containsExactly("prelock", "pretxnopen",
                    "pretxnclose-phase", "pretxnclose-phase", "pretxnclose", "txnclose-phase", "txnclose-phase", "txnclose"); // two changesets changed
        });
    }

    @Test
    void aPhaseMoveThatChangesNothingStillOpensTheTransactionWithPrelockOnly() throws Exception {
        withRepo((hg, repo, draft) -> {
            hg.phase().setRevisions(List.of(draft)).setPhase(Phase.PUBLIC).call();
            Files.delete(repo.resolve(".hg/hooklog"));
            assertThat(hg.phase().setRevisions(List.of(draft)).setPhase(Phase.PUBLIC).call().changed()).isZero();
            assertThat(Files.readAllLines(repo.resolve(".hg/hooklog"))).containsExactly("prelock", "pretxnopen", "pretxnclose",
                    "txnclose");
        });
    }

    @Test
    void aWorkingDirectoryLockHeldByAnotherProcessDoesNotBlockAPhaseMove() throws Exception {
        withRepo((hg, repo, draft) -> {
            String self = RepoLock.selfOwner();
            Files.createSymbolicLink(repo.resolve(".hg/wlock"), Path.of(self.substring(0, self.lastIndexOf(':')) + ":1"));
            assertThat(hg.phase().setRevisions(List.of(draft)).setPhase(Phase.PUBLIC).call().changed()).isEqualTo(2);
            assertThat(Files.isSymbolicLink(repo.resolve(".hg/wlock"))).as("남의 작업 폴더 잠금은 그대로").isTrue();
        });
    }

    @Test
    void aStoreLockHeldByAnotherProcessStillBlocksAPhaseMove() throws Exception {
        withRepo((hg, repo, draft) -> {
            String self = RepoLock.selfOwner();
            Files.createSymbolicLink(repo.resolve(".hg/store/lock"), Path.of(self.substring(0, self.lastIndexOf(':')) + ":1"));
            assertThatThrownBy(() -> hg.phase().setRevisions(List.of(draft)).setPhase(Phase.PUBLIC).call())
                    .isInstanceOfSatisfying(HgRepositoryException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.LOCKED));
        });
    }

    private static Map<String, String> workStateSnapshot(Path repo) throws Exception {
        Map<String, String> snap = new TreeMap<>();
        for (String rel : List.of(".hg/dirstate", ".hg/merge/state", ".hg/merge/state2", ".hg/wlock", "d")) {
            Path f = repo.resolve(rel);
            snap.put(rel, Files.exists(f) ? java.util.HexFormat.of().formatHex(Files.readAllBytes(f)) : "-");
        }
        return snap;
    }

    @Test
    void aPhaseMoveWaitsForACommitHoldingTheStoreLockThenAppliesAndLeavesWorkStateAlone() throws Exception {
        withRepo((hg, repo, draft) -> {
            Files.writeString(repo.resolve(".hg/hgrc"), HOOKS.replace("timeout = 1", "timeout = 30")
                    + "pretxnclose.slow = if [ -e .hg/slow ]; then rm .hg/slow; echo go > .hg/started; sleep 3; fi\n", StandardCharsets.UTF_8);
            Files.writeString(repo.resolve(".hg/slow"), "x");
            Map<String, String> before;
            HgEnvironment env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                    .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build();
            try (Hg other = Hg.open(repo, OpenOptions.defaults().environment(env)); Hg mover = Hg.open(repo, OpenOptions.defaults().environment(env))) {
                CompletableFuture<Long> commitDone = CompletableFuture.supplyAsync(() -> {
                    try {
                        other.commit().setParent(new ParentSpec.Node(draft)).setUser(USER).setMessage("slow").setDate(WHEN)
                                .addChange(new FileChange.Put("e", FileContent.of("e\n".getBytes(StandardCharsets.UTF_8)), null)).call();
                        return System.nanoTime();
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                });
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                while (!Files.exists(repo.resolve(".hg/started")) && System.nanoTime() < deadline) {
                    Thread.sleep(20);
                }
                if (!Files.exists(repo.resolve(".hg/started")) && commitDone.isDone()) {
                    commitDone.get();
                }
                assertThat(repo.resolve(".hg/started")).exists();
                // while a commit stalls holding the repository lock, plant working-directory state files and check that phase does not touch them
                Files.createDirectories(repo.resolve(".hg/merge"));
                byte[] parents = new byte[40];
                System.arraycopy(draft.toBytes(), 0, parents, 0, 20);
                Files.write(repo.resolve(".hg/dirstate"), parents);
                Files.write(repo.resolve(".hg/merge/state2"), new byte[] {9, 8, 7});
                before = workStateSnapshot(repo);
                int changed = mover.phase().setRevisions(List.of(draft)).setPhase(Phase.PUBLIC).call().changed();
                long phaseDone = System.nanoTime();
                long commitEnd = commitDone.get(20, TimeUnit.SECONDS);
                assertThat(changed).as("기다렸다가 반영한다(base 와 draft)").isEqualTo(2);
                assertThat(phaseDone).as("phase 는 commit 이 저장소 잠금을 놓은 뒤에 끝난다").isGreaterThanOrEqualTo(commitEnd - TimeUnit.MILLISECONDS.toNanos(50));
            }
            Map<String, String> after = workStateSnapshot(repo);
            assertThat(after).as("phase 와 commit 은 dirstate, 병합 상태, 작업 파일을 건드리지 않는다").isEqualTo(before);
        });
    }
}
