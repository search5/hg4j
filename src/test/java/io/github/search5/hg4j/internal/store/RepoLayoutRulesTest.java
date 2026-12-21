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
package io.github.search5.hg4j.internal.store;

import io.github.search5.hg4j.internal.error.RepoFormatException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.TestRepos;
import io.github.search5.hg4j.internal.revlog.Revlog;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.Hex;
import vectors.SafeFiles;

/** S01 1절, 15절 규칙 가운데 정답이 없는 구현 시험 항목(F-3, F-4, F-6, F-7, F-9a, F-86, F-88, F-89, F-1b). */
class RepoLayoutRulesTest {
    private Path dir;

    @BeforeEach
    void setUp() throws IOException {
        dir = TestRepos.s01Repos2();
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(dir);
    }

    private static RepoFormatException rejects(Path repo) {
        return assertThrows(RepoFormatException.class, () -> RepoLayout.open(repo));
    }

    private void setRequires(String repo, String main, String store) throws IOException {
        Path hg = dir.resolve(repo).resolve(".hg");
        Files.writeString(hg.resolve("requires"), main);
        if (store != null) {
            Files.writeString(hg.resolve("store/requires"), store);
        }
    }

    @Test
    void F6_보류와_옛_이름_12개를_모두_거절하고_이름을_바이트_순으로_적는다() throws Exception {
        String[] names = {"parentdelta", "manifestv2", "exp-dirstate-v2", "exp-persistent-nodemap", "exp-sparserevlog",
            "revlog-compression-zlib", "revlog-compression-none", "internal-phase", "changelog-v2", "exp-delta-info-revlog",
            "exp-sqlite-001", "exp-remotefilelog-repo-req-1"};
        for (String n : names) {
            setRequires("chain-a-S", "share-safe\n", "dotencode\nfncache\nstore\nrevlogv1\n" + n + "\n");
            RepoFormatException e = rejects(dir.resolve("chain-a-S"));
            assertThat(e.kind()).as(n).isEqualTo(HgErrorKind.UNSUPPORTED_REQUIREMENT);
            assertThat(e.getMessage()).isEqualTo("repository requires features unknown to this Mercurial: " + n);
        }
        setRequires("chain-a-S", "share-safe\nzz\n", "store\nB-name\na-name\nrevlogv1\n");
        assertThat(rejects(dir.resolve("chain-a-S")).getMessage()).endsWith(": B-name a-name zz");
    }

    @Test
    void F3_줄_끝_변형과_빈_requires() throws Exception {
        Path hg = dir.resolve("chain-a-S/.hg");
        Files.writeString(hg.resolve("requires"), "revlogv1\r\nstore\r\nfncache");
        assertThat(RepoLayout.open(dir.resolve("chain-a-S")).requirements()).containsExactly("fncache", "revlogv1", "store");
        Files.writeString(hg.resolve("requires"), "");
        RepoLayout empty = RepoLayout.open(dir.resolve("chain-a-S"));
        assertThat(empty.requirements()).isEmpty();
        assertThat(empty.storeDir()).isEqualTo(hg); // store 요구가 없으면 .hg 바로 아래(F-65)
        for (String bad : new String[] {"\n", "store\n\nfncache\n", " store\n", "-store\n", "store\n\n"}) {
            Files.writeString(hg.resolve("requires"), bad);
            RepoFormatException e = rejects(dir.resolve("chain-a-S"));
            assertThat(e.kind()).isEqualTo(HgErrorKind.CORRUPT);
            assertThat(e.getMessage()).isEqualTo(".hg/requires file is corrupt");
        }
        // 줄 끝의 공백은 이름의 일부(F-3)
        Files.writeString(hg.resolve("requires"), "store \n");
        assertThat(rejects(dir.resolve("chain-a-S")).getMessage()).endsWith(": store ");
    }

    @Test
    void F4_share_safe_가_없으면_store_requires_는_있어도_읽지_않고_있으면_합친다() throws Exception {
        Path hg = dir.resolve("chain-a-S/.hg");
        Files.writeString(hg.resolve("requires"), "revlogv1\nstore\nfncache\ndotencode\n");
        Files.writeString(hg.resolve("store/requires"), "garbage-unknown\n");
        assertThat(RepoLayout.open(dir.resolve("chain-a-S")).requirements()).doesNotContain("garbage-unknown");
        Files.writeString(hg.resolve("requires"), "share-safe\nstore\ndirstate-v2\n");
        Files.writeString(hg.resolve("store/requires"), "revlogv1\nfncache\n");
        assertThat(RepoLayout.open(dir.resolve("chain-a-S")).requirements())
                .containsExactly("dirstate-v2", "fncache", "revlogv1", "share-safe", "store");
        Files.delete(hg.resolve("store/requires"));
        RepoFormatException e = rejects(dir.resolve("chain-a-S"));
        assertThat(e.kind()).isEqualTo(HgErrorKind.CORRUPT);
    }

