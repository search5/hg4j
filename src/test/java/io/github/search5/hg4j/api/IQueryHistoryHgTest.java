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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.AnnotatedFile;
import io.github.search5.hg4j.model.FileStatus;
import io.github.search5.hg4j.model.TagInfo;
import io.github.search5.hg4j.query.DiffFormat;
import io.github.search5.hg4j.query.DiffOptions;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 2026-12-07 에 보강된 S11 규칙(AN-7a, AN-11a, AN-13, H-8(다), H-8(다-1), T-10, DF-23)을 실제 hg(블랙박스)가 만든 저장소에서 hg 의 출력과
 * 견준다(AN-13 은 hg 의 {@code -B} 가 효과가 없어 견주지 않고 기대 출력을 직접 단언한다).
 */
class IQueryHistoryHgTest {
    private static final String PRELUDE = """
            set -e
            export HGRCPATH=/dev/null HGPLAIN=1 HGEDITOR=true HGENCODING=utf-8 LC_ALL=C.UTF-8 HGUSER=t
            export HOME="$PWD/.." XDG_CACHE_HOME="$PWD/../cache"
            hg() { (ulimit -v 4000000; command /usr/bin/hg "$@"); }
            N=0
            c() { N=$((N+1)); hg commit -A -m "c$N" -d "$((1577836800+N*3600)) 0" >/dev/null; }
            at() { hg up -q -C "$1"; }
            mg() { hg merge -q -r "$1" --tool internal:local >/dev/null 2>&1 || true; hg resolve -q -m >/dev/null 2>&1 || true; }
            hg init .
            """;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private interface Body {
        void run(Path repo, Hg hg) throws Exception;
    }

    private static void scene(String script, Body body) throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path root = SafeFiles.newTempDir("iquery");
        try {
            Path repo = java.nio.file.Files.createDirectories(root.resolve("r"));
            ProcessBuilder pb = new ProcessBuilder("bash", "-c", PRELUDE + script).directory(repo.toFile()).redirectErrorStream(true);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(p.waitFor(600, TimeUnit.SECONDS)).isTrue();
            assertThat(p.exitValue()).as(out).isZero();
            try (Hg hg = Hg.open(repo, options())) {
                body.run(repo, hg);
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    private static String run(Path repo, String... args) throws Exception {
        List<String> a = new ArrayList<>(List.of("--encoding", "utf-8"));
        a.addAll(List.of(args));
        TestHg.Out o = TestHg.run(repo, a.toArray(String[]::new));
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out();
    }

    private static List<NodeId> nodes(Path repo) throws Exception {
        return run(repo, "log", "-r", "all()", "-T", "{node}\n").lines().map(NodeId::fromHex).toList();
    }

    // ------------------------------------------------------------------ annotate

    private static String ours(AnnotatedFile f) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < f.lineCount(); i++) {
            sb.append(f.origin(i).rev()).append(' ').append(f.origin(i).path()).append(':').append(f.originLine(i)).append('\n');
        }
        return sb.toString();
    }

    private static String theirs(Path repo, int rev, String path, String... opts) throws Exception {
        List<String> a = new ArrayList<>(List.of("annotate", "-r", Integer.toString(rev), "-T",
                "{lines % '{rev} {path}:{lineno}\\n'}"));
        a.addAll(List.of(opts));
        a.add(path);
        return run(repo, a.toArray(String[]::new));
    }

    /** 파일이 있는 모든 보이는 개정에서 hg 와 같다. */
    private static int compareAnnotate(Path repo, Hg hg, String path) throws Exception {
        List<NodeId> all = nodes(repo);
        List<String> revs = run(repo, "log", "-r", "all()", "-T", "{rev}\n").lines().toList();
        int compared = 0;
        for (int i = 0; i < all.size(); i++) {
            int rev = Integer.parseInt(revs.get(i));
            if (run(repo, "files", "-r", revs.get(i)).lines().noneMatch(path::equals)) {
                continue;
            }
            assertThat(ours(hg.annotate().setRevision(all.get(i)).setPath(path).call())).as(path + " at " + rev)
                    .isEqualTo(theirs(repo, rev, path));
            compared++;
        }
        return compared;
    }

