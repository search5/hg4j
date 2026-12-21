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
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.model.Changeset;
import io.github.search5.hg4j.model.GraftOutcome;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.model.TreeEntry;
import io.github.search5.hg4j.model.TreeMergeResult;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 재감사 2차 ② 보강(S13): C-7/A-2 두 root 병합, C-8 닫힌 head 병합, G-1 빈 원본 목록과 중복, G-14 목적지 기준 건너뜀, P-8 tree 시험의 조상 관계,
 * O-3, D-1, D-2 병합이 병합 도구 설정과 encode/decode 명령을 읽지도 실행하지도 않음, H-7 {@code .hgsubstate} 모양 파일의 줄 병합.
 * H-7 만 실제 hg 가 필요하고 나머지는 라이브러리만으로 돈다.
 */
class S13SpecGapTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static FileChange put(String path, String text) {
        return new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null);
    }

    private static NodeId commit(Hg hg, ParentSpec parent, String msg, boolean close, FileChange... changes) throws Exception {
        var c = hg.commit().setParent(parent).setUser(USER).setMessage(msg).setDate(WHEN).setAllowEmpty(true).setClose(close);
        for (FileChange f : changes) {
            c.addChange(f);
        }
        return c.call().node();
    }

    private static NodeId commit(Hg hg, NodeId parent, String msg, FileChange... changes) throws Exception {
        return commit(hg, new ParentSpec.Node(parent), msg, false, changes);
    }

    private static List<String> files(Hg hg, NodeId rev) throws Exception {
        List<String> out = new ArrayList<>();
        try (var cur = hg.tree().setRevision(rev).setUnlimitedDepth().call()) {
            for (TreeEntry e : cur) {
                if (e instanceof TreeEntry.File f) {
                    out.add(f.path());
                }
            }
        }
        return out;
    }

    @Test
    void S13_C_7_A_2_공통_조상이_없는_두_root_도_병합한다_기준은_빈_tree() throws Exception {
        Path w = SafeFiles.newTempDir("s13c7");
        try (Hg hg = Hg.init().setDirectory(w.resolve("r")).call()) {
            NodeId r1 = commit(hg, new ParentSpec.Root(), "r1", false, put("a", "a\n"), put("both", "one\n"));
            NodeId r2 = commit(hg, new ParentSpec.Root(), "r2", false, put("b", "b\n"), put("both", "two\n"));
            // 같은 경로를 서로 다르게 더하면 기준이 비어 있으므로 충돌(결과는 거절이 아니라 충돌 목록)
            MergeOutcome conflicted = hg.merge().setP1(r1).setP2(r2).setUser(USER).setMessage("m").setDate(WHEN).call();
            assertThat(conflicted).isInstanceOf(MergeOutcome.Conflicted.class);
            assertThat(((MergeOutcome.Conflicted) conflicted).files()).extracting(f -> f.path()).containsExactly("both");
            NodeId r3 = commit(hg, new ParentSpec.Root(), "r3", false, put("c", "c\n"));
            MergeOutcome ok = hg.merge().setP1(r1).setP2(r3).setUser(USER).setMessage("m").setDate(WHEN).call();
            assertThat(ok).isInstanceOf(MergeOutcome.Created.class);
            NodeId m = ((MergeOutcome.Created) ok).node();
            assertThat(files(hg, m)).containsExactlyInAnyOrder("a", "both", "c");
            var cs = hg.changesets().addNode(m).call().get(m);
            assertThat(List.of(cs.parent1(), cs.parent2())).containsExactly(r1, r3);
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    @Test
    void S13_C_8_닫힌_head_를_p1_이나_p2_로_해도_거절하지_않고_결과에_close_는_없다() throws Exception {
        Path w = SafeFiles.newTempDir("s13c8");
        try (Hg hg = Hg.init().setDirectory(w.resolve("r")).call()) {
            NodeId base = commit(hg, new ParentSpec.Root(), "base", false, put("a", "a\n"));
            NodeId closed = commit(hg, new ParentSpec.Node(base), "close", true, put("x", "x\n"));
            NodeId other = commit(hg, base, "other", put("y", "y\n"));
            assertThat(hg.changesets().addNode(closed).call().get(closed).extra()).containsKey("close");
            for (boolean closedFirst : new boolean[] {true, false}) {
                MergeOutcome out = hg.merge().setP1(closedFirst ? closed : other).setP2(closedFirst ? other : closed).setUser(USER)
                        .setMessage("m" + closedFirst).setDate(WHEN).call();
                assertThat(out).isInstanceOf(MergeOutcome.Created.class);
                NodeId m = ((MergeOutcome.Created) out).node();
                Changeset cs = hg.changesets().addNode(m).call().get(m);
                assertThat(cs.extra()).doesNotContainKey("close");
                assertThat(files(hg, m)).containsExactlyInAnyOrder("a", "x", "y");
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    @Test
    void S13_G_1_원본_목록이_비면_EMPTY_같은_node_는_처음_것만() throws Exception {
        Path w = SafeFiles.newTempDir("s13g1");
        try (Hg hg = Hg.init().setDirectory(w.resolve("r")).call()) {
            NodeId base = commit(hg, new ParentSpec.Root(), "base", false, put("a", "a\n"));
            NodeId src = commit(hg, base, "src", put("s", "s\n"));
            NodeId dest = commit(hg, new ParentSpec.Node(base), "dest", false, put("d", "d\n"));
            assertThatThrownBy(() -> hg.graft().setDestination(dest).setSources(List.of()).setUser(USER).setDate(WHEN).call())
                    .isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.EMPTY));
            GraftOutcome out = hg.graft().setDestination(dest).setSources(List.of(src, src)).setUser(USER).setDate(WHEN).call();
            assertThat(out).isInstanceOf(GraftOutcome.Applied.class);
            assertThat(((GraftOutcome.Applied) out).steps()).hasSize(1);
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    @Test
    void S13_G_14_건너뜀_판정의_목적지는_요청의_T_이고_앞서_만든_것은_세지_않는다() throws Exception {
        Path w = SafeFiles.newTempDir("s13g14");
        try (Hg hg = Hg.init().setDirectory(w.resolve("r")).call()) {
            NodeId base = commit(hg, new ParentSpec.Root(), "base", false, put("a", "a\n"));
            NodeId s = commit(hg, base, "S", put("s", "s\n"));
            NodeId dest = commit(hg, new ParentSpec.Node(base), "dest", false, put("d", "d\n"));
            // S 를 먼저 graft 한 G 를 만든다(T 의 후손이 아닌 별도 가지: 목적지 dest 위에 G)
            GraftOutcome first = hg.graft().setDestination(dest).setSources(List.of(s)).setUser(USER).setDate(WHEN).call();
            NodeId g = ((GraftOutcome.Applied) first).steps().get(0).result();
            // 목적지를 다시 dest 로 두고 [S, G] 를 함께 주면 T 의 조상에는 둘 다 없으므로 둘 다 적용한다(뒤의 것은 보통 빈 changeset)
            GraftOutcome out = hg.graft().setDestination(dest).setSources(List.of(s, g)).setUser(USER).setDate(WHEN).setDryRun(true).call();
            assertThat(out).isInstanceOf(GraftOutcome.Applied.class);
            GraftOutcome.Applied a = (GraftOutcome.Applied) out;
            assertThat(a.skipped()).isEmpty();
            assertThat(a.steps()).extracting(GraftOutcome.Step::source).containsExactly(s, g);
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    @Test
    void S13_P_8_tree_시험은_조상_관계를_거절하지_않는다() throws Exception {
        Path w = SafeFiles.newTempDir("s13p8");
        try (Hg hg = Hg.init().setDirectory(w.resolve("r")).call()) {
            NodeId a = commit(hg, new ParentSpec.Root(), "A", false, put("keep", "k\n"), put("mod", "1\n"), put("gone", "g\n"));
            NodeId b = commit(hg, new ParentSpec.Node(a), "B", false, put("mod", "2\n"), put("new", "n\n"), new FileChange.Delete(
                    io.github.search5.hg4j.RepoPath.of("gone")));
            // ours 가 theirs 의 조상: 충돌 없이 ours -> theirs 의 차이 전부
            TreeMergeResult ff = hg.treeMerge().setOurs(a).setTheirs(b).call();
            assertThat(ff.conflicts()).isEmpty();
            assertThat(ff.additions()).extracting(f -> f.path()).containsExactlyInAnyOrder("mod", "new");
            assertThat(ff.deletions()).containsExactly("gone");
            // theirs 가 ours 의 조상이거나 같으면 충돌 없이 빈 목록
            for (NodeId[] pair : new NodeId[][] {{b, a}, {a, a}, {b, b}}) {
                TreeMergeResult r = hg.treeMerge().setOurs(pair[0]).setTheirs(pair[1]).call();
                assertThat(r.conflicts()).isEmpty();
                assertThat(r.additions()).isEmpty();
                assertThat(r.deletions()).isEmpty();
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    private static String text(Hg hg, NodeId rev, String path) throws Exception {
        return new String(hg.cat().setRevision(rev).setPath(path).call(), StandardCharsets.UTF_8);
    }

    @Test
    void S13_O_3_D_1_D_2_병합은_병합_도구_설정과_encode_decode_명령을_읽지도_실행하지도_않는다() throws Exception {
        Path w = SafeFiles.newTempDir("s13o3");
        try {
            Path repo = w.resolve("r");
            Path mark = w.resolve("MARK");
            try (Hg hg = Hg.init().setDirectory(repo).call()) {
                String body = "l1\nl2\nl3\nl4\nl5\nl6\nl7\nl8\n";
                NodeId base = commit(hg, new ParentSpec.Root(), "base", false, put("a", body), put("c", "x\n"));
                NodeId p1 = commit(hg, base, "p1", put("a", body.replace("l1\n", "ONE\n")), put("c", "y\n"));
                NodeId p2 = commit(hg, base, "p2", put("a", body.replace("l8\n", "EIGHT\n")), put("c", "z\n"));
                String cmd = "/bin/sh -c 'touch " + mark + "'";
                java.nio.file.Files.writeString(repo.resolve(".hg/hgrc"), "[ui]\nmerge = evil\n[merge-tools]\nevil.executable = /bin/sh\n"
                        + "evil.args = -c 'touch " + mark + "'\nevil.premerge = False\n[merge-patterns]\n** = evil\n"
                        + "[encode]\n** = " + cmd + "\n[decode]\n** = " + cmd + "\n");
                MergeOutcome out = hg.merge().setP1(p1).setP2(p2).setUser(USER).setMessage("m").setDate(WHEN).call();
                // c 는 양쪽이 다르게 바꾸어 충돌이다. 도구를 부르지 않고 충돌로 보고한다
                assertThat(out).isInstanceOf(MergeOutcome.Conflicted.class);
                assertThat(java.nio.file.Files.exists(mark)).as("외부 프로그램이 실행되지 않았다").isFalse();
                NodeId p2b = commit(hg, base, "p2b", put("a", body.replace("l8\n", "EIGHT\n")));
                MergeOutcome ok = hg.merge().setP1(p1).setP2(p2b).setUser(USER).setMessage("m2").setDate(WHEN).call();
                NodeId m = ((MergeOutcome.Created) ok).node();
                assertThat(text(hg, m, "a")).isEqualTo("ONE\nl2\nl3\nl4\nl5\nl6\nl7\nEIGHT\n"); // 저장 바이트의 줄 병합
                assertThat(java.nio.file.Files.exists(mark)).isFalse();
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    private static void sh(Path dir, String script) throws Exception {
        Process p = new ProcessBuilder("bash", "-c", "export HGRCPATH= HGUSER=t LC_ALL=C.UTF-8\nhg() { (ulimit -v 4000000; command /usr/bin/hg \"$@\"); }\n" + script)
                .directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
    }

    private static String hex(Path r, int rev) throws Exception {
        Process p = new ProcessBuilder("bash", "-c", "ulimit -v 4000000; HGRCPATH= /usr/bin/hg -R " + r + " log -r " + rev + " -T '{node}'").start();
        String o = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        return o.strip();
    }

    private static String edit(int line, String text) {
        return "diff --git a/.hgsubstate b/.hgsubstate\n--- a/.hgsubstate\n+++ b/.hgsubstate\n@@ -" + line + ",1 +" + line + ",1 @@\n-" + line + "123 s" + line
                + "\n+" + text + "\n";
    }

    /** .hgsubstate 는 서버가 커밋으로는 만들 수 없으므로(S14 P-4) 실제 hg 가 만든 저장소를 연다. */
    @Test
    void S13_H_7_hgsubstate_모양_파일은_보통_파일로_줄_병합한다() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(java.nio.file.Files.isExecutable(Path.of("/usr/bin/hg")));
        Path w = SafeFiles.newTempDir("s13h7");
        try {
            Path r = java.nio.file.Files.createDirectories(w.resolve("r"));
            StringBuilder base = new StringBuilder("diff --git a/.hgsubstate b/.hgsubstate\nnew file mode 100644\n--- /dev/null\n+++ b/.hgsubstate\n@@ -0,0 +1,8 @@\n");
            for (int i = 1; i <= 8; i++) {
                base.append('+').append(i).append("123 s").append(i).append('\n');
            }
            java.nio.file.Files.writeString(w.resolve("base.patch"), base);
            java.nio.file.Files.writeString(w.resolve("p1.patch"), edit(1, "9999 s1"));
            java.nio.file.Files.writeString(w.resolve("p2.patch"), edit(8, "8888 s8"));
            java.nio.file.Files.writeString(w.resolve("q1.patch"), edit(1, "aaaa s1"));
            java.nio.file.Files.writeString(w.resolve("q2.patch"), edit(1, "bbbb s1"));
            // hg 의 작업 사본 커밋은 .hgsubstate 를 하위 저장소 상태로 다시 쓰므로 --bypass 로 가져온다(실제 hg 의 블랙박스 사용)
            sh(r, "export HGEDITOR=true\nhg init .\nhg import --bypass -m base -d '0 0' ../base.patch >/dev/null\n"
                    + "hg up -q -C 0\nhg import --bypass -m p1 -d '1 0' ../p1.patch >/dev/null\n"
                    + "hg up -q -C 0\nhg import --bypass -m p2 -d '2 0' ../p2.patch >/dev/null\n"
                    + "hg up -q -C 0\nhg import --bypass -m q1 -d '3 0' ../q1.patch >/dev/null\n"
                    + "hg up -q -C 0\nhg import --bypass -m q2 -d '4 0' ../q2.patch >/dev/null\n");
            try (Hg hg = Hg.open(r)) {
                MergeOutcome ok = hg.merge().setP1(NodeId.fromHex(hex(r, 1))).setP2(NodeId.fromHex(hex(r, 2))).setUser(USER).setMessage("m").setDate(WHEN).call();
                NodeId m = ((MergeOutcome.Created) ok).node();
                String merged = text(hg, m, ".hgsubstate");
                assertThat(merged).startsWith("9999 s1\n").contains("8888 s8\n").contains("4123 s4\n");
                MergeOutcome bad = hg.merge().setP1(NodeId.fromHex(hex(r, 3))).setP2(NodeId.fromHex(hex(r, 4))).setUser(USER).setMessage("m").setDate(WHEN).call();
                assertThat(bad).isInstanceOf(MergeOutcome.Conflicted.class);
                var files = ((MergeOutcome.Conflicted) bad).files();
                assertThat(files).extracting(f -> f.path()).containsExactly(".hgsubstate");
                assertThat(files.get(0).kind()).isEqualTo(io.github.search5.hg4j.model.ConflictedFile.Kind.CONTENT);
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }
}
