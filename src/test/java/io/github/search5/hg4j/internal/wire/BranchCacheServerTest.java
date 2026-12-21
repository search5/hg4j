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
package io.github.search5.hg4j.internal.wire;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.query.BranchCache;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.Query;
import io.github.search5.hg4j.internal.query.RepoState;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** S01 F-33a: 서버의 branchmap, heads 가 쓰는 쪽이 만든 캐시를 읽기만 하고, 틀리거나 망가진 캐시는 무시하는지. */
class BranchCacheServerTest {
    private static int seq;

    /** 큰 설명으로 commit 해 changelog 색인이 inline 을 벗어나게 한다(번호마다 다른 파일). */
    private static void grow(Path repo) throws Exception {
        seq++;
        try (Hg hg = Hg.open(repo)) {
            hg.commit().setParent(new io.github.search5.hg4j.write.ParentSpec.Node(hg.tip().call()))
                    .setUser(new io.github.search5.hg4j.HgUser("t <t@example.org>")).setMessage("x".repeat(300_000))
                    .addChange(new io.github.search5.hg4j.write.FileChange.Put("bc" + seq,
                            io.github.search5.hg4j.FileContent.of(new byte[] {(byte) seq}), null)).call();
        }
    }

    private static Path cacheFile(WireFixture f) {
        return f.repo.resolve(".hg/cache/" + BranchCache.FILE_NAME);
    }

