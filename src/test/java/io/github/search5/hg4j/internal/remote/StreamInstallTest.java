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
package io.github.search5.hg4j.internal.remote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.BundleReader;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.exchange.StreamClone;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.Transaction;
import io.github.search5.hg4j.internal.txn.TxnException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * 풀어 둔 stream 을 한 트랜잭션 안에서 저장소에 놓는 일(S08 R-88, R-89): 파일, fncache, 요구 사항 협상, 받은 뒤의 상태 확인(실제 hg
 * 의 verify), 중단하면 흔적 없음, rollback 으로 작업 전 상태, 비어 있지 않은 저장소 거절.
 */
class StreamInstallTest {
    private static RepoBundle repos;
    private Path work;
    private Watchdog wd;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(TestHg.available(), "hg 가 없다");
        synchronized (StreamInstallTest.class) {
            if (repos == null) {
                repos = Vectors.bundle("S08", "repos.tar.xz");
            }
        }
        work = SafeFiles.newTempDir("sinst-");
        wd = new Watchdog(0, 0, () -> false);
    }

    @AfterEach
    void tearDown() throws IOException {
        if (wd != null) {
            wd.close();
        }
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private Path copy(String name, String as) throws IOException {
        Path src = repos.master().resolve(name);
        Path dst = work.resolve(as);
        try (Stream<Path> s = Files.walk(src)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Path d = dst.resolve(src.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(d);
                } else {
                    Files.createDirectories(d.getParent());
                    Files.copy(p, d);
                }
            }
        }
        return dst;
    }

    /** 원본 저장소가 내보내는 STREAM2 를 받아 풀어 둔다. */
    private StreamStage stageOf(Path srcRepo, boolean phaseroots, String as) throws Exception {
        RepoLayout l = RepoLayout.open(srcRepo);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (StreamClone.Snapshot snap = StreamClone.snapshot(l, phaseroots, 10_000)) {
            Bundle2Writer w = Bundle2Writer.create(bytes, Bundle2Writer.Compression.NONE);
            snap.writeV2Part(w, phaseroots);
            w.finish();
            w.close();
        }
        try (BundleReader r = BundleReader.open(new ByteArrayInputStream(bytes.toByteArray()), ExchangeLimits.defaults())) {
            Part p = r.nextPart();
            return StreamStage.receiveV2(work.resolve(as), p.param("bytecount"), p.param("filecount"), p.param("requirements"),
                    p.payload(), wd);
        }
    }

    private static Map<String, String> tree(Path repo) throws Exception {
        Map<String, String> out = new TreeMap<>();
        Path hg = repo.resolve(".hg");
        try (Stream<Path> s = Files.walk(hg)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = hg.relativize(p).toString();
                if (rel.startsWith("cache") || rel.startsWith("wcache") || rel.contains("lock")) {
                    continue;
                }
                out.put(rel, Files.isDirectory(p) ? "dir" : HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(p))));
            }
        }
        return out;
    }

    private static List<String> lines(Path f) throws IOException {
        List<String> l = new ArrayList<>(Files.exists(f) ? Files.readAllLines(f, StandardCharsets.ISO_8859_1) : List.of());
        l.sort(null);
        return l;
    }

    private static String hg(Path repo, String... args) throws Exception {
        List<String> a = new ArrayList<>(List.of("-R", repo.toString()));
        a.addAll(List.of(args));
        TestHg.Out o = TestHg.run(repo.getParent(), a.toArray(new String[0]));
        assertThat(o.rc()).as(o.out()).isZero();
        return o.out();
    }

    private static List<byte[]> installAndCommit(Path dst, StreamStage st) throws Exception {
        RepoLayout layout = RepoLayout.open(dst);
        try (Transaction tx = Transaction.open(layout, "pull", List.of("http://x/"), 10_000)) {
            List<byte[]> nodes = StreamInstall.install(tx, st);
            tx.commit();
            return nodes;
        }
    }

    @Test
    void installPlacesTheFilesTheFncacheAndPassesVerify() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("empty", "dst");
        List<byte[]> nodes;
        try (StreamStage st = stageOf(src, false, "stage")) {
            nodes = installAndCommit(dst, st);
        }
        assertThat(hg(dst, "verify", "-q")).isEmpty();
        assertThat(hg(dst, "log", "-T", "{node}\n", "-r", "0:tip")).isEqualTo(hg(src, "log", "-T", "{node}\n", "-r", "0:tip"));
        assertThat(nodes).extracting(n -> HexFormat.of().formatHex(n)).containsExactly(hg(src, "log", "-T", "{node}\n", "-r", "0:tip").split("\n"));
        // 파일은 바이트까지 같다(delta 와 저장 배치 그대로)
        for (String f : List.of("00changelog.i", "00manifest.i")) {
            assertThat(Files.readAllBytes(dst.resolve(".hg/store/" + f))).isEqualTo(Files.readAllBytes(src.resolve(".hg/store/" + f)));
        }
        try (Stream<Path> s = Files.walk(src.resolve(".hg/store/data"))) {
            for (Path p : (Iterable<Path>) s.filter(Files::isRegularFile)::iterator) {
                Path rel = src.resolve(".hg/store").relativize(p);
                assertThat(Files.readAllBytes(dst.resolve(".hg/store").resolve(rel.toString()))).as(rel.toString()).isEqualTo(Files.readAllBytes(p));
            }
        }
        assertThat(lines(dst.resolve(".hg/store/fncache"))).isEqualTo(lines(src.resolve(".hg/store/fncache")));
        assertThat(Files.exists(dst.resolve(".hg/journal"))).isFalse();
        assertThat(Files.exists(dst.resolve(".hg/store/journal"))).isFalse();
    }

    @Test
    void requirementsAreNegotiatedInBothDirections() throws Exception {
        // 원본: generaldelta 와 sparserevlog 없음, 받는 쪽 기본: 있음
        Path old = work.resolve("old");
        assertThat(TestHg.run(work, "init", old.toString(), "--config", "format.usegeneraldelta=0", "--config", "format.sparse-revlog=0",
                "--config", "format.use-persistent-nodemap=false").rc()).isZero();
        Files.writeString(old.resolve("f"), "a\n");
        assertThat(TestHg.run(old, "-R", old.toString(), "ci", "-qAm", "a", "-d", "0 0").rc()).isZero();
        Files.writeString(old.resolve("f"), "a\nb\n");
        assertThat(TestHg.run(old, "-R", old.toString(), "ci", "-qm", "b", "-d", "1 0").rc()).isZero();
        Path dst = copy("empty", "dst");
        assertThat(lines(dst.resolve(".hg/store/requires"))).contains("generaldelta", "sparserevlog");
        try (StreamStage st = stageOf(old, false, "stage")) {
            installAndCommit(dst, st);
        }
        assertThat(lines(dst.resolve(".hg/store/requires"))).doesNotContain("generaldelta", "sparserevlog").contains("revlogv1", "store",
                "fncache", "dotencode");
        assertThat(hg(dst, "verify", "-q")).isEmpty();
        // 반대: 받는 쪽이 옛 형식이고 원본이 generaldelta
        Path src = copy("src", "src");
        Path dst2 = work.resolve("dst2");
        assertThat(TestHg.run(work, "init", dst2.toString(), "--config", "format.usegeneraldelta=0", "--config", "format.sparse-revlog=0",
                "--config", "format.use-share-safe=0", "--config", "format.use-persistent-nodemap=false").rc()).isZero();
        assertThat(lines(dst2.resolve(".hg/requires"))).doesNotContain("generaldelta");
        try (StreamStage st = stageOf(src, false, "stage2")) {
            installAndCommit(dst2, st);
        }
        assertThat(lines(dst2.resolve(".hg/requires"))).contains("generaldelta", "sparserevlog", "revlogv1", "store", "fncache", "dotencode");
        assertThat(hg(dst2, "verify", "-q")).isEmpty();
    }

    @Test
    void phaserootsOfANonPublishingRemoteAreInstalled() throws Exception {
        Path src = copy("pubsec", "src");
        assumeTrue(Files.exists(src.resolve(".hg/store/phaseroots")), "phaseroots 가 없는 저장소");
        Path dst = copy("empty", "dst");
        try (StreamStage st = stageOf(src, true, "stage")) {
            installAndCommit(dst, st);
        }
        assertThat(Files.readAllBytes(dst.resolve(".hg/store/phaseroots"))).isEqualTo(Files.readAllBytes(src.resolve(".hg/store/phaseroots")));
        assertThat(hg(dst, "log", "-T", "{node|short} {phase}\n", "-r", "0:tip")).isEqualTo(hg(src, "log", "-T", "{node|short} {phase}\n", "-r", "0:tip"));
    }

    @Test
    void abortLeavesNoTraceAndRestoresTheRequirementsInMemory() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("empty", "dst");
        Map<String, String> before = tree(dst);
        RepoLayout layout = RepoLayout.open(dst);
        List<String> reqsBefore = new ArrayList<>(layout.requirements());
        try (StreamStage st = stageOf(src, false, "stage"); Transaction tx = Transaction.open(layout, "pull", List.of("x"), 10_000)) {
            StreamInstall.install(tx, st);
            assertThat(layout.has("generaldelta")).isTrue();
            tx.abort();
        }
        assertThat(tree(dst)).isEqualTo(before);
        assertThat(new ArrayList<>(layout.requirements())).isEqualTo(reqsBefore);
    }

    @Test
    void abortAfterRequirementChangeRestoresTheRequirementsFile() throws Exception {
        Path old = work.resolve("old");
        assertThat(TestHg.run(work, "init", old.toString(), "--config", "format.usegeneraldelta=0", "--config", "format.sparse-revlog=0",
                "--config", "format.use-persistent-nodemap=false").rc()).isZero();
        Files.writeString(old.resolve("f"), "a\n");
        assertThat(TestHg.run(old, "-R", old.toString(), "ci", "-qAm", "a", "-d", "0 0").rc()).isZero();
        Path dst = copy("empty", "dst");
        Map<String, String> before = tree(dst);
        RepoLayout layout = RepoLayout.open(dst);
        try (StreamStage st = stageOf(old, false, "stage"); Transaction tx = Transaction.open(layout, "pull", List.of("x"), 10_000)) {
            StreamInstall.install(tx, st);
            assertThat(layout.has("generaldelta")).isFalse();
            tx.abort();
        }
        assertThat(layout.has("generaldelta")).isTrue();
        assertThat(tree(dst)).isEqualTo(before);
    }

    @Test
    void rollbackAfterCommitReturnsToTheEmptyRepository() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("empty", "dst");
        Map<String, String> beforeReq = new TreeMap<>();
        beforeReq.put("store", String.join(",", lines(dst.resolve(".hg/store/requires"))));
        try (StreamStage st = stageOf(src, false, "stage")) {
            installAndCommit(dst, st);
        }
        TestHg.Out r = TestHg.run(work, "-R", dst.toString(), "--config", "ui.rollback=1", "rollback", "-f");
        assertThat(r.rc()).as(r.out()).isZero();
        assertThat(hg(dst, "log", "-T", "{node}\n")).isEmpty();
        assertThat(hg(dst, "verify", "-q")).isEmpty();
        assertThat(String.join(",", lines(dst.resolve(".hg/store/requires")))).isEqualTo(beforeReq.get("store"));
        try (Stream<Path> s = Files.walk(dst.resolve(".hg/store/data"))) {
            assertThat(s.filter(Files::isRegularFile).count()).isZero();
        } catch (java.nio.file.NoSuchFileException ok) {
            // 폴더째 없어도 된다
        }
    }

    @Test
    void aRepositoryThatIsNoLongerEmptyIsRejectedUnderTheLockAndStaysUnchanged() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("part", "dst");
        Map<String, String> before = tree(dst);
        RepoLayout layout = RepoLayout.open(dst);
        try (StreamStage st = stageOf(src, false, "stage"); Transaction tx = Transaction.open(layout, "pull", List.of("x"), 10_000)) {
            assertThatThrownBy(() -> StreamInstall.install(tx, st)).isInstanceOfSatisfying(TxnException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONCURRENT));
        }
        assertThat(tree(dst)).isEqualTo(before);
    }

    @Test
    void anEmptyStreamInstallsNothing() throws Exception {
        Path dst = copy("empty", "dst");
        Path emptySrc = copy("empty", "emptysrc");
        Map<String, String> before = tree(dst);
        try (StreamStage st = stageOf(emptySrc, false, "stage")) {
            assertThat(installAndCommit(dst, st)).isEmpty();
        }
        assertThat(hg(dst, "verify", "-q")).isEmpty();
        assertThat(hg(dst, "log", "-T", "{node}\n")).isEmpty();
        assertThat(before).isNotEmpty();
    }

    /**
     * 파일 시스템이 두 항목 이름을 한 파일로 만들면 덮어쓰지 않고 거절하며 저장소는 그대로다. 대소문자를 구분하지 않는 파일
     * 시스템은 이 환경에 없어 두 폴더가 같은 곳을 가리키는 symlink 로 흉내 낸다(store 부호화가 없는 배치에서만 이름이 겹칠 수 있다).
     */
    @Test
    void twoEntriesThatTheFileSystemFoldsIntoOneFileAreRefused() throws Exception {
        Path src = work.resolve("plain");
        assertThat(TestHg.run(work, "init", src.toString(), "--config", "format.usestore=false", "--config",
                "format.use-persistent-nodemap=false", "--config", "format.use-share-safe=false").rc()).isZero();
        Files.createDirectories(src.resolve("d1"));
        Files.createDirectories(src.resolve("d2"));
        Files.writeString(src.resolve("d1/f"), "one\n");
        Files.writeString(src.resolve("d2/f"), "two\n");
        assertThat(TestHg.run(src, "ci", "-qAm", "a", "-d", "0 0").rc()).isZero();
        Path dst = work.resolve("pdst");
        assertThat(TestHg.run(work, "init", dst.toString(), "--config", "format.usestore=false", "--config",
                "format.use-persistent-nodemap=false", "--config", "format.use-share-safe=false").rc()).isZero();
        Files.createDirectories(dst.resolve(".hg/data/d1"));
        Files.createSymbolicLink(dst.resolve(".hg/data/d2"), Path.of("d1"));
        Map<String, String> before = tree(dst);
        try (StreamStage st = stageOf(src, false, "stage-fold")) {
            assertThatThrownBy(() -> installAndCommit(dst, st)).hasMessageContaining("cannot keep two files");
        }
        assertThat(tree(dst)).isEqualTo(before);
    }

    /** 부호화한 store 이름은 대소문자만 다른 저장소 경로도 대소문자를 접어 견줘서 서로 다르다. */
    @Test
    void encodedStoreNamesStayDistinctWhenCaseIsFolded() throws Exception {
        RepoLayout l = RepoLayout.open(copy("empty", "enc"));
        String longName = "x".repeat(130);
        java.util.Set<String> folded = new java.util.HashSet<>();
        List<String> names = List.of("a", "A", "_a", "d/a", "D/a", "d/A", "aux", "AUX", "Aux", "a~41", "a~", "\u00c9", "\u00e9",
                longName + "/a", longName + "/A", longName.toUpperCase(java.util.Locale.ROOT) + "/a");
        for (String n : names) {
            String enc = new String(io.github.search5.hg4j.internal.store.StorePathEncoder.encode(
                    n.getBytes(StandardCharsets.ISO_8859_1), ".i", l.storeLayout()), StandardCharsets.ISO_8859_1);
            assertThat(folded.add(enc.toLowerCase(java.util.Locale.ROOT))).as(n + " -> " + enc).isTrue();
        }
    }
}
