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

import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.GraftCommand;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.model.GraftOutcome;
import io.github.search5.hg4j.model.RawChangeset;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S13 2026-12-13 supplement (GX-1~GX-12, RT-GX-1~21): {@code graft().addExtra} adds application extras to every new changeset.
 * Expected nodes are those of a Mercurial 7.2 graft with the same extras (spec vectors observed-graft-extra.txt).
 */
@SuppressWarnings("try")
class GraftExtraTest {
    private static final HgUser USER = new HgUser("t <t@x>");

    private static OffsetDateTime at(long sec) {
        return OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC).plusSeconds(sec);
    }

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static NodeId put(Hg hg, ParentSpec p, String msg, long t, String path, String text, String branch, Map<String, byte[]> extra)
            throws Exception {
        var c = hg.commit().setParent(p).setUser(USER).setMessage(msg).setDate(at(t)).setAllowEmpty(true)
                .addChange(new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null));
        if (branch != null) {
            c.setBranch(new BranchName(branch));
        }
        for (var e : extra.entrySet()) {
            c.addExtra(e.getKey(), e.getValue());
        }
        return c.call().node();
    }

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** The p3 scene: c0 base, D = c1 (file b), S1 topic=t1 (file x), S2 (file y), S3 (file b2). */
    private record Scene(Hg hg, Path dir, NodeId c0, NodeId d, NodeId s1, NodeId s2, NodeId s3) {}

    private static Scene scene(String name) throws Exception {
        Path dir = SafeFiles.newTempDir(name).resolve("r");
        Hg hg = Hg.init().setDirectory(dir).setOptions(options()).call();
        NodeId c0 = put(hg, new ParentSpec.Root(), "base", 0, "a", "a\n", null, Map.of());
        NodeId d = put(hg, new ParentSpec.Node(c0), "dest", 1, "b", "b\n", null, Map.of());
        NodeId s1 = put(hg, new ParentSpec.Node(c0), "s1", 2, "x", "x\n", null, Map.of("topic", b("t1")));
        NodeId s2 = put(hg, new ParentSpec.Node(s1), "s2", 3, "y", "y\n", null, Map.of());
        NodeId s3 = put(hg, new ParentSpec.Node(s2), "s3", 4, "b2", "b\n", null, Map.of());
        return new Scene(hg, dir, c0, d, s1, s2, s3);
    }

    private static GraftCommand graft(Scene s, List<NodeId> src, Consumer<GraftCommand> more) {
        GraftCommand g = s.hg.graft().setDestination(s.d).setSources(src);
        more.accept(g);
        return g;
    }

    private static GraftCommand plain(Scene s, NodeId src, long when, Consumer<GraftCommand> more) {
        return graft(s, List.of(src), g -> {
            g.setDate(at(when));
            more.accept(g);
        });
    }

    private static List<String> nodes(GraftOutcome o) {
        List<String> out = new ArrayList<>();
        for (var st : ((GraftOutcome.Applied) o).steps()) {
            out.add(st.result().toHex());
        }
        return out;
    }

    private static RawChangeset raw(Hg hg, NodeId n) throws Exception {
        try (var cur = hg.log().setStart(n).setIncludeRaw(true).call()) {
            return cur.iterator().next().raw();
        }
    }

    private static Map<String, byte[]> extras(Hg hg, NodeId n) throws Exception {
        return raw(hg, n).extra();
    }

    private static void kind(org.assertj.core.api.ThrowableAssert.ThrowingCallable c, HgErrorKind k, String what) {
        assertThatThrownBy(c).as(what).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).as(what).isEqualTo(k));
    }

    private static String snap(Scene s) throws Exception {
        return MergePublicApiTest.snapshot(s.dir);
    }

    @Test
    void fixtureNodesMatchTheSpecScene() throws Exception {
        Scene s = scene("gxfix");
        try (Hg hg = s.hg) {
            assertThat(s.c0.toHex()).startsWith("d390ea8a9550");
            assertThat(s.d.toHex()).startsWith("175d7466f0be");
            assertThat(s.s1.toHex()).startsWith("52f820c8d478");
            assertThat(s.s2.toHex()).startsWith("9dd7753063ff");
            assertThat(s.s3.toHex()).startsWith("2140b48a7884");
        }
    }

    @Test
    void RT_GX_1_2_6_topicIsAddedAndSourceExtraIsNotCarried() throws Exception {
        Scene s = scene("gx1");
        try (Hg hg = s.hg) {
            var o = plain(s, s.s1, 9, g -> g.addExtra("topic", b("t2"))).call();
            String n = nodes(o).get(0);
            assertThat(n).isEqualTo("8d4537368072450f0662149562f4fafcf60b85b9");
            Map<String, byte[]> ex = extras(hg, NodeId.fromHex(n));
            assertThat(ex.keySet()).containsExactly("source", "topic");
            assertThat(ex.get("source")).isEqualTo(b(s.s1.toHex()));
            assertThat(ex.get("topic")).isEqualTo(b("t2"));
        }
        s = scene("gx2");
        try (Hg hg = s.hg) {
            var o = plain(s, s.s1, 9, g -> { }).call();
            String n = nodes(o).get(0);
            assertThat(n).isEqualTo("0a307e10d9eae5201521bc0f4483446a5f0b4b9d");
            assertThat(extras(hg, NodeId.fromHex(n)).keySet()).containsExactly("source");
        }
        s = scene("gx6");
        try (Hg hg = s.hg) {
            assertThat(nodes(plain(s, s.s1, 9, g -> g.addExtra("topic", b("t1"))).call()).get(0))
                    .isEqualTo("59485da484330394704926e9b917ee61bd91c914");
        }
    }

    @Test
    void RT_GX_3_orderOfItemsDoesNotMatter() throws Exception {
        for (boolean rev : new boolean[] {false, true}) {
            Scene s = scene("gx3" + rev);
            try (Hg hg = s.hg) {
                var o = plain(s, s.s1, 9, g -> {
                    if (rev) {
                        g.addExtra("zz", b("1")).addExtra("topic", b("t2"));
                    } else {
                        g.addExtra("topic", b("t2")).addExtra("zz", b("1"));
                    }
                }).call();
                assertThat(nodes(o)).containsExactly("29b8c942572d68bfad82110bbdcfd9f4caaf332f");
            }
        }
    }

    private static final List<String> RT4 = List.of("ae768568a4346c13623d01899efc04bc2ca8c34a",
            "4ec18a35df5a1b8dbcb060a62fd4ce4f7b196cdf", "b32d71c1791e79c54a633a29553906956052b755");

    @Test
    void RT_GX_4_5_everyNewChangesetGetsItAndDryRunPredictsTheNodes() throws Exception {
        Scene s = scene("gx4");
        try (Hg hg = s.hg) {
            String before = snap(s);
            List<NodeId> src = List.of(s.s1, s.s2, s.s3);
            var dry = graft(s, src, g -> g.addExtra("topic", b("t2")).setDryRun(true)).call();
            assertThat(nodes(dry)).isEqualTo(RT4);
            assertThat(snap(s)).isEqualTo(before);
            var o = graft(s, src, g -> g.addExtra("topic", b("t2"))).call();
            assertThat(nodes(o)).isEqualTo(RT4);
            List<NodeId> srcs = List.of(s.s1, s.s2, s.s3);
            for (int i = 0; i < 3; i++) {
                Map<String, byte[]> ex = extras(hg, NodeId.fromHex(RT4.get(i)));
                assertThat(ex.get("topic")).isEqualTo(b("t2"));
                assertThat(ex.get("source")).isEqualTo(b(srcs.get(i).toHex()));
            }
        }
    }

    @Test
    void RT_GX_7_lastValueWins() throws Exception {
        Scene s = scene("gx7a");
        try (Hg hg = s.hg) {
            assertThat(nodes(plain(s, s.s1, 9, g -> g.addExtra("topic", b("t1")).addExtra("topic", b("t2"))).call()).get(0))
                    .isEqualTo("8d4537368072450f0662149562f4fafcf60b85b9");
        }
        s = scene("gx7b");
        try (Hg hg = s.hg) {
            assertThat(nodes(plain(s, s.s1, 9, g -> g.addExtra("topic", b("t2")).addExtra("topic", b("t1"))).call()).get(0))
                    .isEqualTo("59485da484330394704926e9b917ee61bd91c914");
        }
    }

    @Test
    void RT_GX_8_9_emptyAndAwkwardValuesRoundTrip() throws Exception {
        Scene s = scene("gx8");
        try (Hg hg = s.hg) {
            assertThat(nodes(plain(s, s.s1, 9, g -> g.addExtra("topic", new byte[0])).call()).get(0))
                    .isEqualTo("00d73cde48cbf6d37a4a34877ecb7355e3037084");
        }
        s = scene("gx9");
        try (Hg hg = s.hg) {
            byte[] v = b("a:b\\y");
            assertThat(v).hasSize(5);
            String n = nodes(plain(s, s.s1, 9, g -> g.addExtra("topic", v)).call()).get(0);
            assertThat(n).isEqualTo("88ef1463997dc563da75ffa45f8e21d1d0c2a9bf");
            assertThat(extras(hg, NodeId.fromHex(n)).get("topic")).isEqualTo(v);
        }
    }

    @Test
    void RT_GX_10_11_invalidAndReservedKeysAreRefusedForRunAndDryRun() throws Exception {
        Scene s = scene("gx10");
        try (Hg hg = s.hg) {
            String before = snap(s);
            String[][] keys = {{"", "empty"}, {"branch", "branch"}, {"close", "close"}, {"a:b", "colon"}, {"a\0b", "nul key"},
                {"a\nb", "newline key"}, {"a\ud800b", "surrogate key"}, {"source", "source"},
                {"intermediate-source", "intermediate-source"}};
            for (boolean dry : new boolean[] {false, true}) {
                for (String[] k : keys) {
                    kind(() -> plain(s, s.s1, 9, g -> g.addExtra(k[0], b("v")).setDryRun(dry)).call(), HgErrorKind.EXTRA,
                            k[1] + " dry=" + dry);
                }
                kind(() -> plain(s, s.s1, 9, g -> g.addExtra("k", new byte[] {1, 0, 2}).setDryRun(dry)).call(), HgErrorKind.EXTRA,
                        "nul value dry=" + dry);
            }
            assertThat(snap(s)).isEqualTo(before);
        }
    }

    @Test
    void RT_GX_12_onlyTheFinalItemIsValidated() throws Exception {
        Scene s = scene("gx12");
        try (Hg hg = s.hg) {
            assertThat(nodes(plain(s, s.s1, 9, g -> g.addExtra("topic", new byte[] {0}).addExtra("topic", b("t2"))).call()).get(0))
                    .isEqualTo("8d4537368072450f0662149562f4fafcf60b85b9");
        }
        Scene s2 = scene("gx12b");
        try (Hg hg = s2.hg) {
            String before = snap(s2);
            kind(() -> plain(s2, s2.s1, 9, g -> g.addExtra("topic", b("t2")).addExtra("topic", new byte[] {0})).call(), HgErrorKind.EXTRA,
                    "last is invalid");
            assertThat(snap(s2)).isEqualTo(before);
        }
    }

    @Test
    void RT_GX_13_valueIsCopiedWhenGiven() throws Exception {
        Scene s = scene("gx13");
        try (Hg hg = s.hg) {
            byte[] arr = b("t2");
            GraftCommand g = plain(s, s.s1, 9, c -> c.addExtra("topic", arr));
            arr[0] = 'X';
            String n = nodes(g.call()).get(0);
            assertThat(n).isEqualTo("8d4537368072450f0662149562f4fafcf60b85b9");
            assertThat(extras(hg, NodeId.fromHex(n)).get("topic")).isEqualTo(b("t2"));
        }
    }

    @Test
    void RT_GX_14_extraIsCheckedBeforeEmptyAndNoChange() throws Exception {
        Scene s = scene("gx14");
        try (Hg hg = s.hg) {
            String before = snap(s);
            kind(() -> graft(s, List.of(), g -> g.addExtra("", b("v"))).call(), HgErrorKind.EXTRA, "empty list");
            kind(() -> graft(s, List.of(s.c0), g -> g.addExtra("", b("v"))).call(), HgErrorKind.EXTRA, "all ancestors");
            kind(() -> graft(s, List.of(), g -> g.addExtra("", b("v")).setDryRun(true)).call(), HgErrorKind.EXTRA, "empty list dry");
            kind(() -> graft(s, List.of(s.c0), g -> g.addExtra("", b("v")).setDryRun(true)).call(), HgErrorKind.EXTRA, "ancestors dry");
            kind(() -> graft(s, List.of(), g -> g.addExtra("topic", b("v"))).call(), HgErrorKind.EMPTY, "valid empty");
            assertThat(graft(s, List.of(s.c0), g -> g.addExtra("topic", b("v"))).call()).isInstanceOf(GraftOutcome.NoChange.class);
            assertThat(snap(s)).isEqualTo(before);
        }
    }

    /** The p4 scene: c0 base, c1 dest with x, S1' (x), S2' (y), S3' (w, branch feat), c5 empty on dbranch under c1. */
    private record Scene4(Hg hg, Path dir, NodeId c1, NodeId s1, NodeId s2, NodeId s3, NodeId c5) {}

    private static Scene4 scene4(String name) throws Exception {
        Path dir = SafeFiles.newTempDir(name).resolve("r");
        Hg hg = Hg.init().setDirectory(dir).setOptions(options()).call();
        NodeId c0 = put(hg, new ParentSpec.Root(), "base", 0, "a", "a\n", null, Map.of());
        NodeId c1 = put(hg, new ParentSpec.Node(c0), "dest-has-x", 1, "x", "x\n", null, Map.of());
        NodeId s1 = put(hg, new ParentSpec.Node(c0), "s1", 2, "x", "x\n", null, Map.of());
        NodeId s2 = put(hg, new ParentSpec.Node(s1), "s2", 3, "y", "y\n", null, Map.of());
        NodeId s3 = put(hg, new ParentSpec.Node(s2), "s3", 4, "w", "w\n", "feat", Map.of());
        NodeId c5 = hg.commit().setParent(new ParentSpec.Node(c1)).setUser(USER).setMessage("new branch").setDate(at(5))
                .setAllowEmpty(true).setBranch(new BranchName("dbranch")).call().node();
        return new Scene4(hg, dir, c1, s1, s2, s3, c5);
    }

    @Test
    void RT_GX_15_emptyResultsAndForeignBranchStillGetTheExtra() throws Exception {
        Scene4 s = scene4("gx15");
        try (Hg hg = s.hg) {
            assertThat(s.c1.toHex()).isNotEmpty();
            var o = hg.graft().setDestination(s.c5).setSources(List.of(s.s1, s.s2, s.s3)).addExtra("topic", b("t2")).call();
            assertThat(nodes(o)).containsExactly("14a39b39f809380e0f1fc3bb5daa0b0dde71b7a3",
                    "071769a31f73bca6afd38bc7591222ce9302287a", "c98b1b31ffd20c6f1da70fcaadb4566b1084470c");
            for (String n : nodes(o)) {
                RawChangeset r = raw(hg, NodeId.fromHex(n));
                assertThat(r.extra().get("topic")).isEqualTo(b("t2"));
                assertThat(r.branch()).isEqualTo(b("dbranch"));
            }
            var first = (GraftOutcome.Applied) o;
            assertThat(first.steps().get(0).emptyResult()).isTrue();
        }
    }

    @Test
    void RT_GX_16_skippedEmptySourceMakesNoChangesetAndTheRestGetsTheExtra() throws Exception {
        Path dir = SafeFiles.newTempDir("gx16").resolve("r");
        try (Hg hg = Hg.init().setDirectory(dir).setOptions(options()).call()) {
            NodeId c0 = put(hg, new ParentSpec.Root(), "base", 0, "a", "a\n", null, Map.of());
            NodeId c1 = put(hg, new ParentSpec.Node(c0), "dest-has-x", 1, "x", "x\n", null, Map.of());
            NodeId s1 = put(hg, new ParentSpec.Node(c0), "s1", 2, "x", "x\n", null, Map.of());
            NodeId s2 = put(hg, new ParentSpec.Node(s1), "s2", 3, "y", "y\n", null, Map.of());
            assertThat(c1.toHex()).startsWith("eeed388e179b");
            assertThat(s1.toHex()).startsWith("cb05036d90b0");
            assertThat(s2.toHex()).startsWith("9cfec714175a");
            var o = hg.graft().setDestination(c1).setSources(List.of(s1, s2)).setSkipEmpty(true).addExtra("topic", b("t2")).call();
            assertThat(nodes(o)).containsExactly("9686822eac0e57e03d52c2463db0d02c6dcea6f1");
            assertThat(((GraftOutcome.Applied) o).steps()).hasSize(1);
            Map<String, byte[]> ex = extras(hg, NodeId.fromHex("9686822eac0e57e03d52c2463db0d02c6dcea6f1"));
            assertThat(ex.get("source")).isEqualTo(b(s2.toHex()));
            assertThat(ex.get("topic")).isEqualTo(b("t2"));
        }
    }

    @Test
    void RT_GX_17_sameRequestTwiceReusesTheChangeset() throws Exception {
        Scene4 s = scene4("gx17");
        try (Hg hg = s.hg) {
            var a = (GraftOutcome.Applied) hg.graft().setDestination(s.c5).setSources(List.of(s.s2)).setDate(at(9))
                    .addExtra("topic", b("t2")).call();
            assertThat(a.steps().get(0).result().toHex()).isEqualTo("9cdf6641ea9f5a9f57c1ca42b9d0d9cbea629615");
            var again = (GraftOutcome.Applied) hg.graft().setDestination(s.c5).setSources(List.of(s.s2)).setDate(at(9))
                    .addExtra("topic", b("t2")).call();
            assertThat(again.steps().get(0).result().toHex()).isEqualTo("9cdf6641ea9f5a9f57c1ca42b9d0d9cbea629615");
            assertThat(again.steps().get(0).alreadyExisted()).isTrue();
            var other = (GraftOutcome.Applied) hg.graft().setDestination(s.c5).setSources(List.of(s.s2)).setDate(at(9))
                    .addExtra("topic", b("t3")).call();
            assertThat(other.steps().get(0).result().toHex()).isEqualTo("335f4eb7663f2fb133b3b7e44e9c500d42f8d7d4");
            assertThat(other.steps().get(0).alreadyExisted()).isFalse();
        }
    }

    @Test
    void RT_GX_18_conflictInTheSecondSourceLeavesNothing() throws Exception {
        Path dir = SafeFiles.newTempDir("gx18").resolve("r");
        try (Hg hg = Hg.init().setDirectory(dir).setOptions(options()).call()) {
            NodeId c0 = put(hg, new ParentSpec.Root(), "base", 0, "a", "1\n2\n3\n", null, Map.of());
            NodeId d = put(hg, new ParentSpec.Node(c0), "dest", 1, "a", "D\n2\n3\n", null, Map.of());
            NodeId s1 = put(hg, new ParentSpec.Node(c0), "s1", 2, "x", "x\n", null, Map.of());
            NodeId s2 = put(hg, new ParentSpec.Node(s1), "s2", 3, "a", "S\n2\n3\n", null, Map.of());
            String before = MergePublicApiTest.snapshot(dir);
            var o = hg.graft().setDestination(d).setSources(List.of(s1, s2)).addExtra("topic", b("t2")).call();
            assertThat(o).isInstanceOf(GraftOutcome.Conflicted.class);
            assertThat(MergePublicApiTest.snapshot(dir)).isEqualTo(before);
        }
    }

    @Test
    void RT_GX_19_otherCommandsStillAcceptTheSourceKey() throws Exception {
        Scene s = scene("gx19");
        try (Hg hg = s.hg) {
            NodeId c = hg.commit().setParent(new ParentSpec.Node(s.d)).setUser(USER).setMessage("m").setDate(at(9))
                    .setAllowEmpty(true).addExtra("source", b("zz")).call().node();
            assertThat(extras(hg, c).get("source")).isEqualTo(b("zz"));
            var m = hg.merge().setP1(s.d).setP2(s.s1).setUser(USER).setMessage("m").setDate(at(9)).addExtra("source", b("zz"))
                    .addExtra("intermediate-source", b("q")).call();
            assertThat(m).isInstanceOf(io.github.search5.hg4j.model.MergeOutcome.Created.class);
            var q = hg.squash().setP1(s.d).setP2(s.s2).setUser(USER).setMessage("m").setDate(at(9)).addExtra("source", b("zz")).call();
            assertThat(q).isInstanceOf(io.github.search5.hg4j.model.MergeOutcome.Created.class);
        }
    }

    @Test
    void RT_GX_20_nullKeyOrValueIsANullPointerException() throws Exception {
        Scene s = scene("gx20");
        try (Hg hg = s.hg) {
            String before = snap(s);
            assertThatThrownBy(() -> plain(s, s.s1, 9, g -> g.addExtra(null, b("v"))).call()).isInstanceOf(NullPointerException.class);
            assertThatThrownBy(() -> plain(s, s.s1, 9, g -> g.addExtra("k", null)).call()).isInstanceOf(NullPointerException.class);
            assertThat(snap(s)).isEqualTo(before);
        }
    }

    @Test
    void RT_GX_21_docsDescribeTheApplicationExtras() throws Exception {
        String api = Files.readString(Path.of("src/main/java/io/github/search5/hg4j/api/GraftCommand.java"));
        String manual = Files.readString(Path.of("manual/docs/merging.md"));
        assertThat(api).contains("addExtra").doesNotContain("only the extras {@code source} and {@code intermediate-source} are kept");
        assertThat(manual).contains("addExtra").doesNotContain("only the extras source and intermediate-source are kept")
                .doesNotContain("only the extras `source` and `intermediate-source` are kept");
        assertThat(manual).contains("intermediate-source");
        
    }
}
