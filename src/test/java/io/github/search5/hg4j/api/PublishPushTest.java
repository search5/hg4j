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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.TopicRepo;
import io.github.search5.hg4j.server.Decision;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.PublishSummary;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S17 U8: publishing-push checks and {@code PublishPolicy} (RT-34 to RT-41, RT-54, RT-64). The server is this library's HTTP server and the client is a real hg
 * 7.2 (no extensions) when available; the server repository holds revisions with a {@code topic} extra created by hg. Scene names match {@code observed-publish-heads.txt}.
 */
@Tag("serial")
class PublishPushTest {
    private Path work;
    private TopicRepo server;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        work = SafeFiles.newTempDir("s17pub-");
        server = new TopicRepo(work.resolve("s"));
        Files.writeString(server.dir.resolve(".hg/hgrc"), "[phases]\npublish = false\n");
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(work);
    }

    /** Current shape of the server repository, as a list of {@code name:phase} entries. */
    private String state() throws Exception {
        return server.hg("log", "-T", "{desc}:{phase} ", "-r", "sort(all(), rev)").strip();
    }

    private TestHg.Out push(HgServerPolicy policy, Consumer<TopicRepo> clientSetup, String... pushArgs) throws Exception {
        try (Hg h = Hg.open(server.dir)) {
            HgHttpServer srv = HgHttpServer.builder(h, policy).enforceWebPermissions(false).allowAnonymousPush(true)
                    .allowBatchedWrites(true).build();
            try (var c = new io.github.search5.hg4j.internal.http.MiniContainer(srv::service)) {
                String url = "http://127.0.0.1:" + c.port() + "/";
                TopicRepo client = server.cloneTo(work.resolve("c"), url);
                if (clientSetup != null) {
                    clientSetup.accept(client);
                }
                List<String> a = new ArrayList<>(List.of("push"));
                a.addAll(List.of(pushArgs));
                a.add(url);
                return client.run(a.toArray(new String[0]));
            }
        }
    }

    /** hg ends a publishing push with no new changesets with exit code 1 ("no changes found"), so acceptance is asserted as the absence of error text. */
    private static boolean accepted(TestHg.Out o) {
        return !o.out().contains("abort") && (o.rc() == 0 || o.rc() == 1);
    }

    private static HgServerPolicy on() {
        return HgServerPolicy.builder().rejectPublishCreatingHeads(true).build();
    }

    /** Server {r public, b1 bare draft, nb topic B draft}. */
    private void a1() throws Exception {
        server.commit("b1", "r", null, null);
        server.commit("nb", "r", "B", null);
    }

    private String id12(String name) {
        return server.node(name).substring(0, 12);
    }

    @Test
    void theFlagIsOffByDefaultAndTheSamePushIsAccepted() throws Exception { // RT-34
        a1();
        TestHg.Out o = push(HgServerPolicy.defaults(), null, "--publish", "-r", server.node("nb"));
        assertThat(accepted(o)).as(o.out()).isTrue();
        assertThat(state()).isEqualTo("r:public b1:draft nb:public");
    }

    @Test
    void publishingATopicChangesetThatAddsABareHeadIsRefused() throws Exception { // RT-35 A1
        a1();
        TestHg.Out o = push(on(), null, "--publish", "-r", server.node("nb"));
        assertThat(o.rc()).isNotZero();
        assertThat(o.out()).contains("push creates new heads on branch 'default': " + id12("nb"));
        assertThat(state()).isEqualTo("r:public b1:draft nb:draft");
    }

    @Test
    void publishingTheBareChangesetIsAccepted() throws Exception { // RT-36 A2
        a1();
        TestHg.Out o = push(on(), null, "--publish", "-r", server.node("b1"));
        assertThat(accepted(o)).as(o.out()).isTrue();
        assertThat(state()).isEqualTo("r:public b1:public nb:draft");
    }

    @Test
    void whenTheBareHeadsAreAlreadyTwoPublishingOneIsAccepted() throws Exception { // RT-36 A3
        server.commit("b1", "r", null, null);
        server.commit("b2", "r", null, null);
        TestHg.Out o = push(on(), null, "--publish", "-r", server.node("b2"));
        assertThat(accepted(o)).as(o.out()).isTrue();
        assertThat(state()).isEqualTo("r:public b1:draft b2:public");
    }

    @Test
    void aTopicChangesetThatReplacesTheOnlyHeadIsAccepted() throws Exception { // RT-36 V1
        server.commit("nb", "r", "B", null);
        TestHg.Out o = push(on(), null, "--publish", "-r", server.node("nb"));
        assertThat(accepted(o)).as(o.out()).isTrue();
        assertThat(state()).isEqualTo("r:public nb:public");
    }

    @Test
    void anotherBranchIsNotAffected() throws Exception { // RT-36 V9
        server.commit("b1", "r", null, null);
        server.commit("o1", "r", "B", "other");
        TestHg.Out o = push(on(), null, "--publish", "-r", server.node("o1"));
        // o1 is the first public head of branch other: before 0 heads, after 1 -> the request is refused
        assertThat(o.rc()).isNotZero();
        assertThat(o.out()).contains("push creates new heads on branch 'other': " + id12("o1"));
    }

    @Test
    void twoNewHeadsAreListedInRevisionOrderOnOneLine() throws Exception { // RT-35 M1
        server.commit("b1", "r", null, null);
        server.commit("nb", "r", "B", null);
        server.commit("nc", "r", "C", null);
        TestHg.Out o = push(on(), null, "--publish", "-r", server.node("nb"), "-r", server.node("nc"));
        assertThat(o.rc()).isNotZero();
        assertThat(o.out()).contains("push creates new heads on branch 'default': " + id12("nb") + " " + id12("nc"));
        assertThat(state()).isEqualTo("r:public b1:draft nb:draft nc:draft");
    }

    @Test
    void thePushkeyPathGivesTheSameRefusal() throws Exception { // RT-37 X2
        a1();
        TestHg.Out o = push(on(), null, "--config", "devel.legacy.exchange=phases", "--publish", "-r", server.node("nb"));
        assertThat(o.rc()).isNotZero();
        assertThat(o.out()).contains("push creates new heads on branch 'default': " + id12("nb"));
        assertThat(state()).isEqualTo("r:public b1:draft nb:draft");
    }

    @Test
    void aChangesetThatArrivesAndIsPublishedInTheSameRequestIsRefused() throws Exception { // RT-38 N2, RT-64
        server.commit("b1", "r", null, null);
        TestHg.Out o = push(on(), c -> {
            try {
                c.commit("nb", "r", "B", null);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, "--publish", "-f");
        assertThat(o.rc()).isNotZero();
        // the head that arrives with the request is named too (H2)
        assertThat(o.out()).contains("push creates new heads on branch 'default': ");
        assertThat(state()).isEqualTo("r:public b1:draft");
    }

    @Test
    void aPublishingServerIsNotChecked() throws Exception { // RT-38 P1, P5
        Files.writeString(server.dir.resolve(".hg/hgrc"), "[phases]\npublish = true\n");
        server.commit("b1", "r", null, null);
        TestHg.Out o = push(on(), c -> {
            try {
                c.commit("b2", "r", null, null);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, "-f");
        assertThat(accepted(o)).as(o.out()).isTrue();
        assertThat(state()).contains("b2:public");
    }

    @Test
    void theClientDoesNotMatterWithoutTheFlagTheSamePushIsAccepted() throws Exception { // RT-39
        a1();
        // a client without any extension (this one) is refused with the flag and accepted without it
        assertThat(push(on(), null, "--publish", "-r", server.node("nb")).rc()).isNotZero();
        SafeFiles.deleteTree(work.resolve("c"));
        assertThat(accepted(push(HgServerPolicy.defaults(), null, "--publish", "-r", server.node("nb")))).isTrue();
    }

    @Test
    void theReportedBranchHasTheSmallestNewHeadRevision() throws Exception { // RT-39 MB
        server.commit("z1", "r", null, "zed");
        server.commit("zn", "r", "C", "zed");
        server.commit("a1", "r", null, "alpha");
        server.commit("an", "r", "D", "alpha");
        TestHg.Out o = push(on(), null, "--publish", "-r", server.node("zn"), "-r", server.node("an"));
        assertThat(o.rc()).isNotZero();
        assertThat(o.out()).contains("on branch 'zed'").doesNotContain("on branch 'alpha'");
    }

    @Test
    void aRefusalRunsNoCloseHooksAndTheHooksSeeTheOtherOrder() throws Exception { // RT-40
        a1();
        Path marks = work.resolve("hooks.txt");
        Files.writeString(server.dir.resolve(".hg/hgrc"), "[phases]\npublish = false\n[hooks]\npretxnclose-phase.t = echo pre >> " + marks
                + "\ntxnclose.t = echo close >> " + marks + "\ntxnclose-phase.t = echo closephase >> " + marks + "\n");
        TestHg.Out o = push(on(), null, "--publish", "-r", server.node("nb"));
        assertThat(o.rc()).isNotZero();
        assertThat(Files.exists(marks)).as("no hook ran for a refused request").isFalse();
        SafeFiles.deleteTree(work.resolve("c"));
        TestHg.Out ok = push(HgServerPolicy.defaults(), null, "--publish", "-r", server.node("nb"));
        assertThat(accepted(ok)).as(ok.out()).isTrue();
        assertThat(Files.readString(marks)).contains("pre").contains("close");
    }

    @Test
    void atMostOneHundredNewHeadsAreNamed() throws Exception { // RT-40
        server.many("r", 105);
        TestHg.Out o = push(on(), null, "--publish", "-r", "desc('re:^m[0-9]+$')");
        assertThat(o.rc()).isNotZero();
        String all = o.out();
        // the abort line is cut at 255 bytes by the protocol; the whole text comes as a line of output
        String after = all.substring(all.indexOf("remote: push creates new heads"));
        after = after.substring(after.indexOf("': ") + 3);
        after = after.substring(0, after.indexOf("\n"));
        List<String> ids = new ArrayList<>(java.util.regex.Pattern.compile("[0-9a-f]{12}").matcher(after).results()
                .map(java.util.regex.MatchResult::group).toList());
        assertThat(ids).hasSize(100);
        assertThat(ids.get(0)).isEqualTo(id12("m0"));
        assertThat(ids.get(99)).isEqualTo(id12("m99"));
        assertThat(after).doesNotContain("...");
    }

    @Test
    void thePolicyIsCalledOnlyForPublishingRequestsAndSeesTheSummary() throws Exception { // RT-41, RT-54
        a1();
        List<PublishSummary> seen = new CopyOnWriteArrayList<>();
        HgServerPolicy p = HgServerPolicy.builder().publishPolicy((s, ctx) -> {
            seen.add(s);
            return Decision.allow();
        }).build();
        // a plain push of a new draft changeset: not called
        TestHg.Out plain = push(p, c -> {
            try {
                c.commit("plain", "r", null, null);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, "-f");
        assertThat(accepted(plain)).as(plain.out()).isTrue();
        assertThat(seen).isEmpty();
        SafeFiles.deleteTree(work.resolve("c"));
        // the flag is off and the push publishes: the policy sees it
        TestHg.Out pub = push(p, null, "--publish", "-r", server.node("nb"));
        assertThat(accepted(pub)).as(pub.out()).isTrue();
        assertThat(seen).as(seen.toString()).hasSize(1);
        PublishSummary s = seen.get(0);
        assertThat(s.viaPhaseHeadsPart()).isTrue();
        assertThat(s.viaPushkey()).isFalse();
        assertThat(s.branches()).hasSize(1);
        var bc = s.branches().get(0);
        assertThat(bc.branch()).isEqualTo("default");
        assertThat(bc.moved()).extracting(n -> n.toString()).containsExactly(server.node("nb"));
        assertThat(bc.headsBefore()).isEqualTo(2); // b1 and the changeset of the first push
        assertThat(bc.headsAfter()).isEqualTo(3);
        assertThat(bc.newHeads()).extracting(n -> n.toString()).containsExactly(server.node("nb"));
    }

    @Test
    void thePolicyCanRefuseAndTheRepositoryStaysTheSame() throws Exception { // RT-41
        a1();
        HgServerPolicy p = HgServerPolicy.builder().publishPolicy((s, ctx) -> Decision.reject("publishing is closed")).build();
        TestHg.Out o = push(p, null, "--publish", "-r", server.node("b1"));
        assertThat(o.rc()).isNotZero();
        assertThat(o.out()).contains("publishing is closed");
        assertThat(state()).isEqualTo("r:public b1:draft nb:draft");
    }

    @Test
    void theBuiltInCheckComesBeforeThePolicy() throws Exception { // RT-41
        a1();
        List<PublishSummary> seen = new CopyOnWriteArrayList<>();
        HgServerPolicy p = HgServerPolicy.builder().rejectPublishCreatingHeads(true).publishPolicy((s, ctx) -> {
            seen.add(s);
            return Decision.allow();
        }).build();
        assertThat(push(p, null, "--publish", "-r", server.node("nb")).rc()).isNotZero();
        assertThat(seen).isEmpty();
        SafeFiles.deleteTree(work.resolve("c"));
        assertThat(accepted(push(p, null, "--publish", "-r", server.node("b1")))).isTrue();
        assertThat(seen).hasSize(1);
    }

    @Test
    void thePushkeyPathReportsItself() throws Exception { // RT-54 X2
        a1();
        List<PublishSummary> seen = new CopyOnWriteArrayList<>();
        HgServerPolicy p = HgServerPolicy.builder().publishPolicy((s, ctx) -> {
            seen.add(s);
            return Decision.allow();
        }).build();
        assertThat(accepted(push(p, null, "--config", "devel.legacy.exchange=phases", "--publish", "-r", server.node("b1")))).isTrue();
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).viaPushkey()).isTrue();
        assertThat(seen.get(0).viaPhaseHeadsPart()).isFalse();
    }

    @Test
    void aPublishingServerDoesNotCallThePolicy() throws Exception { // RT-41
        Files.writeString(server.dir.resolve(".hg/hgrc"), "[phases]\npublish = true\n");
        server.commit("b1", "r", null, null);
        List<PublishSummary> seen = new CopyOnWriteArrayList<>();
        HgServerPolicy p = HgServerPolicy.builder().publishPolicy((s, ctx) -> {
            seen.add(s);
            return Decision.allow();
        }).build();
        TestHg.Out o = push(p, c -> {
            try {
                c.commit("b2", "r", null, null);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, "-f");
        assertThat(accepted(o)).as(o.out()).isTrue();
        assertThat(seen).isEmpty();
    }
}
