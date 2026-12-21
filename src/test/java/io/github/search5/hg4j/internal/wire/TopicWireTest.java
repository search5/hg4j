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

import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.TopicRepo;
import io.github.search5.hg4j.internal.query.TopicHeads;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S17 U7: the topic list command (RT-23 to RT-28, RT-32, RT-62, RT-63). The expected values were observed on real hg 7.2 and are
 * written into the tests; the repositories are built with real hg.
 */
class TopicWireTest {
    private Path work;
    private TopicRepo repo;
    private WireFixture fx;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        work = SafeFiles.newTempDir("s17topic-");
        repo = new TopicRepo(work.resolve("r"));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (fx != null) {
            fx.close();
        } else {
            SafeFiles.deleteTree(work);
        }
    }

    private WireFixture open(boolean topics) throws Exception {
        if (fx == null) {
            fx = WireFixture.over(work, repo.dir, "");
        } else {
            fx.reopen();
        }
        fx.options.push.topicSupport = topics;
        return fx;
    }

    private String lines() throws Exception {
        return repo.named(open(true).text(fx.http("branchmaptns"))).replace("\n", " | ");
    }

    private String tns() throws Exception {
        return repo.named(fx.text(fx.http("tns_heads", "namespaces", "2a")).strip());
    }

    private String heads() throws Exception {
        return repo.named(fx.text(fx.http("heads")).strip());
    }

    @Test
    void offMeansNoWordsAndUnknownCommands() throws Exception { // RT-23
        WireFixture f = open(false);
        String caps = f.text(f.http("capabilities"));
        assertThat(caps).doesNotContain("topics").doesNotContain("ext-topics");
        assertThat(f.http("branchmaptns").kind()).isEqualTo("unknown");
        assertThat(f.http("tns_heads", "namespaces", "2a").kind()).isEqualTo("unknown");
        // a batch with tns_heads is refused as a whole
        assertThat(f.http("batch", "cmds", "tns_heads namespaces=2a").kind()).isEqualTo("fail");
    }

    @Test
    void theAdvertisementOnAnEmptyAndAPublishingRepository() throws Exception { // RT-24
        for (boolean evo : new boolean[] {false, true}) {
            WireFixture f = open(true);
            f.options.push.evolutionExchange = evo;
            List<String> words = Arrays.asList(f.text(f.http("capabilities")).strip().split(" "));
            assertThat(words).contains("topics", "topics-namespaces", "ext-topics-tns-heads", "ext-topics-publish=all");
            assertThat(words).noneMatch(w -> w.startsWith("_exttopics") || w.startsWith("_evoext") || w.startsWith("evoext")
                    || w.equals("ext-topics-publish=auto"));
        }
        java.nio.file.Files.writeString(repo.dir.resolve(".hg/hgrc"), "[phases]\npublish = false\n");
        WireFixture g = open(true);
        assertThat(g.text(g.http("capabilities"))).contains("ext-topics-publish=none").doesNotContain("ext-topics-publish=all");
    }

    @Test
    void theLineOrderMixesNamedAndBareGroups() throws Exception { // RT-25 X1
        repo.commit("bbb1", "r", null, "bbb");
        repo.commit("Z", "r", "Z", null);
        repo.commit("aaa1", "r", null, "aaa");
        repo.commit("A", "r", "A", null);
        assertThat(lines()).isEqualTo("default r | bbb bbb1 | default//Z Z | aaa aaa1 | default//A A");
        assertThat(tns()).isEqualTo("A aaa1 Z bbb1");
        assertThat(heads()).isEqualTo("A aaa1 Z bbb1");
        // no final newline in branchmaptns
        assertThat(fx.text(fx.http("branchmaptns"))).doesNotEndWith("\n");
        // the answer of tns_heads ends with one newline
        assertThat(fx.text(fx.http("tns_heads", "namespaces", "2a"))).endsWith("\n").doesNotEndWith("\n\n");
    }

    @Test
    void namesAreEncodedAndOrderedBySmallestMember() throws Exception { // RT-25 X2
        repo.commit("Z", "r", "Z", null);
        repo.commit("A", "r", "A", null);
        repo.commit("tdash", "r", "t-b", null);
        repo.commit("teq", "r", "t=b", null);
        repo.commit("zed1", "r", null, "zed");
        repo.commit("alpha1", "r", null, "alpha");
        repo.commit("aeq", "r", null, "a=b");
        repo.commit("adash", "r", null, "a-b");
        assertThat(lines()).isEqualTo("default r | default//Z Z | default//A A | default//t-b tdash | default//t%3Db teq | zed zed1"
                + " | alpha alpha1 | a%3Db aeq | a-b adash");
        assertThat(tns()).isEqualTo("adash aeq alpha1 zed1 teq tdash A Z");
    }

    @Test
    void aGroupSitsWhereItsSmallestMemberIs() throws Exception { // RT-25 X3
        repo.commit("A1", "r", "A", null);
        repo.commit("B1", "r", "B", null);
        repo.commit("A2", "A1", "A", null);
        assertThat(lines()).isEqualTo("default r | default//A A2 | default//B B1");
        assertThat(tns()).isEqualTo("A2 B1");
    }

    @Test
    void hiddenAndSecretMembersDoNotMoveTheLine() throws Exception { // RT-63 S0, S1, S2
        repo.commit("a1", "r", "A", null);
        repo.commit("b1", "r", "B", null);
        repo.commit("a2", "r", "A", null);
        assertThat(lines()).isEqualTo("default r | default//A a1 a2 | default//B b1");
        assertThat(tns()).isEqualTo("a2 b1 a1");
        repo.prune("a1");
        assertThat(lines()).isEqualTo("default r | default//B b1 | default//A a2");
        assertThat(tns()).isEqualTo("a2 b1");
        fx.close();
        fx = null;
    }

    @Test
    void aSecretMemberDoesNotMoveTheLine() throws Exception { // RT-63 S2
        repo.commit("a1", "r", "A", null);
        repo.commit("b1", "r", "B", null);
        repo.commit("a2", "r", "A", null);
        repo.secret("a1");
        assertThat(lines()).isEqualTo("default r | default//B b1 | default//A a2");
        assertThat(tns()).isEqualTo("a2 b1");
    }

    @Test
    void theBareGroupAndItsHiddenOrSecretFirstMember() throws Exception { // RT-63 S3, S4, S5
        repo.commit("x1", "r", null, null);
        repo.commit("b1", "r", "B", null);
        repo.commit("x2", "r", null, null);
        assertThat(lines()).isEqualTo("default x1 x2 | default//B b1");
        repo.prune("x1");
        assertThat(lines()).isEqualTo("default x2 | default//B b1");
        assertThat(tns()).isEqualTo("x2 b1");
    }

    @Test
    void anObsoleteButVisibleChangesetIsNotAMember() throws Exception { // RT-63 S6, S6b
        repo.commit("a1", "r", "A", null);
        repo.commit("b1", "r", "B", null);
        repo.commit("a2", "r", "A", null);
        repo.commit("c1", "a1", null, null);
        assertThat(lines()).isEqualTo("default c1 | default//A a1 a2 | default//B b1");
        assertThat(tns()).isEqualTo("c1 a2 b1");
        repo.prune("a1");
        assertThat(lines()).isEqualTo("default c1 | default//B b1 | default//A a2");
        assertThat(tns()).isEqualTo("c1 a2 b1");
    }

    @Test
    void aDescendantThroughAnotherGroupHidesTheHead() throws Exception { // RT-63 S6 (r is no head of the bare group)
        repo.commit("a1", "r", "A", null);
        repo.commit("c1", "a1", null, null);
        assertThat(lines()).isEqualTo("default c1 | default//A a1");
    }

    @Test
    void theSameTopicOnTwoBranchesIsTwoGroups() throws Exception { // RT-26
        repo.commit("a1", "r", "A", null);
        repo.commit("f1", "r", "A", "feat");
        assertThat(lines()).isEqualTo("default r | default//A a1 | feat//A f1");
    }

    @Test
    void aPublicChangesetLeavesItsTopicGroup() throws Exception { // RT-26
        repo.commit("c1", "r", "B", null);
        repo.hg("phase", "-p", "-r", repo.node("c1"));
        assertThat(lines()).isEqualTo("default c1");
    }

    @Test
    void aPrunedWorkingDirectoryParentKeepsAllThreeAnswersEqual() throws Exception { // RT-26 S7
        repo.commit("a1", "r", "A", null);
        repo.commit("b1", "r", "B", null);
        repo.hg("update", "-q", "-C", repo.node("b1"));
        repo.prune("b1");
        open(true);
        String map = repo.named(fx.text(fx.http("branchmaptns")));
        java.util.Set<String> inMap = new java.util.TreeSet<>(Arrays.asList(map.replace("\n", " ").split(" ")));
        inMap.removeIf(w -> w.contains("default"));
        java.util.Set<String> tns = new java.util.TreeSet<>(Arrays.asList(tns().split(" ")));
        java.util.Set<String> hds = new java.util.TreeSet<>(Arrays.asList(heads().split(" ")));
        inMap.remove("r");
        assertThat(inMap).isEqualTo(tns).isEqualTo(hds);
    }

    @Test
    void encodingOfOddNames() { // RT-27
        String[][] cases = {{"sp ace", "sp%20ace"}, {"sl/ash", "sl/ash"}, {"co:lon", "co%3Alon"}, {"pc%t", "pc%25t"},
            {"ünï", "%C3%BCn%C3%AF"}, {"a\nb", "a%0Ab"}, {"x=y", "x%3Dy"}, {"a\tb", "a%09b"}, {".", "."},
            {"a,b", "a%2Cb"}, {"a;b", "a%3Bb"}, {"a+b", "a%2Bb"}, {"*", "%2A"}, {"dsl//ash", "dsl%2F%2Fash"},
            {"/lead", "%2Flead"}, {"trail/", "trail%2F"}, {"a/b//c", "a/b%2F%2Fc"}};
        for (String[] c : cases) {
            assertThat(TopicHeads.encodeName(c[0].getBytes(StandardCharsets.UTF_8))).as(c[0]).isEqualTo(c[1]);
        }
    }

    @Test
    void aDoubleSlashTopicNeverLooksLikeABoundary() throws Exception { // RT-27
        repo.commit("t1", "r", "dsl//ash", null);
        assertThat(lines()).isEqualTo("default r | default//dsl%2F%2Fash t1");
    }

    @Test
    void tnsHeadsInABatchMixesWithKnownAndBranchmaptnsIsRefused() throws Exception { // RT-28
        repo.commit("a1", "r", "A", null);
        WireFixture f = open(true);
        String known = repo.node("a1");
        String got = f.text(f.http("batch", "cmds", "tns_heads namespaces=2a;known nodes=" + known));
        String[] two = got.split(";");
        assertThat(two).hasSize(2);
        assertThat(repo.named(two[0].strip())).isEqualTo("a1");
        assertThat(two[1]).isEqualTo("1");
        assertThat(f.http("batch", "cmds", "branchmaptns").kind()).isEqualTo("fail");
        // the same answers in any order
        String a = f.text(f.http("branchmaptns"));
        f.http("listkeys", "namespace", "phases");
        f.http("tns_heads", "namespaces", "2a");
        assertThat(f.text(f.http("branchmaptns"))).isEqualTo(a);
    }

    @Test
    void tnsHeadsTakesOnlyAStar() throws Exception { // RT-62
        repo.commit("a1", "r", "A", null);
        WireFixture f = open(true);
        String star = f.text(f.http("tns_heads", "namespaces", "2a"));
        assertThat(f.text(f.http("tns_heads", "namespaces", "2A"))).isEqualTo(star);
        for (String bad : new String[] {"", "6", "zz", "616263", "ff", "2a2a", "62"}) {
            WireReplay.Got g = f.http("tns_heads", "namespaces", bad);
            assertThat(g.kind()).as("[" + bad + "]").isEqualTo("err");
        }
        assertThat(f.call(io.github.search5.hg4j.internal.wire.WireRequest.Transport.HTTP, "tns_heads").kind()).isEqualTo("err");
    }

    @Test
    void anEmptyRepositoryAnswersLikeHeads() throws Exception { // RT-25 empty
        // a repository with the root only: tns_heads is the root itself
        open(true);
        assertThat(fx.text(fx.http("tns_heads", "namespaces", "2a"))).isEqualTo(fx.text(fx.http("heads")));
        assertThat(fx.text(fx.http("branchmaptns"))).isEqualTo("default " + repo.node("r"));
    }

    @Test
    void theEntryLimitStopsTheAnswers() throws Exception { // RT-32
        // one group with many heads still counts every head
        for (int i = 0; i < 6; i++) {
            repo.commit("b" + i, "r", null, null);
        }
        open(true);
        fx.limits = HgLimits.builder().maxTopicEntries(6L).build();
        // 6 heads + 1 line = 7 > 6
        assertThat(fx.http("branchmaptns").kind()).isEqualTo("err");
        assertThat(fx.text(fx.http("branchmaptns"))).contains("too many topic entries");
        assertThat(fx.http("tns_heads", "namespaces", "2a").kind()).isEqualTo("err");
        open(true);
        fx.limits = HgLimits.builder().maxTopicEntries(7L).build();
        assertThat(fx.http("branchmaptns").kind()).isEqualTo("text");
        assertThat(fx.http("tns_heads", "namespaces", "2a").kind()).isEqualTo("text");
        open(true);
        fx.limits = HgLimits.builder().maxTopicEntries(null).build();
        assertThat(fx.http("branchmaptns").kind()).isEqualTo("text");
    }

    @Test
    void groupsStopCollectingAtTheLimit() {
        // 3 revisions, all heads of one bare group: n = 3 heads + 1 line = 4
        int n = 4;
        int[] p1 = {-1, 0, 0, 0};
        int[] p2 = {-1, -1, -1, -1};
        java.util.BitSet m = new java.util.BitSet();
        m.set(0, n);
        byte[][] br = new byte[n][];
        byte[] def = "default".getBytes(StandardCharsets.US_ASCII);
        Arrays.fill(br, def);
        byte[] ph = {0, 1, 1, 1};
        var d = new TopicHeads.Data(n, p1, p2, ph, m, br, new byte[n][]);
        assertThat(TopicHeads.groups(d, ph, 0)).hasSize(1);
        assertThat(TopicHeads.groups(d, ph, 4).get(0).heads()).hasSize(3);
        org.junit.jupiter.api.Assertions.assertThrows(TopicHeads.LimitExceeded.class, () -> TopicHeads.groups(d, ph, 3));
    }
}