    @Test
    void theSameFileRevisionBroughtInBySeveralChangesetsIsAttributedLikeHg() throws Exception {
        String edit = "printf 'a\\nB\\nc\\n' > f; ";
        scene("printf 'a\\nb\\nc\\n' > f; c; "
                + "for i in 1 2 3 4; do at 0; " + edit + "echo $i > x$i; c; done; "
                + "at 1; mg 2; c; at 2; mg 1; c; at 3; mg 2; c; at 2; mg 3; c; "
                + "at 2; mg 3; c; mg 4; c; at 2; echo z > z; c; "
                , (repo, hg) -> assertThat(compareAnnotate(repo, hg, "f")).isGreaterThan(5));
    }

    @Test
    void anObsoleteLinkrevIsReplacedByTheVisibleSuccessor() throws Exception {
        scene("printf '[experimental]\\nevolution=all\\n' >> .hg/hgrc; printf 'a\\nb\\n' > f; c; printf 'a\\nB\\n' > f; c; at 0; printf 'a\\nB\\n' > f; echo y > y; c; "
                + "hg debugobsolete $(hg log -r 1 -T '{node}') $(hg log -r 2 -T '{node}') >/dev/null; at 2; echo w > w; c", (repo, hg) -> {
                    assertThat(compareAnnotate(repo, hg, "f")).isEqualTo(3);
                    assertThat(ours(hg.annotate().setRevision(nodes(repo).get(2)).setPath("f").call())).isEqualTo("0 f:1\n2 f:2\n");
                });
    }

    @Test
    void symlinksExecutableBitsAndStandinsAreAnnotatedAsPlainContents() throws Exception {
        scene("ln -s target1 l; printf 'x\\n' > f; printf 'k\\n' > e; c; "
                + "rm l; ln -s target2 l; c; chmod +x e; c; rm f; ln -s x f; c; rm f; printf 'x\\n' > f; c; "
                + "mkdir .hglf; echo 0123456789012345678901234567890123456789 > .hglf/big; c; "
                + "hg mv .hglf/big .hglf/huge; c; rm l; printf 'target2' > l; c", (repo, hg) -> {
                    for (String p : List.of("l", "f", "e", ".hglf/big", ".hglf/huge")) {
                        assertThat(compareAnnotate(repo, hg, p)).as(p).isPositive();
                    }
                    NodeId tip = nodes(repo).get(nodes(repo).size() - 1);
                    assertThat(ours(hg.annotate().setRevision(tip).setPath(".hglf/huge").call())).isEqualTo("5 .hglf/big:1\n");
                    assertThatThrownBy(() -> hg.annotate().setRevision(tip).setPath("huge").call()).isInstanceOf(HgLookupException.class);
                });
    }

    @Test
    void lfsRevisionsShowTheRealContentAndFollowRenames() throws Exception {
        scene("printf '[extensions]\\nlfs=\\n[lfs]\\nthreshold=1\\n' >> .hg/hgrc; "
                + "printf 'one\\ntwo\\n' > f; c; printf 'one\\nTWO\\n' > f; c; hg mv f g; printf 'three\\n' >> g; c; "
                + "cat .hg/requires .hg/store/requires | grep -qx lfs", (repo, hg) -> {
                    AnnotatedFile g = hg.annotate().setRevision(nodes(repo).get(2)).setPath("g").call();
                    assertThat(new String(g.contents(), StandardCharsets.UTF_8)).isEqualTo("one\nTWO\nthree\n");
                    assertThat(ours(g)).isEqualTo("0 f:1\n1 f:2\n2 g:3\n");
                    assertThat(compareAnnotate(repo, hg, "g")).isEqualTo(1);
                    assertThat(compareAnnotate(repo, hg, "f")).isEqualTo(2);
                    // 객체가 없으면 원격에서 받지 않고 객체 없음 오류(AN-11a)
                    try (var walk = java.nio.file.Files.walk(repo.resolve(".hg/store/lfs/objects"))) {
                        for (Path o : walk.filter(java.nio.file.Files::isRegularFile).toList()) {
                            java.nio.file.Files.delete(o);
                        }
                    }
                    assertThatThrownBy(() -> hg.annotate().setRevision(nodes(repo).get(2)).setPath("g").call())
                            .isInstanceOfSatisfying(io.github.search5.hg4j.errors.HgException.class,
                                    e -> assertThat(e.kind()).isEqualTo(io.github.search5.hg4j.errors.HgErrorKind.LFS_MISSING));
                });
    }