    @Test
    void F7_requires_가_없을_때() throws Exception {
        Path hg = dir.resolve("chain-a-S/.hg");
        Files.delete(hg.resolve("requires"));
        // 00changelog.i 가 있으면(내용은 보지 않는다) 판 0 의 빈 요구로 연다
        assertThat(Files.exists(hg.resolve("00changelog.i"))).isTrue();
        RepoLayout l = RepoLayout.open(dir.resolve("chain-a-S"));
        assertThat(l.requirements()).isEmpty();
        assertThat(l.storeDir()).isEqualTo(hg);
        // 둘 다 없으면 거절(반쯤 만들어진 .hg)
        Files.delete(hg.resolve("00changelog.i"));
        RepoFormatException e = rejects(dir.resolve("chain-a-S"));
        assertThat(e.kind()).isEqualTo(HgErrorKind.NOT_A_REPOSITORY);
        // .hg 가 없거나 파일
        assertThat(rejects(dir.resolve("없는-저장소")).kind()).isEqualTo(HgErrorKind.NOT_A_REPOSITORY);
        Files.writeString(dir.resolve("file-not-dir"), "x");
        assertThat(rejects(dir.resolve("file-not-dir")).kind()).isEqualTo(HgErrorKind.NOT_A_REPOSITORY);
        // 빈 .hg
        Files.createDirectories(dir.resolve("empty/.hg"));
        assertThat(rejects(dir.resolve("empty")).kind()).isEqualTo(HgErrorKind.NOT_A_REPOSITORY);
        // 길이 0 인 .hg/00changelog.i 만 있으면 판 0 의 빈 저장소로 열린다
        Files.write(dir.resolve("empty/.hg/00changelog.i"), new byte[0]);
        assertThat(RepoLayout.open(dir.resolve("empty")).requirements()).isEmpty();
    }

    @Test
    void F85_F86_sharedpath_해석() throws Exception {
        // relshared 는 자기 .hg 기준(정답 저장소 share-rel-S 는 ../../share-src-S/.hg)
        RepoLayout rel = RepoLayout.open(dir.resolve("share-rel-S"));
        assertThat(rel.storeDir().normalize()).isEqualTo(dir.resolve("share-src-S/.hg/store"));
        assertThat(rel.hgDir()).isEqualTo(dir.resolve("share-rel-S/.hg"));
        // 끝 줄바꿈 하나는 받는다
        Path sp = dir.resolve("share-abs-S/.hg/sharedpath");
        Files.writeString(sp, Files.readString(sp) + "\n");
        assertThat(RepoLayout.open(dir.resolve("share-abs-S")).storeDir()).isEqualTo(dir.resolve("share-src-S/.hg/store"));
        // shared 만 있고 상대 경로면 오류(서버 결정 D-S1)
        Files.writeString(sp, "../../share-src-S/.hg");
        RepoFormatException e = rejects(dir.resolve("share-abs-S"));
        assertThat(e.getMessage()).doesNotContain(dir.toString());
        // 폴더가 아닌 곳
        Files.writeString(sp, dir.resolve("share-src-S/.hg/requires").toString());
        e = rejects(dir.resolve("share-abs-S"));
        assertThat(e.getMessage()).isEqualTo(".hg/sharedpath points to nonexistent directory");
        assertThat(e.getMessage()).doesNotContain(dir.toString());
        // sharedpath 가 없음
        Files.delete(sp);
        rejects(dir.resolve("share-abs-S"));
        // shared 와 relshared 둘 다 있고 절대 경로(F-87)
        Files.writeString(sp, dir.resolve("share-src-S/.hg").toString());
        setRequires("share-abs-S", "relshared\nshared\nshare-safe\n", null);
        assertThat(RepoLayout.open(dir.resolve("share-abs-S")).isShared()).isTrue();
    }

    @Test
    void F88_share_의_share_는_원본을_직접_가리키고_한_번만_따른다() throws Exception {
        // 정답 share-of-share-S 는 처음 원본을 직접 가리킨다
        assertThat(RepoLayout.open(dir.resolve("share-of-share-S")).storeDir())
                .isEqualTo(dir.resolve("share-src-S/.hg/store"));
        // clone 한 저장소의 share 는 그 clone 을 가리킨다
        assertThat(RepoLayout.open(dir.resolve("share-of-clone-S")).storeDir())
                .isEqualTo(dir.resolve("clone-of-share-S/.hg/store"));
        // share 가 다시 share 를 가리키면(sharedpath 를 중간 share 로 고침) 오류
        Files.writeString(dir.resolve("share-of-share-S/.hg/sharedpath"), dir.resolve("share-abs-S/.hg").toString());
        rejects(dir.resolve("share-of-share-S"));
    }

