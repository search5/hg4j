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
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S13 M-5: 줄 병합 한도는 응용이 정한 {@code HgLimits.mergeFileMaxBytes} 를 따른다(작은 파일로 한도를 낮춰 시험). */
class MergeFileLimitTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    /** 세 글이 모두 100바이트인 줄 병합 입력. */
    private static final int SIZE = 100;

    private static OpenOptions options(HgLimits limits) {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).limits(limits).build());
    }

    private static FileContent text(char first, char last) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            sb.append(i == 0 ? first : i == 9 ? last : 'm').append("aaaaaaaa\n");
        }
        return FileContent.of(sb.toString().getBytes());
    }

    private static String commit(Hg hg, ParentSpec parent, String msg, FileContent c) throws Exception {
        return hg.commit().setParent(parent).setUser(USER).setMessage(msg).setDate(WHEN)
                .addChange(new FileChange.Put("a.txt", c, null)).call().node().toHex();
    }

    private interface Body {
        void run(Hg hg, Path repoDir, NodeId ours, NodeId theirs) throws Throwable;
    }

    private static void scene(HgLimits limits, Body body) throws Throwable {
        Path work = SafeFiles.newTempDir("mfl");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options(limits)).call()) {
            String base = commit(hg, new ParentSpec.Root(), "base", text('b', 'b'));
            String ours = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "ours", text('o', 'b'));
            String theirs = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "theirs", text('b', 't'));
            body.run(hg, work.resolve("r"), NodeId.fromHex(ours), NodeId.fromHex(theirs));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static void scene(long limit, Body body) throws Throwable {
        scene(HgLimits.builder().mergeFileMaxBytes(limit).build(), body);
    }

    private static void tooLarge(ThrowingCallable c) {
        assertThatThrownBy(c).isInstanceOfSatisfying(HgLimitException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.TOO_LARGE));
    }

    /** 서로 다른 진입점(병합 미리 보기와 실행, squash, graft, tree 시험)이 같은 한도를 적용한다. */
    private static void all(Hg hg, NodeId o, NodeId t, boolean expectLarge) throws Throwable {
        List<ThrowingCallable> calls = List.of(
                () -> hg.merge().setP1(o).setP2(t).setUser(USER).setMessage("m").setDate(WHEN).setDryRun(true).call(),
                () -> hg.squash().setP1(o).setP2(t).setUser(USER).setMessage("m").setDate(WHEN).setDryRun(true).call(),
                () -> hg.graft().setDestination(o).setSources(List.of(t)).setDryRun(true).call(),
                () -> hg.treeMerge().setOurs(o).setTheirs(t).call(),
                () -> hg.merge().setP1(o).setP2(t).setUser(USER).setMessage("m").setDate(WHEN).call());
        for (ThrowingCallable c : calls) {
            if (expectLarge) {
                tooLarge(c);
            } else {
                c.call();
            }
        }
    }

    @Test
    void 한도를_1바이트_넘는_파일의_병합은_모든_진입점에서_toolarge_이다() throws Throwable {
        scene(SIZE - 1, (hg, dir, o, t) -> all(hg, o, t, true));
    }

    @Test
    void 정확히_한도인_글은_모든_진입점에서_병합된다() throws Throwable {
        scene(SIZE, (hg, dir, o, t) -> all(hg, o, t, false));
    }

    @Test
    void 기본_한도에서는_작은_파일이_병합된다() throws Throwable {
        scene(HgLimits.builder().build(), (hg, dir, o, t) -> all(hg, o, t, false));
    }

    /** S13 M-5 (a), T17-10: 한도는 파일마다 따로 센다(합이 한도의 몇 배여도 각 글이 한도 안이면 병합된다). */
    @Test
    void 한도_크기의_파일이_여럿이면_파일마다_따로_센다() throws Throwable {
        Path work = SafeFiles.newTempDir("mfl3");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options(HgLimits.builder().mergeFileMaxBytes(SIZE).build()))
                .call()) {
            NodeId base = three(hg, new ParentSpec.Root(), "base", text('b', 'b'));
            NodeId ours = three(hg, new ParentSpec.Node(base), "ours", text('o', 'b'));
            NodeId theirs = three(hg, new ParentSpec.Node(base), "theirs", text('b', 't'));
            all(hg, ours, theirs, false);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static NodeId three(Hg hg, ParentSpec parent, String msg, FileContent c) throws Exception {
        var commit = hg.commit().setParent(parent).setUser(USER).setMessage(msg).setDate(WHEN);
        for (String name : new String[] {"a.txt", "b.txt", "c.txt"}) {
            commit.addChange(new FileChange.Put(name, c, null));
        }
        return commit.call().node();
    }

    @Test
    void 거절은_저장소를_쓰지_않는다() throws Throwable {
        scene(SIZE - 1, (hg, dir, o, t) -> {
            String before = MergePublicApiTest.snapshot(dir);
            tooLarge(() -> hg.merge().setP1(o).setP2(t).setUser(USER).setMessage("m").setDate(WHEN).call());
            assertThat(MergePublicApiTest.snapshot(dir)).isEqualTo(before);
        });
    }

    private static FileContent line(String s) {
        return FileContent.of(s.getBytes());
    }

    /** a.txt 의 항목을 바꾼 장면: {@code null} 은 삭제, {@code link} 는 symlink. */
    private static String put(Hg hg, String parent, String msg, @org.jspecify.annotations.Nullable String text, boolean link) throws Exception {
        var c = hg.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(NodeId.fromHex(parent)))
                .setUser(USER).setMessage(msg).setDate(WHEN);
        c.addChange(text == null ? new FileChange.Delete("a.txt")
                : new FileChange.Put("a.txt", line(text), link ? io.github.search5.hg4j.write.FileMode.SYMLINK : null));
        return c.call().node().toHex();
    }

    private static List<io.github.search5.hg4j.model.ConflictedFile.Kind> kinds(@org.jspecify.annotations.Nullable String base,
            boolean baseLink, @org.jspecify.annotations.Nullable String ours, boolean oursLink, String theirs, boolean theirsLink,
            long limit) throws Exception {
        Path work = SafeFiles.newTempDir("mflg");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options(HgLimits.builder().mergeFileMaxBytes(limit).build()))
                .call()) {
            String b = put(hg, null, "base", base, baseLink);
            String o = put(hg, b, "ours", ours, oursLink);
            String t = put(hg, b, "theirs", theirs, theirsLink);
            return hg.treeMerge().setOurs(NodeId.fromHex(o)).setTheirs(NodeId.fromHex(t)).call().conflicts().stream()
                    .map(io.github.search5.hg4j.model.ConflictedFile::kind).toList();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** M-5 (g): 두 글이 같은지만 보는 판정은 길이를 먼저 본다. 길이가 다르면 한도를 넘어도 읽지 않고 "다름" 이다. */
    @Test
    void 길이가_다르면_한도를_넘어도_symlink_와_delete_충돌이다() throws Exception {
        String big = "0123456789012345678901234567890\n";
        assertThat(kinds("b\n", false, "target", true, big, false, 10))
                .containsExactly(io.github.search5.hg4j.model.ConflictedFile.Kind.SYMLINK);
        assertThat(kinds("b\n", false, big, false, "target", true, 10))
                .containsExactly(io.github.search5.hg4j.model.ConflictedFile.Kind.SYMLINK);
        assertThat(kinds("b\n", false, null, false, big, false, 10))
                .containsExactly(io.github.search5.hg4j.model.ConflictedFile.Kind.DELETE);
        assertThat(kinds(big, false, null, false, "b\n", false, 10))
                .containsExactly(io.github.search5.hg4j.model.ConflictedFile.Kind.DELETE);
    }

    @Test
    void 길이가_같고_한도를_넘으면_toolarge_이다() {
        String one = "0123456789012345678901234567890\n";
        String two = "abcdefghijabcdefghijabcdefghija\n";
        tooLarge(() -> kinds("b\n", false, one, true, two, false, 10));
        tooLarge(() -> kinds(one, false, null, false, two, false, 10));
    }

    /** M-5 (e), (g): 두 쪽의 글이 같아 끝나는 파일은 기준 글을 읽지 않으므로 기준만 한도를 넘어도 통과한다. */
    @Test
    void 두_쪽_글이_같으면_큰_기준은_toolarge_가_아니다() throws Exception {
        assertThat(kinds("0123456789012345678901234567890\n", false, "same\n", false, "same\n", false, 10)).isEmpty();
    }

    /** 빌더가 0 과 음수를 거른다(계약 문서대로; 이전에는 그대로 한도가 되어 모든 병합이 toolarge 였다). */
    @Test
    void 빌더는_0과_음수를_거절한다() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> HgLimits.builder().mergeFileMaxBytes(0).build())
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> HgLimits.builder().mergeFileMaxBytes(-1).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(HgLimits.builder().mergeFileMaxBytes(1).build().mergeFileMaxBytes()).isEqualTo(1);
    }

    /** 복사 기록 머리가 있는 개정(이름 바꾸기)과 LFS 개정에도 한도는 글(객체)의 길이에 건다. */
    @Test
    void 이름_바꾸기와_LFS_개정에도_글의_길이로_한도를_건다() throws Throwable {
        for (boolean lfs : new boolean[] {false, true}) {
            for (long limit : new long[] {SIZE, SIZE - 1}) {
                Path work = SafeFiles.newTempDir("mfl");
                try {
                    Path dir = work.resolve("r");
                    Hg.init().setDirectory(dir).setOptions(options(HgLimits.builder().mergeFileMaxBytes(limit).build())).call().close();
                    if (lfs) {
                        java.nio.file.Files.writeString(dir.resolve(".hg/hgrc"), "[extensions]\nlfs =\n[lfs]\ntrack = **.txt\n");
                    }
                    try (Hg hg = Hg.open(dir, options(HgLimits.builder().mergeFileMaxBytes(limit).build()))) {
                        String base = commit(hg, new ParentSpec.Root(), "base", text('b', 'b'));
                        NodeId ours = hg.commit().setParent(new ParentSpec.Node(NodeId.fromHex(base))).setUser(USER).setMessage("mv")
                                .setDate(WHEN).addChange(new FileChange.Rename("a.txt", "z.txt", text('o', 'b'), null)).call().node();
                        NodeId theirs = NodeId.fromHex(commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "theirs", text('b', 't')));
                        all(hg, ours, theirs, limit < SIZE);
                    }
                } finally {
                    SafeFiles.deleteTree(work);
                }
            }
        }
    }
}
