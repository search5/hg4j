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
package io.github.search5.hg4j.internal.txn;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S02 A-78 (stricter than the original): a fork takes the source's repository lock and rejects a leftover transaction (journal) and a half-finished rollback marker.
 * This test covers the lock held by another thread and detecting a half-rolled-back repository through a stale lock (a leftover journal is covered by
 * {@code S08RulesTest}, rejection of every write operation by {@code WriteGuardMatrixTest}).
 */
class ForkOriginGuardTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private Path root;
    private Path repo;
    private Path dst;

    private static OpenOptions options() {
        HgEnvironment env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .limits(HgLimits.builder().lockTimeout(Duration.ZERO).build()).build();
        return OpenOptions.defaults().environment(env);
    }

    @BeforeEach
    void setUp() throws Exception {
        root = SafeFiles.newTempDir("fog");
        repo = root.resolve("r");
        dst = root.resolve("fork");
        try (Hg hg = Hg.init().setDirectory(repo).setOptions(options()).call()) {
            NodeId a = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("a").setDate(WHEN)
                    .addChange(new FileChange.Put("a.txt", FileContent.of("a\n".getBytes(StandardCharsets.UTF_8)), null)).call().node();
            hg.commit().setParent(new ParentSpec.Node(a)).setUser(USER).setMessage("b").setDate(WHEN)
                    .addChange(new FileChange.Put("a.txt", FileContent.of("a\nb\n".getBytes(StandardCharsets.UTF_8)), null)).call();
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(root);
    }

    private HgErrorKind forkKind() throws Exception {
        try (Hg hg = Hg.open(repo, options())) {
            hg.fork().setDestination(dst).call();
            return null;
        } catch (HgException e) {
            return e.kind();
        }
    }

    // S08 R-103: a fork holds the source's repository lock (hard links: S08GapRulesTest, detaching from the source: TransactionTest)
    @Test
    void forkWaitsForTheSourceStoreLockAndFailsWithLockedWhenItIsHeldElsewhere() throws Exception {
        ExecutorService ex = Executors.newSingleThreadExecutor();
        try {
            // another thread holds both locks (while a transaction is open)
            java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
            Future<?> holder = ex.submit(() -> {
                try (Transaction tx = Transaction.open(RepoLayout.open(repo), "pull", java.util.List.of(), 0)) {
                    held.countDown();
                    release.await();
                    tx.abort();
                }
                return null;
            });
            assertThat(held.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(forkKind()).isEqualTo(HgErrorKind.LOCKED);
            assertThat(dst).doesNotExist();
            release.countDown();
            holder.get(10, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            ex.shutdownNow();
        }
        assertThat(forkKind()).as("잠금이 풀린 뒤에는 성공").isNull();
        assertThat(dst.resolve(".hg/store/journal")).doesNotExist();
    }

    @Test
    void forkDetectsAHalfRolledBackSourceThroughAStaleLockAndKeepsRefusingAfterwards() throws Exception {
        Path store = repo.resolve(".hg/store");
        long cl = Files.size(store.resolve("00changelog.i"));
        long mf = Files.size(store.resolve("00manifest.i"));
        // shape of a half-finished rollback: changelog equals its recorded length while manifest is longer than recorded (A-91)
        Files.writeString(store.resolve("undo"), "00changelog.i\u0000" + cl + "\n00manifest.i\u0000" + (mf - 1) + "\n",
                StandardCharsets.ISO_8859_1);
        Files.createSymbolicLink(store.resolve("lock"), Path.of(StateRepos.staleOwner()));
        assertThat(forkKind()).isEqualTo(HgErrorKind.ROLLBACK_INCOMPLETE);
        assertThat(dst).doesNotExist();
        assertThat(store.resolve("rollback-incomplete")).exists();
        assertThat(store.resolve("lock")).as("거절하면 잠금을 놓는다").doesNotExist();
        assertThat(forkKind()).as("표지가 있어 낡은 잠금이 없어도 거절").isEqualTo(HgErrorKind.ROLLBACK_INCOMPLETE);
        assertThat(dst).doesNotExist();
        try (Hg hg = Hg.open(repo, options())) {
            assertThat(hg.tip().call()).as("읽기는 된다").isNotNull();
        }
    }
}
