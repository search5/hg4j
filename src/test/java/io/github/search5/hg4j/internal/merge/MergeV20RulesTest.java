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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * V20: rejects the two inputs on which real hg (black box) aborts. (1) A graft whose specified base equals the source aborts with
 * {@code abort: merging with a working directory ancestor has no effect}. (2) When there are several lowest common ancestors, a {@code merge.preferancestor} entry that is an ambiguous prefix
 * (the repository's null node and wdir node are also candidates), an empty prefix, or an empty prefix after an {@code x} prefix aborts the whole merge with
 * {@code abort: 00changelog@..: ambiguous identifier}. Entries are tried in list order and the first one that matches a lowest common ancestor ends the search,
 * so entries after it are never examined.
 */
class MergeV20RulesTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
    private static final String PRELUDE = "export HGRCPATH= HGUSER=t LC_ALL=C.UTF-8\n"
            + "hg() { (ulimit -v 4000000; command /usr/bin/hg \"$@\"); }\n"
            + "text() { for i in 0 1 2 3 4 5 6 7 8 9 10 11; do echo \"line $i\"; done; }\n"
            + "c() { hg commit -A -m \"$1\" -d \"0 0\" >/dev/null; }\n"
            + "at() { hg up -q -C \"$1\"; }\n"
            + "mrg() { hg merge -q \"$1\" >/dev/null 2>&1 || true; hg resolve -a -q --tool :local >/dev/null 2>&1 || true; "
            + "find . -name '*.orig' -not -path './.hg/*' -delete; c \"$2\"; }\n";

    private static String sh(Path dir, String script) throws Exception {
        Process p = new ProcessBuilder("bash", "-c", PRELUDE + script).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
        return out.strip();
    }

    /** Criss-cross: revision 0 is the root, 1 A, 2 B, 3 X0 (A+B), 4 Y0 (B+A), 5 O (on top of 3), 6 T (on top of 4). The lowest common ancestors of 5 and 6 are 1 and 2. */
    private static Path crissCross(Path work) throws Exception {
        Path r = Files.createDirectories(work.resolve("r"));
        sh(r, "hg init .\ntext > a; echo k > k; c r\n"
                + "at 0; sed -i 's/line 3/AA/' a; echo A > kA; hg commit -A -m A -d '12 0' >/dev/null\n"
                + "at 0; sed -i 's/line 3/BB/' a; echo B > kB; hg commit -A -m B -d '37 0' >/dev/null\n"
                + "at 1; mrg 2 X0\nat 2; mrg 1 Y0\n"
                + "at 3; sed -i 's/line 6$/OURS6/' a; echo o > ko; c O\nat 4; echo p > kp; c T\n");
        return r;
    }

    private static String node(Path r, int rev) throws Exception {
        return sh(r, "hg log -r " + rev + " -T '{node}'");
    }

    private static void setPref(Path r, String value) throws Exception {
        Files.writeString(r.resolve(".hg/hgrc"), "[merge]\npreferancestor = " + value + "\n");
    }

    private static HgErrorKind mergeKind(Path r) throws Exception {
        try (Hg hg = Hg.open(r)) {
            hg.merge().setP1(NodeId.fromHex(node(r, 5))).setP2(NodeId.fromHex(node(r, 6))).setUser(USER).setMessage("m").setDate(WHEN).setDryRun(true).call();
            return null;
        } catch (HgException e) {
            return e.kind();
        }
    }

    /** Whether real hg aborts the merge with {@code ambiguous identifier} for the same setting: puts the working copy on revision 6 and merges 5. */
    private static boolean hgAborts(Path r, String value) throws Exception {
        Files.writeString(r.resolve("pref.txt"), value);
        String out = sh(r, "hg up -q -C 6; hg --config \"merge.preferancestor=$(cat pref.txt)\" merge -r 5 --tool :local 2>&1 | head -3; hg up -q -C 6; rm -f pref.txt");
        return out.contains("ambiguous identifier");
    }

    private static int count(Path r) throws Exception {
        return Integer.parseInt(sh(r, "hg log -T 'x' | wc -c"));
    }

    /** A node whose first character is the same hex character in two or more revisions (a digit would be read as a revision number first, so it is addressed with an {@code x} prefix). */
    private static String sharedFirstChar(Path r) throws Exception {
        String all = sh(r, "hg log -T '{node}\\n'");
        for (char ch : "0123456789abcdef".toCharArray()) {
            if (all.lines().filter(l -> l.charAt(0) == ch).count() >= 2) {
                return String.valueOf(ch);
            }
        }
        throw new AssertionError("공유 글자 없음");
    }

    @Test
    void preferancestor_모호한_항목은_병합_전체를_거절한다() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("v20pa");
        try {
            Path r = crissCross(work);
            int before = count(r);
            String shared = sharedFirstChar(r);
            String a = node(r, 1);
            // values at which real hg always aborts: an empty entry (two quotes), only x, an ambiguous entry before one that matches, f overlapping wdir, an ambiguous prefix after the x prefix
            for (String v : new String[] {"\"\"", "x", "x " + a, "zz x", "null x", "f", "f " + a, "x" + shared}) {
                setPref(r, v);
                assertThat(hgAborts(r, v)).as("실제 hg 도 중단 [" + v + "]").isTrue();
                assertThat(mergeKind(r)).as("값 [" + v + "]").isEqualTo(HgErrorKind.CONFIG);
                assertThat(count(r)).as("저장소 불변 [" + v + "]").isEqualTo(before);
            }
            // the search stops at the first lowest common ancestor that matches, so an ambiguous entry after it is never examined
            setPref(r, a + " x");
            assertThat(hgAborts(r, a + " x")).isFalse();
            assertThat(mergeKind(r)).isNull();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** S13 A-14a: a 40-character node and a prefix preceded by {@code x} resolve to that revision. */
    @Test
    void preferancestor_x_를_붙인_40자_node_는_그_개정을_고른다() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("v20px");
        try {
            Path r = crissCross(work);
            String a = node(r, 1);
            String b = node(r, 2);
            String big = a.compareTo(b) < 0 ? b : a;
            for (String v : new String[] {"x" + big, "x" + big.toUpperCase(java.util.Locale.ROOT), "x" + big.substring(0, 12)}) {
                String hg = hgBase(r, v);
                assertThat(big).as("실제 hg 의 기준 [" + v + "]").startsWith(hg);
                assertThat(ourBase(r, v)).as("값 [" + v + "]").isEqualTo(big);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** S13 A-14a: ambiguity also counts hidden revisions. Creates a revision whose first two characters equal the target's and hides it as obsolete. */
    @Test
    void preferancestor_hidden_개정과_겹치는_접두는_모호하다() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("v20ph");
        try {
            Path r = crissCross(work);
            String a = node(r, 1);
            String two = null;
            String target = null;
            for (int rev : new int[] {1, 2}) {
                String n = node(r, rev);
                String head = n.substring(0, 2);
                String all = sh(r, "hg log -T '{node}\\n'");
                if (all.lines().filter(l -> l.startsWith(head)).count() == 1 && !head.equals("00") && !head.equals("ff")) {
                    two = head;
                    target = n;
                    break;
                }
            }
            assertThat(two).as("보이는 개정에서 하나뿐인 접두 " + a).isNotNull();
            setPref(r, "x" + two);
            assertThat(mergeKind(r)).as("숨은 개정이 없으면 모호하지 않음").isNull();
            String twin = twinMessage(r, two);
            sh(r, "at 0; echo h > h; hg add h; hg commit -m " + twin + " -d '0 0'; n=$(hg log -r . -T '{node}'); case $n in " + two
                    + "*) ;; *) exit 1;; esac; at 0; hg --config experimental.evolution=true debugobsolete $n >/dev/null 2>&1");
            assertThat(target).startsWith(two);
            // unless hg is told that obsolescence markers are read, it appends a warning line to every command
            Files.writeString(r.resolve(".hg/hgrc"), "[experimental]\nevolution = true\n", java.nio.file.StandardOpenOption.APPEND);
            assertThat(hgAborts(r, "x" + two)).as("실제 hg 도 중단").isTrue();
            assertThat(mergeKind(r)).isEqualTo(HgErrorKind.CONFIG);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** Finds by computation a commit message such that a commit adding file {@code h} on top of the root has a node starting with {@code head} (the commit is rolled back). */
    private static String twinMessage(Path r, String head) throws Exception {
        sh(r, "at 0; echo h > h; hg add h; hg commit -m twin -d '0 0'; hg debugdata -c $(hg log -r tip -T '{rev}') > ../twin.txt; hg rollback -q --config ui.rollback=true; "
                + "hg forget h; rm -f h; at 0");
        String text = Files.readString(r.resolveSibling("twin.txt"), StandardCharsets.ISO_8859_1);
        String stem = text.substring(0, text.length() - "twin".length());
        byte[] p1 = java.util.HexFormat.of().parseHex(node(r, 0));
        for (int i = 0; i < 100_000; i++) {
            java.security.MessageDigest d = java.security.MessageDigest.getInstance("SHA-1");
            d.update(new byte[20]);
            d.update(p1);
            d.update((stem + "twin" + i).getBytes(StandardCharsets.ISO_8859_1));
            if (java.util.HexFormat.of().formatHex(d.digest()).startsWith(head)) {
                return "twin" + i;
            }
        }
        throw new AssertionError("접두를 맞추는 메시지 없음");
    }

    @Test
    void preferancestor_모호하지_않은_이상한_항목은_계속_건너뛴다() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("v20pb");
        try {
            Path r = crissCross(work);
            for (String v : new String[] {"zz", "xx", "ff", "00", "x0", "-", "hello", "wdir", "null"}) {
                setPref(r, v);
                assertThat(hgAborts(r, v)).as("실제 hg 는 중단하지 않음 [" + v + "]").isFalse();
                assertThat(mergeKind(r)).as("값 [" + v + "]").isNull();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 최저_공통_조상이_하나면_설정을_보지_않는다() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("v20pc");
        try {
            Path r = Files.createDirectories(work.resolve("r"));
            sh(r, "hg init .\necho a > a; c r\necho b > b; c b\nat 0; echo c > c; c c\n");
            setPref(r, "x");
            try (Hg hg = Hg.open(r)) {
                var out = hg.merge().setP1(NodeId.fromHex(node(r, 1))).setP2(NodeId.fromHex(node(r, 2))).setUser(USER).setMessage("m").setDate(WHEN).call();
                assertThat(out).isNotNull();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** The node of the merge base that real hg chose ({@code note: using <node> as ancestor}), with the working copy on revision 6 and revision 5 merged. */
    private static String hgBase(Path r, String value) throws Exception {
        return baseOf(r, value, 5, 6);
    }

    private static String baseOf(Path r, String value, int o, int t) throws Exception {
        Files.writeString(r.resolve("pref.txt"), value);
        String out = sh(r, "hg up -q -C " + t + "; hg --config \"merge.preferancestor=$(cat pref.txt)\" merge -r " + o + " --debug --tool :local 2>&1 | grep '^note: using' ; hg up -q -C " + t + "; rm -f pref.txt");
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("using ([0-9a-f]{12,40}) as ancestor").matcher(out);
        assertThat(m.find()).as(out).isTrue();
        return m.group(1);
    }

    private static String ourBase(Path r, String value) throws Exception {
        return ourBaseOf(r, value, 5, 6);
    }

    private static String ourBaseOf(Path r, String value, int o, int t) throws Exception {
        setPref(r, value);
        OpenRepo repo = OpenRepo.open(r, HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
        RepoState st = RepoState.of(repo);
        int ours = st.revlog().find(java.util.HexFormat.of().parseHex(node(r, o)));
        int theirs = st.revlog().find(java.util.HexFormat.of().parseHex(node(r, t)));
        List<Integer> b = MergeSettings.selectBases(st, repo.config(), ours, theirs);
        assertThat(b).hasSize(1);
        return java.util.HexFormat.of().formatHex(st.revlog().node(b.get(0)));
    }

    /** S13 A-14: an entry may also be a tag name (a local tag or a global tag in {@code .hgtags}); a bookmark wins over a tag of the same name. The same base is chosen as real hg. */
    @Test
    void preferancestor_항목은_태그_이름도_풀린다() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("v20pt");
        try {
            Path r = crissCross(work);
            String a = node(r, 1);
            String b = node(r, 2);
            String small = a.compareTo(b) < 0 ? a : b;
            String big = a.compareTo(b) < 0 ? b : a;
            int bigRev = big.equals(a) ? 1 : 2;
            int smallRev = bigRev == 1 ? 2 : 1;
            sh(r, "hg tag --local -r " + bigRev + " tbig; hg tag --local -r " + smallRev + " tsmall; hg bookmark -r " + smallRev
                    + " both; hg tag --local -r " + bigRev + " both; hg bookmark -r " + bigRev + " bm; hg up -q -C 6");
            // the default (nothing matches) is the node that sorts lower, so an entry pointing at the higher one makes a difference
            for (String v : new String[] {"tbig", "tsmall", "tsmall tbig", "tbig tsmall", "nosuch tbig", "both", "bm", "tip", "null tbig"}) {
                String hg = hgBase(r, v);
                assertThat(ourBase(r, v)).as("값 [" + v + "]").startsWith(hg);
            }
            assertThat(ourBase(r, "tbig")).isEqualTo(big);
            assertThat(ourBase(r, "both")).as("같은 이름이면 bookmark").isEqualTo(small);
            // the global tag (.hgtags) is created as a new revision on top of revision 6 (the merge becomes 5 with 7, so hg is compared on the same two heads)
            sh(r, "hg up -q -C 6; hg tag -r " + bigRev + " gbig -d '0 0'");
            String hgSmall = sh(r, "hg up -q -C 7; hg --config merge.preferancestor=gbig merge -r 5 --debug --tool :local 2>&1 | grep '^note: using'; hg up -q -C 7");
            assertThat(hgSmall).contains(big.substring(0, 12));
            setPref(r, "gbig");
            OpenRepo repo = OpenRepo.open(r, HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            RepoState st = RepoState.of(repo);
            int ours = st.revlog().find(java.util.HexFormat.of().parseHex(node(r, 5)));
            int theirs = st.revlog().find(java.util.HexFormat.of().parseHex(node(r, 7)));
            List<Integer> bs = MergeSettings.selectBases(st, repo.config(), ours, theirs);
            assertThat(java.util.HexFormat.of().formatHex(st.revlog().node(bs.get(0)))).isEqualTo(big);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void graft_지정_기준이_원본과_같으면_거절한다() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("v20gb");
        try {
            Path r = Files.createDirectories(work.resolve("r"));
            sh(r, "hg init .\ntext > a; c base\necho x > x; c dest\nat 0; sed -i 's/line 3/SRC/' a; c src\nat 1\n");
            String out = sh(r, "hg graft -r 2 --base 2 2>&1 || true");
            assertThat(out).contains("merging with a working directory ancestor has no effect");
            int before = count(r);
            try (Hg hg = Hg.open(r)) {
                assertThatThrownBy(() -> hg.graft().setDestination(NodeId.fromHex(node(r, 1))).setSources(List.of(NodeId.fromHex(node(r, 2))))
                        .setBase(NodeId.fromHex(node(r, 2))).call()).isInstanceOfSatisfying(HgException.class,
                                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.ANCESTOR));
                // a preview of the same request gives the same verdict
                assertThatThrownBy(() -> hg.graft().setDestination(NodeId.fromHex(node(r, 1))).setSources(List.of(NodeId.fromHex(node(r, 2))))
                        .setBase(NodeId.fromHex(node(r, 2))).setDryRun(true).call()).isInstanceOfSatisfying(HgException.class,
                                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.ANCESTOR));
                // a different specified base (the parent of the source) is accepted
                assertThat(hg.graft().setDestination(NodeId.fromHex(node(r, 1))).setSources(List.of(NodeId.fromHex(node(r, 2))))
                        .setBase(NodeId.fromHex(node(r, 0))).setUser(USER).setDate(WHEN).call()).isNotNull();
            }
            assertThat(count(r)).isEqualTo(before + 1);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** Edges of the specified base (S13 G-2, O-1; R3b2-36): a nonexistent one, a secret one and the zero node (O-1) are UNKNOWN; a descendant of the destination is accepted. */
    @Test
    void graft_지정_기준의_가장자리() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("v20ge");
        try {
            Path r = Files.createDirectories(work.resolve("r"));
            sh(r, "hg init .\ntext > a; c base\necho x > x; c dest\nat 0; sed -i 's/line 3/SRC/' a; c src\n"
                    + "at 1; echo y > y; c below\nat 0; echo s > s; c hidden\nhg phase -q -f -s -r .\n");
            NodeId dest = NodeId.fromHex(node(r, 1));
            List<NodeId> source = List.of(NodeId.fromHex(node(r, 2)));
            try (Hg hg = Hg.open(r)) {
                for (NodeId bad : new NodeId[] {NodeId.fromHex("1".repeat(40)), NodeId.fromHex("0".repeat(40)),
                        NodeId.fromHex(node(r, 4))}) {
                    assertThatThrownBy(() -> hg.graft().setDestination(dest).setSources(source).setBase(bad).setUser(USER)
                            .setDate(WHEN).call()).isInstanceOfSatisfying(HgException.class,
                                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.UNKNOWN));
                }
                assertThat(count(r)).isEqualTo(5);
                for (NodeId good : new NodeId[] {NodeId.fromHex(node(r, 3))}) {
                    assertThat(hg.graft().setDestination(dest).setSources(source).setBase(good).setUser(USER).setDate(WHEN)
                            .setDryRun(true).call()).isNotNull();
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static java.util.Map<String, byte[]> snapshot(Path r) throws Exception {
        java.util.Map<String, byte[]> m = new java.util.TreeMap<>();
        try (var st = Files.walk(r.resolve(".hg"))) {
            for (Path f : (Iterable<Path>) st.filter(Files::isRegularFile)::iterator) {
                String rel = r.relativize(f).toString();
                if (!rel.contains("cache") && !rel.endsWith("/lock") && !rel.endsWith("/wlock")) {
                    m.put(rel, Files.readAllBytes(f));
                }
            }
        }
        return m;
    }

    /** M-5a: when the heap runs short the merge is rejected as RESOURCE and the repository is unchanged (a transaction in progress is rolled back); the application JVM stays alive. */
    @Test
    void 힙_부족_주입은_resource_거절이고_저장소는_그대로() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("v20oom");
        try {
            Path r = crissCross(work);
            for (String stage : new String[] {"plan", "write"}) {
                java.util.Map<String, byte[]> before = snapshot(r);
                MergeLander.injectHeapExhaustion = stage;
                try (Hg hg = Hg.open(r)) {
                    assertThatThrownBy(() -> hg.merge().setP1(NodeId.fromHex(node(r, 5))).setP2(NodeId.fromHex(node(r, 6))).setUser(USER)
                            .setMessage("m").setDate(WHEN).call()).as(stage).isInstanceOfSatisfying(HgException.class,
                                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.RESOURCE));
                } finally {
                    MergeLander.injectHeapExhaustion = null;
                }
                java.util.Map<String, byte[]> after = snapshot(r);
                assertThat(after.keySet()).as(stage + " 파일 집합(journal 이 남지 않음)").isEqualTo(before.keySet());
                for (var e : before.entrySet()) {
                    assertThat(after.get(e.getKey())).as(stage + " " + e.getKey()).isEqualTo(e.getValue());
                }
                assertThat(sh(r, "hg verify -q; echo rc=$?")).endsWith("rc=0");
            }
            // with injection off the same merge succeeds (no lock was left behind)
            try (Hg hg = Hg.open(r)) {
                assertThat(hg.merge().setP1(NodeId.fromHex(node(r, 5))).setP2(NodeId.fromHex(node(r, 6))).setUser(USER).setMessage("m").setDate(WHEN)
                        .call()).isNotNull();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /**
     * X-11 (D-22, intended difference): when the node to be created already exists but is hidden, the merge is rejected as {@code HIDDEN} and the repository is unchanged (also for a preview). In the same scene real hg's
     * {@code merge} followed by {@code commit} finishes without error (it succeeds by creating an invisible changeset).
     */
    @Test
    void 만들_node_가_hidden_이면_거절하고_hg_commit_은_성공한다() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("v20hid");
        try {
            Path r = Files.createDirectories(work.resolve("r"));
            sh(r, "hg init .\necho a > a; c base\necho b > b; c left\nat 0; echo c > c; c right\n"
                    + "HGUSER='t <t@x>' hg up -q 1; HGUSER='t <t@x>' hg merge -q 2; HGUSER='t <t@x>' hg commit -m m -d '0 0' >/dev/null\n"
                    + "hg up -q 0\n"
                    + "hg --config experimental.evolution.createmarkers=yes debugobsolete \"$(hg log -r tip -T '{node}')\" >/dev/null\n"
                    + "printf '[experimental]\\nevolution.createmarkers=yes\\n' > .hg/hgrc\n");
            assertThat(sh(r, "hg log -T '{rev} '")).as("hidden 이라 보이지 않음").isEqualTo("2 1 0");
            java.util.Map<String, byte[]> before = snapshot(r);
            for (boolean dry : new boolean[] {true, false}) {
                try (Hg hg = Hg.open(r)) {
                    assertThatThrownBy(() -> hg.merge().setP1(NodeId.fromHex(node(r, 1))).setP2(NodeId.fromHex(node(r, 2))).setUser(USER)
                            .setMessage("m").setDate(WHEN).setDryRun(dry).call()).isInstanceOfSatisfying(HgException.class,
                                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.HIDDEN));
                }
            }
            java.util.Map<String, byte[]> after = snapshot(r);
            assertThat(after.keySet()).isEqualTo(before.keySet());
            for (var e : before.entrySet()) {
                assertThat(after.get(e.getKey())).as(e.getKey()).isEqualTo(e.getValue());
            }
            // in the same scene hg does not reject
            assertThat(sh(r, "HGUSER='t <t@x>' hg up -q 1; HGUSER='t <t@x>' hg merge -q 2; HGUSER='t <t@x>' hg commit -m m -d '0 0'; echo rc=$?")).endsWith("rc=0");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /**
     * R3b2-34: a merge whose input manifest already has overlapping paths (file p and p/x; an old history made with {@code hg import --bypass}). Real hg 7.2 aborts the same scene's
     * in-memory merge (rebase) with {@code abort: error: 'p/x' conflicts with file 'p'} (a working-copy merge cannot use that history). This server instead returns a path conflict for path p when the result keeps the overlap,
     * and leaves the repository unchanged (S13 R-29, C-14).
     */
    @Test
    void 이미_겹친_경로를_가진_입력의_병합은_path_충돌이고_저장소는_그대로() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("v20ovl");
        try {
            Path r = Files.createDirectories(work.resolve("r"));
            sh(r, "hg init .\necho a > a; c base\n"
                    + "printf '# HG changeset patch\\n# User t\\n# Date 0 0\\noverlap\\ndiff --git a/p b/p\\nnew file mode 100644\\n--- /dev/null\\n+++ b/p\\n@@ -0,0 +1,1 @@\\n+file p\\n"
                    + "diff --git a/p/x b/p/x\\nnew file mode 100644\\n--- /dev/null\\n+++ b/p/x\\n@@ -0,0 +1,1 @@\\n+file px\\n' > ov.patch\n"
                    + "hg import --bypass ov.patch >/dev/null\n"
                    + "mk() { printf '# HG changeset patch\\n# User t\\n# Date 0 0\\n%s\\ndiff --git a/%s b/%s\\n--- a/%s\\n+++ b/%s\\n@@ -1,1 +1,1 @@\\n-%s\\n+%s\\n' \"$1\" \"$2\" \"$2\" \"$2\" \"$2\" \"$3\" \"$4\" > $1.patch; }\n"
                    + "mk left a a a-left; mk right p/x 'file px' px-right\n"
                    + "hg debugsetparents 1; hg import --bypass left.patch >/dev/null\n"
                    + "hg debugsetparents 1; hg import --bypass right.patch >/dev/null\nhg debugsetparents 0\nrm -f ov.patch left.patch right.patch\n");
            assertThat(sh(r, "hg log -T '{rev}:{files} '")).isEqualTo("3:p/x 2:a 1:p p/x 0:a");
            java.util.Map<String, byte[]> before = snapshot(r);
            try (Hg hg = Hg.open(r)) {
                var out = hg.merge().setP1(NodeId.fromHex(node(r, 2))).setP2(NodeId.fromHex(node(r, 3))).setUser(USER).setMessage("m").setDate(WHEN)
                        .setDryRun(true).call();
                assertThat(out).isInstanceOf(io.github.search5.hg4j.model.MergeOutcome.Conflicted.class);
                var conflicts = ((io.github.search5.hg4j.model.MergeOutcome.Conflicted) out).files();
                assertThat(conflicts).extracting(c -> c.path()).contains("p");
            }
            assertThat(snapshot(r).keySet()).isEqualTo(before.keySet());
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /**
     * {@code phases.new-commit=internal}: real hg 7.2 accepts it in an internal-phase repository but dies with an exception in an ordinary one,
     * whereas this server rejects it with {@code CONFIG} in both (S10 B-8, an intended difference). The repository is unchanged.
     */
    @Test
    void phases_new_commit_internal_은_config_로_거절한다() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("v20int");
        try {
            for (String init : new String[] {"hg init .", "hg init --config format.use-internal-phase=yes ."}) {
                for (String value : new String[] {"internal", "archived"}) {
                    Path r = Files.createDirectories(work.resolve("r" + Math.abs((init + value).hashCode())));
                    sh(r, init + "\necho a > a; c base\necho b > b; c left\nat 0; echo c > c; c right\n");
                    Files.writeString(r.resolve(".hg/hgrc"), "[phases]\nnew-commit=" + value + "\n");
                    java.util.Map<String, byte[]> before = snapshot(r);
                    try (Hg hg = Hg.open(r)) {
                        assertThatThrownBy(() -> hg.merge().setP1(NodeId.fromHex(node(r, 1))).setP2(NodeId.fromHex(node(r, 2))).setUser(USER)
                                .setMessage("m").setDate(WHEN).call()).as(init + " " + value).isInstanceOfSatisfying(HgException.class,
                                        e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONFIG));
                    }
                    assertThat(snapshot(r).keySet()).isEqualTo(before.keySet());
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /**
     * S13 A-14b: a revision-number-shaped value that is out of range continues to be resolved as a name (tag) and a hex prefix, while an in-range number wins as a number. {@code tip} and
     * {@code .} do not refer to a tag of the same text.
     */
    @Test
    void preferancestor_범위_밖_번호_모양은_태그와_접두로_풀린다() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("v20pn");
        try {
            Path r = null;
            String big = null;
            String digits = null;
            // searches, varying the commit date, for a repository where the higher lowest common ancestor's node starts with two digits greater than the revision count (7)
            for (int date = 1; digits == null && date < 60; date++) {
                r = crissCross(Files.createDirectories(work.resolve("d" + date)));
                sh(r, "at 0; sed -i 's/line 3/BB/' a; echo B > kB; hg commit -A -m B2 -d '" + date + " 0' >/dev/null\n"
                        + "at 1; mrg 7 X1\nat 7; mrg 1 Y1\nat 8; echo o > ko; c O1\nat 9; echo p > kp; c T1");
                String a = node(r, 1);
                String b = node(r, 7);
                big = a.compareTo(b) < 0 ? b : a;
                digits = big.substring(0, 2).matches("[2-9][0-9]") ? big.substring(0, 2) : null;
            }
            assertThat(digits).isNotNull();
            Files.writeString(r.resolve(".hg/localtags"), big + " 99\n" + big + " -50\n" + big + " 3\n" + big + " tip\n" + big + " .\n");
            for (String v : new String[] {"99", "-50", digits, "3", "tip", "."}) {
                String hg = baseOf(r, v, 10, 11);
                assertThat(ourBaseOf(r, v, 10, 11)).as("값 [" + v + "]").startsWith(hg);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

}