    /** AN-13(2026-12-08): {@code -B} 는 빈 줄만 다른 구간의 빈 줄이 아닌 줄을 이어 맞춘다(hg 의 -B 는 효과가 없는 버그라 견주지 않는다). */
    @Test
    void ignoreBlankLinesKeepsTheOriginOfLinesMovedAcrossBlankOnlyChanges() throws Exception {
        scene("printf 'p\\ny\\n\\nq\\n' > f; c; printf 'p\\n\\ny\\nq\\n' > f; c", (repo, hg) -> {
            NodeId tip = nodes(repo).get(1);
            assertThat(ours(hg.annotate().setRevision(tip).setPath("f").setIgnoreBlankLines(true).call()))
                    .isEqualTo("0 f:1\n1 f:2\n0 f:2\n0 f:4\n");
        });
    }

    // ------------------------------------------------------------------ status 의 복사 원본

    private static TreeSet<String> parseStatus(String out) {
        TreeSet<String> s = new TreeSet<>();
        String[] lines = out.split("\n");
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].isEmpty()) {
                continue;
            }
            String main = lines[i];
            String src = "";
            if (i + 1 < lines.length && lines[i + 1].startsWith("  ")) {
                src = lines[++i].substring(2);
            }
            s.add(main.charAt(0) + " " + main.substring(2) + " <- " + src);
        }
        return s;
    }

    private static TreeSet<String> status(Hg hg, NodeId a, NodeId b) throws Exception {
        TreeSet<String> s = new TreeSet<>();
        try (HgCursor<FileStatus> cur = hg.status().setFrom(a).setTo(b).call()) {
            for (FileStatus f : cur) {
                char k = switch (f.status()) {
                    case ADDED -> 'A';
                    case MODIFIED -> 'M';
                    case REMOVED -> 'R';
                };
                s.add(k + " " + f.path() + " <- " + (f.copySource() == null ? "" : f.copySource()));
            }
        }
        return s;
    }

    private static List<String> compareAllPairs(Path repo, Hg hg) throws Exception {
        List<NodeId> all = nodes(repo);
        List<String> diffs = new ArrayList<>();
        for (NodeId a : all) {
            for (NodeId b : all) {
                if (a.equals(b)) {
                    continue;
                }
                TreeSet<String> want = parseStatus(run(repo, "status", "-C", "--rev", a.toHex(), "--rev", b.toHex()));
                TreeSet<String> got = status(hg, a, b);
                if (!want.equals(got)) {
                    diffs.add(run(repo, "log", "-r", a.toHex(), "-T", "{rev}") + "->" + run(repo, "log", "-r", b.toHex(), "-T", "{rev}")
                            + " hg=" + want + " ours=" + got);
                }
            }
        }
        return diffs;
    }

    @Test
    void crissCrossUsesTheCommonAncestorWithTheSmallestNode() throws Exception {
        // 두 가지가 각각 파일을 더하고 서로 병합한 두 끝. 내용을 바꿔 node 의 크기 순서를 여러 가지로 만든다
        for (int variant = 0; variant < 4; variant++) {
            scene("echo r > r; c; printf 'a" + variant + "\\n' > na; c; at 0; printf 'b" + variant + "\\n' > nb; c; "
                    + "at 1; mg 2; c; at 2; mg 1; c; at 3; hg mv na xa; hg mv nb xb; c", (repo, hg) -> {
                        assertThat(compareAllPairs(repo, hg)).isEmpty();
                        List<NodeId> n = nodes(repo);
                        long withSource = status(hg, n.get(5), n.get(4)).stream().filter(s -> !s.endsWith("<- ")).count();
                        assertThat(withSource).isEqualTo(1);
                        assertThat(status(hg, n.get(4), n.get(5))).contains("A xa <- na", "A xb <- nb");
                    });
        }
    }

    @Test
    void aSourceThatOnlyTheOtherSideHasIsStillFound() throws Exception {
        scene("echo r > r; c; echo same > n; c; at 0; echo same > n; echo other > o; c; hg mv n x; c; at 2; echo more >> n; c; hg mv n y; c",
                (repo, hg) -> {
                    assertThat(compareAllPairs(repo, hg)).isEmpty();
                    List<NodeId> n = nodes(repo);
                    assertThat(status(hg, n.get(1), n.get(3))).contains("A x <- n");
                });
    }

    @Test
    void randomHistoriesWithRenamesAndMergesMatchHgForEveryPair() throws Exception {
        for (int seed = 1; seed <= 2; seed++) {
            Random rnd = new Random(seed);
            StringBuilder sb = new StringBuilder("echo 0 > f0; echo 1 > f1; c; ");
            int heads = 1;
            for (int i = 1; i < 11; i++) {
                int base = rnd.nextInt(i);
                sb.append("at ").append(base).append("; ");
                if (i > 3 && rnd.nextInt(3) == 0) {
                    sb.append("mg ").append(rnd.nextInt(i)).append("; ");
                }
                String pick = "$(ls | sed -n " + (1 + rnd.nextInt(3)) + "p)";
                sb.append("s=").append(pick).append("; [ -n \"$s\" ] || s=$(ls | head -n 1); ");
                switch (rnd.nextInt(4)) {
                    case 0 -> sb.append("hg mv \"$s\" g").append(i).append("; ");
                    case 1 -> sb.append("hg cp \"$s\" h").append(rnd.nextInt(3)).append("x").append(i).append("; ");
                    case 2 -> sb.append("echo ").append(i).append(" >> \"$s\"; ");
                    default -> sb.append("echo same > n").append(rnd.nextInt(2)).append("; ");
                }
                sb.append("echo ").append(i).append(" > m").append(i).append("; c; ");
                heads++;
            }
            assertThat(heads).isEqualTo(11);
            int s = seed;
            scene(sb.toString(), (repo, hg) -> assertThat(compareAllPairs(repo, hg)).as("seed " + s).isEmpty());
        }
    }

    @Test
    @org.junit.jupiter.api.Tag("slow")
    void moreRandomHistoriesMatchHgForEveryPair() throws Exception {
        for (int seed = 3; seed <= 10; seed++) {
            Random rnd = new Random(seed);
            StringBuilder sb = new StringBuilder("echo 0 > f0; echo 1 > f1; c; ");
            int heads = 1;
            for (int i = 1; i < 11; i++) {
                int base = rnd.nextInt(i);
                sb.append("at ").append(base).append("; ");
                if (i > 3 && rnd.nextInt(3) == 0) {
                    sb.append("mg ").append(rnd.nextInt(i)).append("; ");
                }
                String pick = "$(ls | sed -n " + (1 + rnd.nextInt(3)) + "p)";
                sb.append("s=").append(pick).append("; [ -n \"$s\" ] || s=$(ls | head -n 1); ");
                switch (rnd.nextInt(4)) {
                    case 0 -> sb.append("hg mv \"$s\" g").append(i).append("; ");
                    case 1 -> sb.append("hg cp \"$s\" h").append(rnd.nextInt(3)).append("x").append(i).append("; ");
                    case 2 -> sb.append("echo ").append(i).append(" >> \"$s\"; ");
                    default -> sb.append("echo same > n").append(rnd.nextInt(2)).append("; ");
                }
                sb.append("echo ").append(i).append(" > m").append(i).append("; c; ");
                heads++;
            }
            assertThat(heads).isEqualTo(11);
            int s = seed;
            scene(sb.toString(), (repo, hg) -> assertThat(compareAllPairs(repo, hg)).as("seed " + s).isEmpty());
        }
    }

    /** 대상이 조상에 있는 이름, 폴더 단위 이동, 교차 병합과 겹친 이름 바꾸기. */
    private static final List<String> EDGE_SCRIPTS = List.of(
            // d 가 조상에도 있고 k 는 조상에 없던 이름
            "echo v > v; echo d > d; c; hg rm d; hg cp v d; c; at 0; hg mv d k; c",
            "echo v > v; echo d > d; c; echo more >> d; c; at 0; hg mv v k; hg rm d; c",
            // 폴더 단위 이동
            "mkdir p; echo a > p/a; echo b > p/b; c; hg mv p q; c; at 0; echo more >> p/a; echo n > p/n; c; at 1; mg 2; c",
            // 교차 병합 뒤의 이름 바꾸기
            "echo v > v; c; echo l > l; hg mv v x; c; at 0; echo r > r; c; at 1; mg 2; c; at 2; mg 1; c; at 3; hg mv x y; c; at 4; echo z >> x; c");

    /** 대상이 조상에 있는 이름, 폴더 단위 이동, 교차 병합과 겹친 이름 바꾸기. */
    @Test
    void folderMovesCrissCrossAndOldTargetNamesMatchHgForEveryPair() throws Exception {
        List<String> diffs = new ArrayList<>();
        for (String script : EDGE_SCRIPTS) {
            scene(script, (repo, hg) -> compareAllPairs(repo, hg).forEach(d -> diffs.add(script + " : " + d)));
        }
        assertThat(diffs).isEmpty();
    }

    /** 같은 모양을 두 개정이 서로 다른 저장소(각각 그 개정까지만 가진 fork)에 있을 때도 hg 의 한 저장소 결과와 견준다. */
    @Test
    void theSameShapesAcrossTwoForksMatchHg() throws Exception {
        List<String> diffs = new ArrayList<>();
        for (String script : EDGE_SCRIPTS) {
            scene(script, (repo, hg) -> {
                List<NodeId> all = nodes(repo);
                NodeId a = all.get(all.size() - 2);
                NodeId b = all.get(all.size() - 1);
                for (NodeId[] pair : new NodeId[][] {{a, b}, {b, a}}) {
                    Path from = repo.resolveSibling("from-" + pair[0].toHex());
                    Path to = repo.resolveSibling("to-" + pair[1].toHex());
                    run(repo, "clone", "-q", "-U", "-r", pair[0].toHex(), ".", from.toString());
                    run(repo, "clone", "-q", "-U", "-r", pair[1].toHex(), ".", to.toString());
                    TreeSet<String> want = parseStatus(run(repo, "status", "-C", "--rev", pair[0].toHex(), "--rev", pair[1].toHex()));
                    TreeSet<String> got = new TreeSet<>();
                    try (Hg one = Hg.open(from, options()); Hg other = Hg.open(to, options());
                            HgCursor<FileStatus> cur = one.status().setFrom(pair[0]).setTo(pair[1]).setOtherRepository(other).call()) {
                        for (FileStatus f : cur) {
                            got.add(f.status().name().charAt(0) == 'R' ? "R " + f.path() + " <- " : f.status().name().charAt(0) + " "
                                    + f.path() + " <- " + (f.copySource() == null ? "" : f.copySource()));
                        }
                    }
                    if (!got.equals(want)) {
                        diffs.add(script + " : hg=" + want + " ours=" + got);
                    }
                }
            });
        }
        assertThat(diffs).isEmpty();
    }

    /**
     * B 쪽 파일 이력이 A 의 manifest 항목(d)과 공통 조상 C 의 항목(v)을 모두 지나 두 일치가 다른 경로를 주는 이력.
     * 새 이름(A 항목)과 양쪽에 있는 이름(M 항목), A 쪽이 d 를 복사로 만들었는지 옮겨 만들었는지를 바꿔 모든 개정 쌍을 견준다.
     */
    @Test
    void historiesWhereTheAncestorMatchAndTheOtherSideMatchNameDifferentPathsMatchHg() throws Exception {
        List<String> diffs = new ArrayList<>();
        for (String a : List.of("hg cp v d", "hg mv v d; echo own > k", "hg cp v d; echo own > k", "hg cp v d; hg cp w k",
                "hg cp v d; hg cp v k", "hg cp v d; echo a >> d; echo own > k")) {
            for (String b : List.of("hg cp v d; c; hg mv d k", "hg mv v d; c; hg mv d k", "hg cp v d; c; hg cp d k; echo b >> k")) {
                scene("echo v > v; echo w > w; c; " + a + "; c; at 0; " + b + "; c",
                        (repo, hg) -> compareAllPairs(repo, hg).forEach(d -> diffs.add(a + " | " + b + " : " + d)));
            }
        }
        // A 쪽 이름 바꾸기의 대상이 B 에도 있지만 같은 원본에서 만든 것이 아닌 모양
        for (String a : List.of("hg rm w; c; hg mv v w", "hg mv v k")) {
            for (String b : List.of("echo x > y", "echo own > k", "echo x >> w")) {
                scene("echo v > v; echo w > w; c; " + a + "; c; at 0; " + b + "; c",
                        (repo, hg) -> compareAllPairs(repo, hg).forEach(d -> diffs.add(a + " | " + b + " : " + d)));
            }
        }
        assertThat(diffs).isEmpty();
    }

    /** UTF-8 아닌 이름이 든 {@code --stat} 의 이름 칸 폭. */
    @Test
    void statPadsNamesThatAreNotUtf8LikeHg() throws Exception {
        scene("n=$(printf 'caf\\351\\351\\351'); echo 1 > \"$n\"; echo 1 > abcdefgh; echo 1 > '한글'; c; "
                + "echo 2 >> \"$n\"; echo 2 >> abcdefgh; echo 2 >> '한글'; c", (repo, hg) -> {
                    List<NodeId> n = nodes(repo);
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    hg.diff().setFrom(n.get(0)).setTo(n.get(1)).setFormat(DiffFormat.STAT).copyTo(out);
                    byte[] want = TestHg.runBinary("hg", repo, "--encoding", "utf-8", "diff", "--stat", "-r", n.get(0).toHex(), "-r",
                            n.get(1).toHex()).out();
                    assertThat(new String(out.toByteArray(), StandardCharsets.ISO_8859_1))
                            .isEqualTo(new String(want, StandardCharsets.ISO_8859_1));
                });
    }

    // ------------------------------------------------------------------ tag 순서(T-10)

    @Test
    void tagsAreOrderedByRevisionThenUtf8NameAndNonUtf8NamesMergeWithTheirUtf8Form() throws Exception {
        scene("echo a > a; c; n=$(hg log -r 0 -T '{node}'); "
                + "for t in ga gZ gz 'g~' 'gé' 'gÿ' 'g한'; do printf '%s %s\\n' $n \"$t\" >> .hgtags; done; "
                + "printf '%s g\\351\\n' $n >> .hgtags; c", (repo, hg) -> {
                    List<String> names = hg.tags().call().stream().map(TagInfo::name).toList();
                    assertThat(names).containsExactly("tip", "g한", "gÿ", "gé", "g~", "gz", "ga", "gZ");
                    assertThat(String.join("\n", names) + "\n").isEqualTo(run(repo, "tags", "-q"));
                });
    }

    // ------------------------------------------------------------------ diff --stat(DF-23)

    private static void compareStat(Path repo, Hg hg, boolean git, boolean ws, boolean blank) throws Exception {
        List<NodeId> n = nodes(repo);
        List<String> a = new ArrayList<>(List.of("diff", "--stat", "-r", n.get(0).toHex(), "-r", n.get(1).toHex()));
        DiffOptions.Builder o = DiffOptions.builder().git(git);
        if (git) {
            a.add("--git");
        }
        if (ws) {
            a.add("-w");
            o.ignoreAllSpace(true);
        }
        if (blank) {
            a.add("-B");
            o.ignoreBlankLines(true);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        hg.diff().setFrom(n.get(0)).setTo(n.get(1)).setFormat(DiffFormat.STAT).setOptions(o.build()).copyTo(out);
        assertThat(out.toString(StandardCharsets.UTF_8)).as(a.toString()).isEqualTo(run(repo, a.toArray(String[]::new)));
    }

    @Test
    void statWidthsAndFilesWithoutHunks() throws Exception {
        scene("for f in 'plain' 'é' '±α' '한글' '😀' 'a​b' \"$(printf 't\\tab')\" \"$(printf 'e\\314\\201')\" 'space' 'blank' 'mode'; do printf 'a b\\n' > \"$f\"; done; "
                + "c; for f in 'plain' 'é' '±α' '한글' '😀' 'a​b' \"$(printf 't\\tab')\" \"$(printf 'e\\314\\201')\"; do echo more >> \"$f\"; done; "
                + "printf 'a  b\\n' > space; printf 'a b\\n\\n' > blank; chmod +x mode; c", (repo, hg) -> {
                    for (boolean git : new boolean[] {false, true}) {
                        compareStat(repo, hg, git, false, false);
                        compareStat(repo, hg, git, true, false);
                        compareStat(repo, hg, git, false, true);
                        compareStat(repo, hg, git, true, true);
                    }
                });
    }
}