    /** `.hg/cache` 의 파일 이름, 크기, 수정 시각(밀리초), 내용을 한 글로. */
    private static String snapshot(WireFixture f) throws IOException {
        Path dir = f.repo.resolve(".hg/cache");
        if (!Files.isDirectory(dir)) {
            return "(none)";
        }
        Map<String, String> m = new TreeMap<>();
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                m.put(p.getFileName().toString(), Files.size(p) + "/" + Files.getLastModifiedTime(p).toMillis() + "/"
                        + Arrays.hashCode(Files.readAllBytes(p)));
            }
        }
        return m.toString();
    }

    /** 캐시와 무관한 정답: Query 의 공개 질의와 Served 로 직접 만든 branchmap 과 heads. */
    private static String[] oracle(WireFixture f) throws Exception {
        OpenRepo open = f.open();
        RepoState st = RepoState.of(open);
        Query q = Query.of(st, io.github.search5.hg4j.HgScope.VISIBLE);
        TreeMap<byte[], String> lines = new TreeMap<>(Arrays::compareUnsigned);
        for (Query.BranchEntry b : q.branches(true)) {
            StringBuilder sb = new StringBuilder(new String(io.github.search5.hg4j.internal.exchange.UrlQuote
                    .quote(b.name().getBytes(StandardCharsets.UTF_8)), StandardCharsets.ISO_8859_1));
            List<Query.HeadInfo> hi = q.headInfos(b.name(), true);
            for (int i = hi.size() - 1; i >= 0; i--) { // 오름차순
                sb.append(' ').append(Served.hex(hi.get(i).node()));
            }
            lines.put(b.name().getBytes(StandardCharsets.UTF_8), sb.toString());
        }
        Served s = new Served(open, n -> false);
        StringBuilder hs = new StringBuilder();
        for (int r : s.heads()) {
            hs.append(hs.length() == 0 ? "" : " ").append(Served.hex(s.cl.node(r)));
        }
        return new String[] {String.join("\n", lines.values()), hs + "\n"};
    }

    private static void assertAnswers(WireFixture f) throws Exception {
        String[] want = oracle(f);
        assertThat(f.text(f.http("branchmap"))).isEqualTo(want[0]);
        assertThat(f.text(f.http("heads"))).isEqualTo(want[1]);
        assertThat(f.text(f.http("batch", "cmds", "heads ;branchmap ")))
                .isEqualTo(escape(want[1]) + ";" + escape(want[0]));
    }

    private static String escape(String s) {
        return s.replace(":", ":c").replace(",", ":o").replace(";", ":s").replace("=", ":e");
    }

    @Test
    void aWriteLeavesACacheAndTheFirstRequestAfterARestartDoesNotCompute() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            grow(f.repo);
            assertThat(cacheFile(f)).exists();
            BranchmapMemo.clear(); // 서버를 막 시작한 것과 같다
            int computes = BranchmapMemo.computes();
            int disk = BranchmapMemo.diskHits();
            assertAnswers(f);
            assertThat(BranchmapMemo.computes()).as("캐시가 있으면 계산하지 않는다").isEqualTo(computes);
            assertThat(BranchmapMemo.diskHits()).isGreaterThan(disk);
        }
    }

    @Test
    void readsNeverWriteTheCacheDirectory() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            grow(f.repo);
            String withCache = snapshot(f);
            BranchmapMemo.clear();
            assertAnswers(f);
            assertThat(snapshot(f)).isEqualTo(withCache);
            // 캐시가 없어도 읽기는 만들지 않는다
            Files.delete(cacheFile(f));
            String without = snapshot(f);
            BranchmapMemo.clear();
            assertAnswers(f);
            assertThat(snapshot(f)).isEqualTo(without);
            assertThat(cacheFile(f)).doesNotExist();
        }
    }

    @Test
    void staleOrDamagedOrForeignCachesAreIgnoredWithTheSameAnswer() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            grow(f.repo);
            byte[] old = Files.readAllBytes(cacheFile(f));
            grow(f.repo); // 저장소가 바뀌었다: 옛 캐시는 열쇠가 맞지 않는다
            Files.write(cacheFile(f), old);
            check(f, "stale");
            Files.write(cacheFile(f), "garbage".getBytes(StandardCharsets.US_ASCII));
            check(f, "garbage");
            Files.write(cacheFile(f), new byte[0]);
            check(f, "empty");
            Files.write(cacheFile(f), Arrays.copyOf(old, old.length / 2));
            check(f, "truncated");
            byte[] flipped = old.clone();
            flipped[flipped.length / 2] ^= 0x20;
            Files.write(cacheFile(f), flipped);
            check(f, "flipped");
            byte[] big = new byte[(16 << 20) + 1];
            Arrays.fill(big, (byte) 'a');
            Files.write(cacheFile(f), big);
            check(f, "huge");
            Files.delete(cacheFile(f));
            // hg 가 쓴 캐시 파일은 읽지도 고치지도 않는다
            Path cache = f.repo.resolve(".hg/cache");
            Files.write(cache.resolve("branch2-served"), "0000000000000000000000000000000000000000 99\nffffffffffffffffffffffffffffffffffffffff o bogus\n".getBytes(StandardCharsets.US_ASCII));
            Files.write(cache.resolve("rbc-names-v2"), "bogus".getBytes(StandardCharsets.US_ASCII));
            check(f, "hg-written");
        }
    }

    private static void check(WireFixture f, String what) throws Exception {
        String before = snapshot(f);
        BranchmapMemo.clear();
        int computes = BranchmapMemo.computes();
        assertAnswers(f);
        assertThat(BranchmapMemo.computes()).as(what + ": 계산했다").isGreaterThan(computes);
        assertThat(snapshot(f)).as(what + ": 읽기가 캐시 폴더를 건드렸다").isEqualTo(before);
    }

    @Test
    void aWriteFailureNeverFailsTheCommandAndLaterReadsStillAnswer() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            grow(f.repo);
            Path cache = f.repo.resolve(".hg/cache");
            assumeTrue(Files.getFileStore(cache).supportsFileAttributeView("posix"));
            Files.setPosixFilePermissions(cache, PosixFilePermissions.fromString("r-xr-xr-x"));
            try {
                assumeTrue(!Files.isWritable(cache), "쓰기 금지가 걸리지 않는 환경(root)");
                byte[] before = Files.readAllBytes(cacheFile(f));
                grow(f.repo); // 캐시를 갱신하지 못해도 commit 은 성공한다
                assertThat(Files.readAllBytes(cacheFile(f))).isEqualTo(before); // 낡은 파일이 남는다
                BranchmapMemo.clear();
                assertAnswers(f); // 낡은 파일은 무시되고 읽기 전용 폴더에서도 답한다
            } finally {
                Files.setPosixFilePermissions(cache, PosixFilePermissions.fromString("rwxr-xr-x"));
            }
        }
    }

    @Test
    void aMissingCacheFolderIsCreatedByTheNextWrite() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            grow(f.repo);
            Files.delete(cacheFile(f));
            try (Stream<Path> s = Files.list(f.repo.resolve(".hg/cache"))) {
                for (Path p : (Iterable<Path>) s::iterator) {
                    Files.delete(p);
                }
            }
            Files.delete(f.repo.resolve(".hg/cache"));
            grow(f.repo);
            assertThat(cacheFile(f)).exists();
            assertThat(f.repo.resolve(".hg/cache/" + "hg4j-branchcache.tmp")).doesNotExist();
        }
    }

    @Test
    void twoConcurrentWritersLeaveACacheThatMatchesTheFinalState() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            grow(f.repo);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                CountDownLatch go = new CountDownLatch(1);
                List<Future<?>> fs = List.of(
                        pool.submit(() -> {
                            go.await();
                            for (int i = 0; i < 3; i++) {
                                growOnOwnBranch(f.repo, "ta" + i);
                            }
                            return null;
                        }),
                        pool.submit(() -> {
                            go.await();
                            for (int i = 0; i < 3; i++) {
                                growOnOwnBranch(f.repo, "tb" + i);
                            }
                            return null;
                        }));
                go.countDown();
                for (Future<?> x : fs) {
                    x.get();
                }
            } finally {
                pool.shutdownNow();
            }
            OpenRepo open = f.open();
            BranchCache.Key key = BranchCache.key(open.layout());
            assertThat(BranchCache.read(open.layout(), key)).as("마지막 상태의 열쇠와 맞는 파일").isNotNull();
            BranchmapMemo.clear();
            int computes = BranchmapMemo.computes();
            assertAnswers(f);
            assertThat(BranchmapMemo.computes()).isEqualTo(computes);
        }
    }

    private static void growOnOwnBranch(Path repo, String branch) throws Exception {
        int n;
        synchronized (BranchCacheServerTest.class) {
            n = ++seq;
        }
        for (int attempt = 0; ; attempt++) {
            try (Hg hg = Hg.open(repo)) {
                hg.commit().setParent(new io.github.search5.hg4j.write.ParentSpec.Node(hg.tip().call()))
                        .setUser(new io.github.search5.hg4j.HgUser("t <t@example.org>")).setMessage("c")
                        .setBranch(new io.github.search5.hg4j.BranchName(branch + "-" + n))
                        .addChange(new io.github.search5.hg4j.write.FileChange.Put("cc" + n,
                                io.github.search5.hg4j.FileContent.of(new byte[] {(byte) n}), null)).call();
                return;
            } catch (io.github.search5.hg4j.errors.HgException e) {
                if (attempt >= 20) {
                    throw e;
                }
            }
        }
    }

    @Test
    void pendingStateAndAbandonedJournalNeverUseTheCache() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            grow(f.repo);
            Files.writeString(f.repo.resolve(".hg/store/journal"), "");
            assertThat(BranchCache.key(f.open().layout())).isNull();
            Files.delete(f.repo.resolve(".hg/store/journal"));
            assertThat(BranchCache.key(f.open().layout())).isNotNull();
        }
    }

    @Test
    void everyInputThatDecidesVisibilityChangesTheKeyAndAStaleFileIsIgnored() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            grow(f.repo);
            String tip;
            try (Hg hg = Hg.open(f.repo)) {
                tip = hg.tip().call().toString();
            }
            Path hgDir = f.repo.resolve(".hg");
            byte[] first = BranchCache.key(f.open().layout()).joined();
            Map<String, Path> inputs = new TreeMap<>();
            inputs.put("phaseroots", hgDir.resolve("store/phaseroots"));
            inputs.put("localtags", hgDir.resolve("localtags"));
            inputs.put("bookmarks", hgDir.resolve("bookmarks"));
            inputs.put("obsstore", hgDir.resolve("store/obsstore"));
            for (Map.Entry<String, Path> e : inputs.entrySet()) {
                byte[] backup = Files.exists(e.getValue()) ? Files.readAllBytes(e.getValue()) : null;
                String content = e.getKey().equals("phaseroots") ? "2 " + tip + "\n"
                        : e.getKey().equals("obsstore") ? "x" : tip + " name\n";
                Files.write(e.getValue(), content.getBytes(StandardCharsets.US_ASCII));
                try {
                    assertThat(BranchCache.key(f.open().layout()).joined()).as(e.getKey()).isNotEqualTo(first);
                    BranchmapMemo.clear();
                    try {
                        assertAnswers(f); // 파일이 낡았으므로 계산하고 정답과 같다(obsstore 는 깨진 글이라 오류가 날 수 있다)
                    } catch (Exception | AssertionError broken) {
                        assertThat(e.getKey()).isEqualTo("obsstore");
                    }
                } finally {
                    if (backup == null) {
                        Files.deleteIfExists(e.getValue());
                    } else {
                        Files.write(e.getValue(), backup);
                    }
                }
            }
            // 작업 사본의 부모(dirstate 의 앞 40바이트)도 열쇠에 든다
            Path dirstate = hgDir.resolve("dirstate");
            byte[] backup = Files.exists(dirstate) ? Files.readAllBytes(dirstate) : null;
            byte[] ds = new byte[40];
            Arrays.fill(ds, (byte) 7);
            Files.write(dirstate, ds);
            try {
                assertThat(BranchCache.key(f.open().layout()).joined()).as("dirstate").isNotEqualTo(first);
            } finally {
                if (backup == null) {
                    Files.deleteIfExists(dirstate);
                } else {
                    Files.write(dirstate, backup);
                }
            }
            assertThat(BranchCache.key(f.open().layout()).joined()).isEqualTo(first);
        }
    }
}
