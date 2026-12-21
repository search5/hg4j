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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S02 7.x 의 txn-pause 와 서버 작업별 rollback: 트랜잭션이 닫히기 직전(훅이 도는 중, pending 파일이 있는 상태)에서 멈춰 세 가지로 끝낸다.
 * 닫기(저장소에 보임), 중단(작업 전 바이트로 돌아감), 갑자기 죽음({@code Runtime.halt}, 다른 JVM): 죽으면 journal 이 남아 쓰기는 거절되고
 * 읽기는 작업 전 모습이며 {@code recover} 가 작업 전 바이트로 되돌린다(실제 hg 의 {@code recover}, {@code verify} 도 같은 결과).
 */
class TxnPauseHaltTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private Path root;
    private Path repo;
    private NodeId base;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static NodeId commit(Hg hg, ParentSpec p, String path, String text) throws Exception {
        return hg.commit().setParent(p).setUser(USER).setMessage(text).setDate(WHEN)
                .addChange(new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null)).call().node();
    }

    @BeforeEach
    void setUp() throws Exception {
        root = SafeFiles.newTempDir("pause");
        repo = root.resolve("r");
        try (Hg hg = Hg.init().setDirectory(repo).setOptions(options()).call()) {
            base = commit(hg, new ParentSpec.Root(), "a.txt", "a\n");
            hg.bookmark().setName("keep").setTarget(base).call();
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(root);
    }

    /** {@code .hg} 아래 모든 파일의 내용 해시(잠금 링크는 뺀다). */
    static Map<String, String> snapshot(Path repoRoot) throws Exception {
        Map<String, String> m = new TreeMap<>();
        Path hg = repoRoot.resolve(".hg");
        try (Stream<Path> s = Files.walk(hg)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = hg.relativize(p).toString();
                if (Files.isSymbolicLink(p) || !Files.isRegularFile(p) || rel.equals("wlock") || rel.equals("store/lock")
                        || rel.startsWith("cache") || rel.equals("last-message.txt")) {
                    continue;
                }
                m.put(rel, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(p))));
            }
        }
        return m;
    }

    private static HgHooks pauseHook(CountDownLatch paused, CountDownLatch go, boolean[] accept) {
        return HgHooks.builder().onPreCommitChangeset(ctx -> {
            paused.countDown();
            try {
                if (!go.await(20, TimeUnit.SECONDS)) {
                    return false;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            return accept[0];
        }).build();
    }

    private void pausedCommit(boolean accept, Runnable whilePaused) throws Exception {
        CountDownLatch paused = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService ex = Executors.newSingleThreadExecutor();
        try (Hg hg = Hg.open(repo, options())) {
            Future<NodeId> f = ex.submit(() -> hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("b")
                    .setDate(WHEN).addChange(new FileChange.Put("sub/b.txt", FileContent.of("b\n".getBytes(StandardCharsets.UTF_8)), null))
                    .setHooks(pauseHook(paused, go, new boolean[] {accept})).call().node());
            assertThat(paused.await(20, TimeUnit.SECONDS)).isTrue();
            try {
                whilePaused.run();
            } finally {
                go.countDown();
            }
            try {
                f.get(20, TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException e) {
                if (!(e.getCause() instanceof HgRejectedException)) {
                    throw e;
                }
            }
        } finally {
            ex.shutdownNow();
        }
    }

    @Test
    void whilePausedLocksJournalAndPendingFilesExistAndAnOutsideReaderSeesTheOldRepository() throws Exception {
        pausedCommit(true, () -> {
            Path store = repo.resolve(".hg/store");
            try {
                assertThat(Files.readSymbolicLink(store.resolve("lock")).toString()).as("저장소 잠금의 소유자").isEqualTo(RepoLock.selfOwner());
                assertThat(Files.readSymbolicLink(repo.resolve(".hg/wlock")).toString()).isEqualTo(RepoLock.selfOwner());
                assertThat(store.resolve("journal")).exists();
                assertThat(store.resolve("00changelog.i.a")).as("닫기 전 훅이 읽는 pending 색인").exists();
                try (Hg outside = Hg.open(repo, options())) {
                    assertThat(outside.tip().call()).as("바깥 읽기는 닫히기 전 모습").isEqualTo(base);
                }
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        try (Hg hg = Hg.open(repo, options())) {
            assertThat(hg.tip().call()).isNotEqualTo(base);
        }
        assertThat(repo.resolve(".hg/store/journal")).doesNotExist();
        assertThat(repo.resolve(".hg/store/00changelog.i.a")).doesNotExist();
        assertThat(repo.resolve(".hg/store/lock")).doesNotExist();
    }

    @Test
    void abortWhilePausedRestoresTheExactBytesAndRollbackAfterCloseDoesToo() throws Exception {
        Map<String, String> before = snapshot(repo);
        pausedCommit(false, () -> { });
        assertThat(snapshot(repo)).as("중단하면 작업 전 바이트").isEqualTo(before);
        assertThat(repo.resolve(".hg/store/lock")).doesNotExist();
        // 닫은 뒤의 rollback 도 작업 전(undo 와 bookmarks 는 작업 전의 것으로 돌아온다: 닫은 작업의 undo 는 지워진다)
        Map<String, String> beforeClose = snapshot(repo);
        pausedCommit(true, () -> { });
        Rollback.Result r = Rollback.rollback(RepoLayout.open(repo), 0, false);
        assertThat(r.applied()).isTrue();
        Map<String, String> afterRollback = snapshot(repo);
        for (String key : beforeClose.keySet()) {
            if (key.startsWith("store/data/") || key.startsWith("store/00") || key.equals("bookmarks") || key.equals("store/fncache")
                    || key.equals("store/phaseroots")) {
                assertThat(afterRollback.get(key)).as(key).isEqualTo(beforeClose.get(key));
            }
        }
        assertThat(afterRollback.keySet().stream().filter(k -> k.startsWith("store/data/sub"))).isEmpty();
    }

    /** 다른 JVM 에서 훅 안에서 {@code Runtime.halt}: 트랜잭션이 열린 채 프로세스가 죽는다. */
    @Test
    void haltWhilePausedLeavesAJournalThatRecoverRollsBackToTheExactBytes() throws Exception {
        Map<String, String> before = snapshot(repo);
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process p = new ProcessBuilder(java, "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp", System.getProperty("java.class.path"), Child.class.getName(), repo.toString())
                .redirectErrorStream(true).start();
        byte[] out = p.getInputStream().readAllBytes();
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).as(new String(out, StandardCharsets.UTF_8)).isEqualTo(7);
        Path store = repo.resolve(".hg/store");
        assertThat(store.resolve("journal")).exists();
        assertThat(Files.isSymbolicLink(store.resolve("lock"))).isTrue();
        assertThat(RepoLock.isStale(Files.readSymbolicLink(store.resolve("lock")).toString())).as("죽은 프로세스를 가리키는 잠금").isTrue();
        // 읽기는 작업 전 모습, 쓰기는 거절
        try (Hg hg = Hg.open(repo, options())) {
            assertThat(hg.tip().call()).isEqualTo(base);
            try {
                commit(hg, new ParentSpec.Node(base), "c.txt", "c\n");
                throw new AssertionError("쓰기가 거절되어야 한다");
            } catch (HgException e) {
                assertThat(e.kind()).isEqualTo(HgErrorKind.ABANDONED);
            }
        }
        // 실제 hg 가 같은 죽은 저장소를 되돌려도 작업 전 바이트이고 verify 가 깨끗하다
        if (TestHg.available()) {
            Path copy = root.resolve("copy");
            copyTree(repo, copy);
            assertThat(TestHg.run(copy, "recover").rc()).isZero();
            assertThat(TestHg.run(copy, "verify", "-q").rc()).isZero();
            assertStoreBytes(snapshot(copy), before);
        }
        // 라이브러리의 recover
        assertThat(Recovery.recover(RepoLayout.open(repo), 0)).isEqualTo(Recovery.Outcome.ROLLED);
        assertStoreBytes(snapshot(repo), before);
        assertThat(store.resolve("journal")).doesNotExist();
        try (Hg hg = Hg.open(repo, options())) {
            assertThat(hg.tip().call()).isEqualTo(base);
            commit(hg, new ParentSpec.Node(base), "c.txt", "c\n");
        }
        if (TestHg.available()) {
            assertThat(TestHg.run(repo, "verify", "-q").rc()).isZero();
        }
    }

    private static void assertStoreBytes(Map<String, String> got, Map<String, String> want) {
        for (var e : want.entrySet()) {
            if (e.getKey().startsWith("store/") && !e.getKey().startsWith("store/undo")) {
                assertThat(got.get(e.getKey())).as(e.getKey()).isEqualTo(e.getValue());
            }
        }
        assertThat(got.keySet().stream().filter(k -> k.startsWith("store/") && !want.containsKey(k)
                && !k.startsWith("store/undo") && !k.startsWith("store/journal")))
                .as("작업이 만든 파일은 남지 않는다").isEmpty();
    }

    private static void copyTree(Path from, Path to) throws IOException {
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

    /** 다른 JVM 의 진입점: 닫기 직전의 훅 안에서 정리 없이 죽는다. */
    public static final class Child {
        private Child() {}

        public static void main(String[] args) throws Exception {
            try (Hg hg = Hg.open(Path.of(args[0]), options())) {
                NodeId tip = hg.tip().call();
                HgHooks hooks = HgHooks.builder().onPreCommitChangeset(ctx -> {
                    Runtime.getRuntime().halt(7);
                    return true;
                }).build();
                hg.commit().setParent(new ParentSpec.Node(tip)).setUser(USER).setMessage("b").setDate(WHEN)
                        .addChange(new FileChange.Put("sub/b.txt", FileContent.of("b\n".getBytes(StandardCharsets.UTF_8)), null))
                        .setHooks(hooks).call();
            }
            System.exit(1);
        }
    }
}