    @Test
    void F89_share_safe_불일치_두_오류() throws Exception {
        // 원본은 share-safe 인데 share 는 아님
        setRequires("share-abs-S", "shared\n" + "dotencode\nfncache\ngeneraldelta\nrevlogv1\nsparserevlog\nstore\n", null);
        RepoFormatException e = rejects(dir.resolve("share-abs-S"));
        assertThat(e.kind()).isEqualTo(HgErrorKind.UNSUPPORTED_REQUIREMENT);
        assertThat(e.getMessage()).isEqualTo(
                "version mismatch: source uses share-safe functionality while the current share does not");
        // 반대: share 는 share-safe 인데 원본은 아님
        tearDown();
        setUp();
        Path srcReq = dir.resolve("share-src-S/.hg/requires");
        Files.writeString(srcReq, "dotencode\nfncache\ngeneraldelta\nrevlogv1\nsparserevlog\nstore\n");
        e = rejects(dir.resolve("share-abs-S"));
        assertThat(e.getMessage()).isEqualTo("share source does not support share-safe requirement");
        // 둘 다 share-safe 가 아니면 share 의 requires 가 전부를 갖는다
        setRequires("share-abs-S", "shared\ndotencode\nfncache\ngeneraldelta\nrevlogv1\nsparserevlog\nstore\n", null);
        assertThat(RepoLayout.open(dir.resolve("share-abs-S")).requirements()).contains("shared", "store", "fncache");
    }

    @Test
    void F85_원본의_모르는_요구는_거절한다() throws Exception {
        Files.writeString(dir.resolve("share-src-S/.hg/store/requires"), "revlogv1\nstore\nfncache\nzzz-new\n");
        RepoFormatException e = rejects(dir.resolve("share-abs-S"));
        assertThat(e.kind()).isEqualTo(HgErrorKind.UNSUPPORTED_REQUIREMENT);
        assertThat(e.getMessage()).endsWith(": zzz-new");
    }

    private static Map<String, String> snapshot(Path root) throws Exception {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    out.put(root.relativize(p).toString(),
                            Hex.encode(MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(p))));
                } else if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    out.put(root.relativize(p) + "/", "dir");
                }
            }
        }
        return out;
    }

    @Test
    void F9a_열고_읽는_것만으로_저장소의_어떤_파일도_바뀌지_않는다() throws Exception {
        // 형식 올리기 설정이 켜져 있어도 requires 를 바꾸지 않는다
        Path hg = dir.resolve("chain-a-S/.hg");
        Files.writeString(hg.resolve("requires"), "dotencode\nfncache\ngeneraldelta\nrevlogv1\nsparserevlog\nstore\n");
        Files.writeString(hg.resolve("hgrc"), "[format]\nuse-share-safe.automatic-upgrade-of-mismatching-repositories = true\n"
                + "use-dirstate-v2.automatic-upgrade-of-mismatching-repositories = true\n"
                + "use-dirstate-tracked-hint.automatic-upgrade-of-mismatching-repositories = true\n");
        Map<String, String> before = snapshot(dir);
        try (Stream<Path> s = Files.list(dir)) {
            for (Path repo : (Iterable<Path>) s::iterator) {
                if (!Files.isDirectory(repo.resolve(".hg"))) {
                    continue;
                }
                RepoLayout l = RepoLayout.open(repo);
                Revlog cl = Revlog.open(l.storeDir().resolve("00changelog.i"), l.storeDir().resolve("00changelog.d"));
                for (int r = 0; r < cl.count(); r++) {
                    cl.rawText(r);
                }
            }
        }
        assertThat(snapshot(dir)).isEqualTo(before);
    }

    @Test
    void F1b_닫은_저장소를_다른_이름의_폴더로_옮겨도_같은_이력으로_열린다() throws Exception {
        Path src = dir.resolve("chain-a-S");
        Path moved = dir.resolve("moved/new-name");
        Files.createDirectories(moved.getParent());
        Files.move(src, moved);
        RepoLayout l = RepoLayout.open(moved);
        Revlog cl = Revlog.open(l.storeDir().resolve("00changelog.i"), l.storeDir().resolve("00changelog.d"));
        assertThat(cl.count()).isPositive();
        for (int r = 0; r < cl.count(); r++) {
            cl.rawText(r);
        }
        // 읽는 쪽에 옛 절대 경로가 필요하지 않다: .hg 안의 어떤 파일에도 옛 경로가 없다(만든 쪽의 책임, 정답 저장소 점검)
        try (Stream<Path> s = Files.walk(moved.resolve(".hg"))) {
            for (Path p : (Iterable<Path>) s::iterator) {
                if (Files.isRegularFile(p)) {
                    assertThat(new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1)).doesNotContain(dir.toString());
                }
            }
        }
    }
}
