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
import io.github.search5.hg4j.internal.http.MiniContainer;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S17 U6, U7: drives this server with the real hg-evolve client as a black box (RT-21, RT-29, RT-31, RT-33, RT-51, RT-52).
 * hg-evolve 12.0.0 must be available in the {@code hgext3rd} directory named by the system property
 * {@code hg4j.evolve.dir}; the test is skipped when hg or that directory is missing.
 */
@Tag("serial")
class EvolveClientTest {
    private static final String PKG = System.getProperty("hg4j.evolve.dir",
            "/nonexistent/hg4j-evolve/hgext3rd");
    private Path work;
    private TopicRepo server;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        assumeTrue(Files.isDirectory(Path.of(PKG, "evolve")), "hg-evolve 없음");
        work = SafeFiles.newTempDir("s17evo-");
        server = new TopicRepo(work.resolve("s"));
        Files.writeString(server.dir.resolve(".hg/hgrc"), "[phases]\npublish = false\n");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private static String[] evolve(boolean topic, String... args) {
        List<String> a = new ArrayList<>(List.of("--config", "extensions.evolve=" + PKG + "/evolve"));
        if (topic) {
            a.addAll(List.of("--config", "extensions.topic=" + PKG + "/topic"));
        }
        a.addAll(List.of(args));
        return a.toArray(new String[0]);
    }

    private static void ok(TopicRepo c, String... args) throws Exception {
        TestHg.Out o = c.run(args);
        assertThat(o.rc()).as(String.join(" ", args) + "\n" + o.out()).isZero();
    }

    private interface Body {
        void run(String url) throws Exception;
    }

    private void serve(boolean evolution, boolean topics, Body body) throws Exception {
        HgServerPolicy policy = HgServerPolicy.builder().evolutionExchange(evolution).topicSupport(topics).build();
        try (Hg h = Hg.open(server.dir, io.github.search5.hg4j.OpenOptions.defaults().evolutionExchange(evolution))) {
            HgHttpServer srv = HgHttpServer.builder(h, policy).enforceWebPermissions(false).allowAnonymousPush(true).allowBatchedWrites(true).build();
            try (MiniContainer c = new MiniContainer(srv::service)) {
                body.run("http://127.0.0.1:" + c.port() + "/");
            }
        }
    }

