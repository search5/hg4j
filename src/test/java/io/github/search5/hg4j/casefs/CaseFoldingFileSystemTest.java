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
package io.github.search5.hg4j.casefs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.query.ArchiveFormat;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.common.FilePatterns;
import io.github.search5.hg4j.internal.common.HgInputException;
import io.github.search5.hg4j.internal.txn.RepoLock;
import io.github.search5.hg4j.model.CommitResult;
import io.github.search5.hg4j.repo.RepositoryFormat;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 대소문자와 유니코드 정규화를 무시하는 파일 시스템에서의 동작(S01 store 없는 배치, S16 P-6, M-4, S02 잠금). 그런 파일 시스템이 아니면
 * 건너뛴다({@code scripts/casefold/run.sh} 로 돌린다).
 */
class CaseFoldingFileSystemTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final String NFC = "café";
    private static final String NFD = "café";

    private Path work;

    @BeforeEach
    void setUp() throws IOException {
        work = SafeFiles.newTempDir("casefs");
        Files.writeString(work.resolve("Probe"), "x");
        assumeTrue(Files.exists(work.resolve("probe")), "대소문자를 구별하는 파일 시스템");
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(work);
    }

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .addressPolicy(io.github.search5.hg4j.transport.AddressPolicy.builder().allowLocalSources(true).build()).build());
    }

    private Hg flat(String name) throws Exception {
        return Hg.init().setDirectory(work.resolve(name)).setOptions(options())
                .setFormat(RepositoryFormat.builder().useStore(false).useFncache(false).dotencode(false).shareSafe(false).build())
                .call();
    }

    private Hg stored(String name) throws Exception {
        return Hg.init().setDirectory(work.resolve(name)).setOptions(options()).call();
    }

    private static FileChange put(String path, String text) {
        return new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null);
    }

    private static CommitResult commit(Hg hg, ParentSpec parent, FileChange... changes) throws Exception {
        var c = hg.commit().setParent(parent).setUser(USER).setMessage("m").setDate(WHEN);
        for (FileChange change : changes) {
            c.addChange(change);
        }
        return c.call();
    }

    private static ParentSpec on(CommitResult r) {
        return new ParentSpec.Node(r.node());
    }

    private static void rejectedAsUnsupported(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(HgException.class,
                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.UNSUPPORTED_OPTION));
    }

    private static void sound(Hg hg, int changesets) throws Exception {
        var report = hg.verify().call();
        assertThat(report.ok()).as(report.toString()).isTrue();
        assertThat(report.changesets()).isEqualTo(changesets);
        assertThat(hg.health().call().interrupted()).isFalse();
    }

    @Test
    void store_없는_배치는_대소문자만_다른_파일을_뒤_커밋에서_거절한다() throws Exception {
        try (Hg hg = flat("r")) {
            CommitResult first = commit(hg, new ParentSpec.Root(), put("a", "lower\n"));
            rejectedAsUnsupported(() -> commit(hg, on(first), put("A", "upper\n")));
            sound(hg, 1);
            commit(hg, on(first), put("a", "lower2\n"));
            sound(hg, 2);
        }
    }

    @Test
    void store_없는_배치는_한_커밋_안의_겹침과_정규화_겹침을_거절한다() throws Exception {
        try (Hg hg = flat("r")) {
            rejectedAsUnsupported(() -> commit(hg, new ParentSpec.Root(), put("b", "1\n"), put("B", "2\n")));
            CommitResult first = commit(hg, new ParentSpec.Root(), put(NFC, "nfc\n"));
            rejectedAsUnsupported(() -> commit(hg, on(first), put(NFD, "nfd\n")));
            sound(hg, 1);
        }
    }

    @Test
    void store_없는_배치는_폴더_이름만_다르고_파일이_다르면_받고_같으면_거절한다() throws Exception {
        try (Hg hg = flat("r")) {
            CommitResult first = commit(hg, new ParentSpec.Root(), put("D/g", "g\n"));
            CommitResult second = commit(hg, on(first), put("d/f", "f\n"));
            CommitResult third = commit(hg, on(second), put("d/f", "f2\n"), put("D/g", "g2\n"));
            rejectedAsUnsupported(() -> commit(hg, on(third), put("D/f", "other\n")));
            rejectedAsUnsupported(() -> commit(hg, on(third), put("x/y", "1\n"), put("X/y", "2\n")));
            sound(hg, 3);
        }
    }

    @Test
    void store_없는_배치는_파일_시스템만_같다고_보는_폴더_이름의_겹침도_거절한다() throws Exception {
        // ß(U+00DF) 와 ẞ(U+1E9E) 는 이 파일 시스템에서 한 이름이다
        try (Hg hg = flat("r")) {
            CommitResult first = commit(hg, new ParentSpec.Root(), put("\u00df/f", "small\n"));
            rejectedAsUnsupported(() -> commit(hg, on(first), put("\u1e9e/f", "capital\n")));
            rejectedAsUnsupported(() -> commit(hg, on(first), put("x/\u00df/g", "1\n"), put("x/\u1e9e/g", "2\n")));
            sound(hg, 1);
            commit(hg, on(first), put("\u00df/f", "small2\n"));
            sound(hg, 2);
        }
    }

    @Test
    void store_없는_저장소로_pull_할_때도_겹침을_거절한다() throws Exception {
        try (Hg source = stored("src"); Hg target = flat("dst")) {
            CommitResult first = commit(source, new ParentSpec.Root(), put("a", "lower\n"));
            commit(source, on(first), put("A", "upper\n"));
            rejectedAsUnsupported(() -> target.pull().setSource(work.resolve("src").toString()).call());
            sound(target, 0);
        }
    }

    @Test
    void 부호화한_store_는_겹치는_이름과_대소문자만_바꾸는_이름_변경과_병합을_온전히_담는다() throws Exception {
        try (Hg hg = stored("r")) {
            CommitResult base = commit(hg, new ParentSpec.Root(), put("a", "1\n2\n3\n4\n5\n"), put(NFC, "nfc\n"));
            CommitResult renamed = commit(hg, on(base), new FileChange.Rename("a", "A", null, null), put(NFD, "nfd\n"));
            CommitResult modified = commit(hg, on(base), put("a", "1\n2\n3\n4\nfive\n"));
            hg.merge().setP1(renamed.node()).setP2(modified.node()).setUser(USER).setMessage("merge").setDate(WHEN).call();
            sound(hg, 4);
        }
        if (TestHg.available()) {
            Path dir = work.resolve("r");
            TestHg.Out v = TestHg.run(dir, "verify");
            assertThat(v.rc()).as(v.out()).isZero();
            assertThat(TestHg.run(dir, "cat", "-r", "tip", "path:A").out()).isEqualTo("1\n2\n3\n4\nfive\n");
            assertThat(TestHg.run(dir, "manifest", "-r", "tip").out()).doesNotContain("a\n").contains("A\n");
        }
    }

    @Test
    void 이_파일_시스템에서_dot_hg_가_되는_이름은_커밋하지_않는다() throws Exception {
        // 서버 파일 시스템에서 ".hg" 와 같은 항목이 되는 철자는 저장 단계에서 거절한다(S16 P-1c)
        try (Hg hg = stored("r")) {
            assertThatThrownBy(() -> commit(hg, new ParentSpec.Root(), put(".h\u00adg/hgrc", "[hooks]\n")))
                    .isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.PATH));
        }
    }

    @Test
    void files_보관은_한_파일이_되는_두_구성원을_거절하고_만든_것을_지운다() throws Exception {
        try (Hg hg = stored("r")) {
            CommitResult both = commit(hg, new ParentSpec.Root(), put("a", "lower\n"), put("A", "upper\n"));
            Path out = work.resolve("out");
            assertThatThrownBy(() -> hg.archive().setRevision(both.node()).setFormat(ArchiveFormat.FILES).setDestination(out).call())
                    .isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.PATH));
            assertThat(out).doesNotExist();
        }
    }

    @Test
    void 모양_파일은_파일_시스템이_dot_hg_로_만드는_철자로도_읽지_않는다() throws Exception {
        Path root = work.resolve("root");
        Files.createDirectories(root.resolve(".hg"));
        Files.writeString(root.resolve(".hg/hgrc"), "secret\n");
        Files.createDirectories(root.resolve("sub/.hg"));
        Files.writeString(root.resolve("sub/.hg/hgrc"), "secret\n");
        for (String name : List.of(".HG/hgrc", ".h­g/hgrc", ".hg⁠/hgrc", "sub/.h͏g/hgrc")) {
            assertThatThrownBy(() -> FilePatterns.includeExclude(root, List.of("listfile:" + name), List.of(), null))
                    .as(name).isInstanceOf(HgInputException.class).hasMessageContaining("unable to read pattern file");
        }
    }

    @Test
    @SuppressWarnings("try") // 잠금은 쥐고 있는 것이 목적이다
    void 같은_잠금을_다른_철자로_다시_얻으면_재진입이다() throws Exception {
        Path dir = work.resolve("Repo");
        Files.createDirectories(dir);
        try (RepoLock outer = RepoLock.acquire(dir.resolve("lock"), 0);
                RepoLock inner = RepoLock.acquire(work.resolve("repo").resolve("lock"), 0)) {
            assertThat(Files.isSymbolicLink(dir.resolve("lock"))).isTrue();
        }
        assertThat(Files.exists(dir.resolve("lock"), java.nio.file.LinkOption.NOFOLLOW_LINKS)).isFalse();
    }

    /** 557번 10100, 10101: 거절 뒤의 store 없는 저장소는 이 파일 시스템 위의 실제 hg 도 온전하다고 본다. */
    @Test
    void 거절_뒤의_store_없는_저장소를_hg_가_검증한다() throws Exception {
        assumeTrue(TestHg.available());
        try (Hg hg = flat("r")) {
            CommitResult first = commit(hg, new ParentSpec.Root(), put("a", "lower\n"), put("D/g", "g\n"));
            rejectedAsUnsupported(() -> commit(hg, on(first), put("A", "upper\n")));
            rejectedAsUnsupported(() -> commit(hg, on(first), put("d/g", "other\n")));
            commit(hg, on(first), put("d/f", "f\n"));
        }
        TestHg.Out v = TestHg.run(work.resolve("r"), "verify");
        assertThat(v.rc()).as(v.out()).isZero();
    }

    /** 557번 10101: CJK 호환 한자(U+2F800~)와 그 분해 글자. 파일 시스템이 한 이름으로 보는 쌍은 거절하고 아니면 둘 다 온전하다. */
    @Test
    void 호환_한자_쌍은_파일_시스템이_같다고_보면_거절한다() throws Exception {
        int same = 0;
        int different = 0;
        for (int cp = 0x2F800; cp <= 0x2FA1D; cp += 7) {
            String x = Character.toString(cp);
            String y = java.text.Normalizer.normalize(x, java.text.Normalizer.Form.NFD);
            Path probe = Files.createDirectories(work.resolve("p" + cp));
            Files.writeString(probe.resolve(x), "x");
            boolean folds = Files.exists(probe.resolve(y));
            try (Hg hg = flat("r" + cp)) {
                if (folds) {
                    same++;
                    rejectedAsUnsupported(() -> commit(hg, new ParentSpec.Root(), put(x, "1\n"), put(y, "2\n")));
                    CommitResult first = commit(hg, new ParentSpec.Root(), put(x + "d/f", "1\n"));
                    rejectedAsUnsupported(() -> commit(hg, on(first), put(y + "d/f", "2\n")));
                    sound(hg, 1);
                } else {
                    different++;
                    commit(hg, new ParentSpec.Root(), put(x, "1\n"), put(y, "2\n"));
                    sound(hg, 1);
                }
            }
        }
        System.out.println("CJK 호환 한자: 같은 이름 " + same + " 다른 이름 " + different);
    }

    /** 557번 10103: 폴더 철자가 다른 파일에 쓸 때의 이력 경로 확인 시간(이력의 파일 2만 개). */
    @Test
    @org.junit.jupiter.api.Tag("measure")
    void 폴더_철자가_다른_쓰기의_시간() throws Exception {
        try (Hg hg = flat("r")) {
            FileChange[] many = new FileChange[20_000];
            for (int i = 0; i < many.length; i++) {
                many[i] = put("D/f" + i, "x\n");
            }
            CommitResult first = commit(hg, new ParentSpec.Root(), many);
            long t0 = System.nanoTime();
            CommitResult second = commit(hg, on(first), put("D/same", "x\n"));
            long t1 = System.nanoTime();
            commit(hg, on(second), put("d/other", "x\n"));
            long t2 = System.nanoTime();
            System.out.println("FOLD 같은 철자 " + (t1 - t0) / 1_000_000 + " ms, 다른 철자 " + (t2 - t1) / 1_000_000 + " ms");
        }
    }
}