    private static String get(String url, String cmd) throws Exception {
        HttpURLConnection c = (HttpURLConnection) URI.create(url + "?cmd=" + cmd).toURL().openConnection();
        return new String(c.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
    }

    @Test
    void anEvolveClientPushesAmendsAndPullsAgainstAServerWithoutTopics() throws Exception { // RT-21
        serve(true, false, url -> {
            TopicRepo c1 = server.cloneTo(work.resolve("c1"), url);
            Files.writeString(c1.dir.resolve("a"), "a");
            c1.hg("add", "a");
            ok(c1, evolve(false, "commit", "-m", "a", "-u", "t"));
            TestHg.Out p = c1.run(evolve(false, "push", url));
            assertThat(p.rc()).as(p.out()).isZero();
            Files.writeString(c1.dir.resolve("a"), "a2");
            TestHg.Out am = c1.run(evolve(false, "commit", "--amend", "-m", "a2", "-u", "t"));
            assertThat(am.rc()).as(am.out()).isZero();
            TestHg.Out p2 = c1.run(evolve(false, "push", url));
            assertThat(p2.rc()).as(p2.out()).isZero();
            // RT-58: the head count of "added" is taken before the marker is applied, so the amended changeset shows as a new head
            assertThat(p2.out()).contains("added 1 changesets").contains("(+1 heads)").contains("1 new obsolescence markers")
                    .contains("obsoleted 1 changesets");
            // RT-49: no orphan or divergence lines from the server
            assertThat(p2.out()).doesNotContain("orphan").doesNotContain("divergent");
            // the server hid the old changeset and kept one marker
            assertThat(server.hg("log", "--hidden", "-r", "obsolete()", "-T", "{desc}\n")).isEqualTo("a");
            assertThat(server.hg("log", "-T", "{desc}\n", "-r", "draft()")).isEqualTo("a2");
            // a second clone sees only the amended changeset and the marker
            TopicRepo c2 = server.cloneTo(work.resolve("c2"), url);
            assertThat(c2.hg("log", "-T", "{desc}\n", "-r", "all()")).isEqualTo("r\na2");
            assertThat(c2.hg("debugobsolete").lines().count()).isEqualTo(1);
            // c1 amends once more, pushes; c2 pulls and the old one is hidden there too (once it is no longer the working copy parent)
            ok(c2, evolve(false, "update", "-q", "null"));
            Files.writeString(c1.dir.resolve("a"), "a3");
            ok(c1, evolve(false, "commit", "--amend", "-m", "a3", "-u", "t"));
            ok(c1, evolve(false, "push", url));
            TestHg.Out pull = c2.run(evolve(false, "pull", url));
            assertThat(pull.rc()).as(pull.out()).isZero();
            assertThat(c2.hg("log", "-T", "{desc}\n", "-r", "all()")).isEqualTo("r\na3");
        });
    }

    @Test
    void aNewTopicHeadNeedsNoForceAndASecondHeadOfTheSameTopicIsStoppedByTheClient() throws Exception { // RT-29
        serve(false, true, url -> {
            TopicRepo c = server.cloneTo(work.resolve("c"), url);
            ok(c, evolve(true, "topic", "A"));
            Files.writeString(c.dir.resolve("a1"), "a1");
            c.hg("add", "a1");
            ok(c, evolve(true, "commit", "-m", "a1", "-u", "t"));
            TestHg.Out p1 = c.run(evolve(true, "push", url));
            assertThat(p1.rc()).as(p1.out()).isZero();
            // the same topic on a second head: the client refuses without -f
            ok(c, evolve(true, "up", "-q", server.node("r")));
            ok(c, evolve(true, "topic", "A"));
            Files.writeString(c.dir.resolve("a2"), "a2");
            c.hg("add", "a2");
            ok(c, evolve(true, "commit", "-m", "a2", "-u", "t"));
            TestHg.Out p2 = c.run(evolve(true, "push", url));
            assertThat(p2.rc()).isNotZero();
            assertThat(p2.out()).contains("push creates new remote head").contains("on branch 'default//A'");
            assertThat(server.hg("log", "-T", "{desc} ", "-r", "draft()")).isEqualTo("a1");
            TestHg.Out p3 = c.run(evolve(true, "push", "-f", url));
            assertThat(p3.rc()).as(p3.out()).isZero();
            assertThat(server.hg("log", "-T", "{desc} ", "-r", "draft()").split(" ")).containsExactlyInAnyOrder("a1", "a2");
            // an unnamed changeset on r goes through (check:updated-heads)
            ok(c, evolve(true, "up", "-q", server.node("r")));
            ok(c, evolve(true, "topic", "--clear"));
            Files.writeString(c.dir.resolve("u1"), "u1");
            c.hg("add", "u1");
            ok(c, evolve(true, "commit", "-m", "u1", "-u", "t"));
            TestHg.Out p4 = c.run(evolve(true, "push", url));
            assertThat(p4.rc()).as(p4.out()).isZero();
            assertThat(server.hg("log", "-T", "{desc} ", "-r", "draft()").split(" ")).contains("u1");
        });
    }

    @Test
    void clientsWithoutTheTopicExtensionSeeTheSameWithTheSwitchOnAndOff() throws Exception { // RT-31, RT-52
        server.commit("t1", "r", "A", null);
        server.commit("t2", "r", "B", null);
        server.commit("b1", "r", null, null);
        String[] seen = new String[2];
        for (int i = 0; i < 2; i++) {
            int k = i;
            serve(false, i == 1, url -> {
                StringBuilder s = new StringBuilder();
                s.append(get(url, "heads")).append(get(url, "branchmap"));
                // names the extension servers do not have are plain unknown commands
                for (String cmd : new String[] {"_exttopics_heads", "evoext_obshashrange_v1"}) {
                    HttpURLConnection h = (HttpURLConnection) URI.create(url + "?cmd=" + cmd).toURL().openConnection();
                    s.append(cmd).append('=').append(h.getResponseCode()).append(new String(
                            (h.getResponseCode() < 400 ? h.getInputStream() : h.getErrorStream()).readAllBytes(), StandardCharsets.ISO_8859_1));
                }
                HttpURLConnection lk = (HttpURLConnection) URI.create(url + "?cmd=listkeys&namespace=topics").toURL().openConnection();
                s.append("listkeys-topics=").append(lk.getResponseCode()).append(new String(
                        (lk.getResponseCode() < 400 ? lk.getInputStream() : lk.getErrorStream()).readAllBytes(), StandardCharsets.ISO_8859_1));
                for (String clientKind : new String[] {"plain", "evolve", "evolve-nodiscovery"}) {
                    Path dst = work.resolve("c" + k + clientKind);
                    String[] pre = clientKind.equals("plain") ? new String[0]
                            : clientKind.equals("evolve") ? evolve(false) : evolve(false, "--config", "experimental.evolution.obsdiscovery=no");
                    List<String> a = new ArrayList<>(List.of(pre));
                    a.addAll(List.of("clone", "-q", url, dst.toString()));
                    TestHg.Out o = TestHg.run(work, a.toArray(new String[0]));
                    assertThat(o.rc()).as(o.out()).isZero();
                    s.append(clientKind).append(TestHg.run(dst, "log", "-T", "{desc}:{phase} ", "-r", "all()").out());
                    // push a new bare head with and without -f
                    Files.writeString(dst.resolve("n"), "n");
                    TestHg.run(dst, "add", "n");
                    TestHg.run(dst, "commit", "-m", "n" + clientKind, "-u", "t");
                    TestHg.Out push = TestHg.run(dst, "push", url);
                    s.append(push.rc());
                    TestHg.run(dst, "update", "-q", "-C", "null");
                }
                seen[k] = s.toString().replaceAll("127\\.0\\.0\\.1:\\d+", "H").replaceAll("[0-9a-f]{40}", "N");
            });
            // the commits the clients pushed are removed again so that both rounds start the same
            TestHg.run(server.dir, "--config", "extensions.strip=", "strip", "-q", "--no-backup", "-r", "desc('re:^n(plain|evolve)')");
        }
        assertThat(seen[1]).isEqualTo(seen[0]);
        assertThat(seen[0]).contains("_exttopics_heads=").contains("evoext_obshashrange_v1=");
    }

    @Test
    void aTopicChangesetPushedToAPublishingServerHasNoTopicLine() throws Exception { // RT-33
        Files.writeString(server.dir.resolve(".hg/hgrc"), "[phases]\npublish = true\n");
        serve(false, true, url -> {
            TopicRepo c = server.cloneTo(work.resolve("c"), url);
            ok(c, evolve(true, "topic", "A"));
            Files.writeString(c.dir.resolve("a1"), "a1");
            c.hg("add", "a1");
            ok(c, evolve(true, "commit", "-m", "a1", "-u", "t"));
            TestHg.Out p = c.run(evolve(true, "push", url));
            assertThat(p.rc()).as(p.out()).isZero();
            assertThat(server.hg("log", "-T", "{phase}", "-r", "desc(a1)")).isEqualTo("public");
            assertThat(get(url, "branchmaptns")).doesNotContain("//A");
            assertThat(get(url, "capabilities")).contains("ext-topics-publish=all");
        });
    }

    @Test
    void oddTopicNamesAreStoredAndReadBackByteForByte() throws Exception { // RT-51
        String[] names = {"a/b", "a//b", "", ".", "sp ace", "*", "nl\nx", "x".repeat(100_000), "branch+topic", "topic-namespace=ns"};
        serve(false, false, url -> {
            TopicRepo c = server.cloneTo(work.resolve("c"), url);
            int i = 0;
            for (String name : names) {
                String id = "o" + i++;
                c.commit(id, "r", name, null);
            }
            TestHg.Out p = c.run("push", "-f", url);
            assertThat(p.rc()).as(p.out().substring(0, Math.min(400, p.out().length()))).isZero();
            i = 0;
            for (String name : names) {
                String got = server.hg("log", "-r", "desc(o" + i + ")", "-T", "{get(extras, 'topic')}");
                assertThat(got.length() > 0 || name.isEmpty()).isTrue();
                if (!name.isEmpty() && !name.contains("\n")) {
                    assertThat(got).isEqualTo(name);
                }
                i++;
            }
            assertThat(TestHg.run(server.dir, "verify").rc()).isZero();
        });
    }
}
