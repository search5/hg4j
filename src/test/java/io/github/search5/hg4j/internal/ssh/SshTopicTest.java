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
package io.github.search5.hg4j.internal.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.TopicRepo;
import io.github.search5.hg4j.internal.http.MiniContainer;
import io.github.search5.hg4j.internal.query.ObsMarker;
import io.github.search5.hg4j.internal.write.ObsMarkerCodec;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S17 TP-11a: the topic list commands exist over SSH exactly as over HTTP (RT-65), and a topic-extension client pushes an unnamed
 * and a topic changeset over {@code ssh://} without {@code -f} (RT-66). hg-evolve 12.0.0 is a black-box client found through the
 * system property {@code hg4j.evolve.dir}; the client tests are skipped when it is absent.
 */
@Tag("serial")
class SshTopicTest {
    private static final String PKG = System.getProperty("hg4j.evolve.dir",
            "/nonexistent/hg4j-evolve/hgext3rd");
    private Path work;
    private TopicRepo server;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        work = SafeFiles.newTempDir("s17sshtopic-");
        server = new TopicRepo(work.resolve("s"));
        Files.writeString(server.dir.resolve(".hg/hgrc"), "[phases]\npublish = false\n");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private static String sshAnswer(Hg h, boolean topics, String request) throws Exception {
        HgServerPolicy policy = HgServerPolicy.builder().topicSupport(topics).build();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        HgSshServer.builder(h, policy).build().handle(new ByteArrayInputStream(request.getBytes(StandardCharsets.ISO_8859_1)), out,
                new ByteArrayOutputStream(), false);
        return out.toString(StandardCharsets.ISO_8859_1);
    }

    private static String frame(String body) {
        return body.length() + "\n" + body;
    }

    private static String http(String url, String query) throws Exception {
        HttpURLConnection c = (HttpURLConnection) URI.create(url + "?cmd=" + query).toURL().openConnection();
        return new String(c.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
    }

    @Test
    void bothTopicCommandsAnswerOverSshLikeOverHttpAndAreUnknownWhenSwitchedOff() throws Exception { // RT-65
        try (Hg h = Hg.open(server.dir)) {
            HgServerPolicy on = HgServerPolicy.builder().topicSupport(true).build();
            String viaHttpMap;
            String viaHttpHeads;
            String viaHttpCaps;
            HgHttpServer srv = HgHttpServer.builder(h, on).enforceWebPermissions(false).build();
            try (MiniContainer c = new MiniContainer(srv::service)) {
                String url = "http://127.0.0.1:" + c.port() + "/";
                viaHttpMap = http(url, "branchmaptns");
                viaHttpHeads = http(url, "tns_heads&namespaces=2a");
                viaHttpCaps = http(url, "capabilities");
            }
            assertThat(viaHttpMap).isNotEmpty();
            assertThat(sshAnswer(h, true, "branchmaptns\n")).isEqualTo(frame(viaHttpMap));
            assertThat(sshAnswer(h, true, "tns_heads\nnamespaces 2\n2a")).isEqualTo(frame(viaHttpHeads));
            // the advertisement is the same over both transports
            String caps = sshAnswer(h, true, "capabilities\n");
            for (String word : List.of("topics", "topics-namespaces", "ext-topics-tns-heads")) {
                assertThat(viaHttpCaps.split(" ")).contains(word);
                assertThat(caps.substring(caps.indexOf('\n') + 1).split("[ \n]")).contains(word);
            }
            assertThat(caps).contains("ext-topics-publish=");
            // switched off: unknown command; the argument line is then read as a command line, as for any unknown command
            assertThat(sshAnswer(h, false, "branchmaptns\n")).isEqualTo("0\n");
            assertThat(sshAnswer(h, false, "tns_heads\nnamespaces 2\n2a\n")).isEqualTo("0\n0\n0\n");
            assertThat(sshAnswer(h, false, "capabilities\n")).doesNotContain("topics");
        }
    }

    private static String[] topicClient(String... args) {
        List<String> a = new ArrayList<>(List.of("--config", "extensions.evolve=" + PKG + "/evolve", "--config",
                "extensions.topic=" + PKG + "/topic"));
        a.addAll(List.of(args));
        return a.toArray(new String[0]);
    }

    private static void ok(TopicRepo c, String... args) throws Exception {
        TestHg.Out o = c.run(args);
        assertThat(o.rc()).as(String.join(" ", args) + "\n" + o.out()).isZero();
    }

    @Test
    void aTopicClientPushesUnnamedAndTopicChangesetsOverSshWithoutForce() throws Exception { // RT-66
        assumeTrue(Files.isDirectory(Path.of(PKG, "topic")), "hg-evolve 없음");
        try (Hg h = Hg.open(server.dir);
                SshBridge ssh = new SshBridge(h, Map.of(), work, true, HgServerPolicy.builder().topicSupport(true).build())) {
            String url = "ssh://u@host/repo";
            String uiSsh = ssh.uiSsh();
            TopicRepo c = server.cloneTo(work.resolve("c"), server.dir.toString());
            // a changeset without a topic
            Files.writeString(c.dir.resolve("u1"), "u1");
            c.hg("add", "u1");
            ok(c, topicClient("commit", "-m", "u1", "-u", "t"));
            TestHg.Out p1 = c.run(topicClient("push", "--config", "ui.ssh=" + uiSsh, url));
            assertThat(p1.rc()).as(p1.out()).isZero();
            // a new topic head
            ok(c, topicClient("up", "-q", server.node("r")));
            ok(c, topicClient("topic", "A"));
            Files.writeString(c.dir.resolve("a1"), "a1");
            c.hg("add", "a1");
            ok(c, topicClient("commit", "-m", "a1", "-u", "t"));
            TestHg.Out p2 = c.run(topicClient("push", "--config", "ui.ssh=" + uiSsh, url));
            assertThat(p2.rc()).as(p2.out()).isZero();
            assertThat(server.hg("log", "-T", "{desc} ", "-r", "draft()").split(" ")).containsExactlyInAnyOrder("u1", "a1");
            assertThat(ssh.failures).isEmpty();
        }
    }

    @Test
    void obsolescenceExchangeAndListkeysObsoleteWorkOverSshLikeOverHttp() throws Exception { // RT-65 (EV exchange over SSH)
        assumeTrue(Files.isDirectory(Path.of(PKG, "evolve")), "hg-evolve 없음");
        try (Hg h = Hg.open(server.dir, io.github.search5.hg4j.OpenOptions.defaults().evolutionExchange(true));
                SshBridge ssh = new SshBridge(h, Map.of(), work, true,
                        HgServerPolicy.builder().evolutionExchange(true).topicSupport(true).build())) {
            String url = "ssh://u@host/repo";
            String uiSsh = "ui.ssh=" + ssh.uiSsh();
            TopicRepo c = server.cloneTo(work.resolve("c"), server.dir.toString());
            Files.writeString(c.dir.resolve("a"), "a");
            c.hg("add", "a");
            ok(c, topicClient("commit", "-m", "a", "-u", "t"));
            TestHg.Out p1 = c.run(topicClient("push", "--config", uiSsh, url));
            assertThat(p1.rc()).as(p1.out()).isZero();
            Files.writeString(c.dir.resolve("a"), "a2");
            ok(c, topicClient("commit", "--amend", "-m", "a2", "-u", "t"));
            TestHg.Out p2 = c.run(topicClient("push", "--config", uiSsh, url));
            assertThat(p2.rc()).as(p2.out()).isZero();
            assertThat(p2.out()).contains("1 new obsolescence markers");
            assertThat(server.hg("log", "--hidden", "-r", "obsolete()", "-T", "{desc}\n")).isEqualTo("a");
            TopicRepo c2 = server.cloneTo(work.resolve("c2"), server.dir.toString());
            TestHg.Out pull = c2.run(topicClient("pull", "--config", uiSsh, url));
            assertThat(pull.rc()).as(pull.out()).isZero();
            assertThat(ssh.failures).isEmpty();
        }
    }

    private static ObsMarker prune(byte[] pre) {
        List<byte[][]> meta = new ArrayList<>();
        meta.add(new byte[][] {"user".getBytes(StandardCharsets.ISO_8859_1), "uuuuuuuuuuu".getBytes(StandardCharsets.ISO_8859_1)});
        return new ObsMarker(pre, List.of(), 0, 0.0, 0, null, meta);
    }

    private static List<String> observedDumps(boolean small) throws Exception {
        Path file = vectors.Vectors.dir().resolve("S17/observed-listkeys-obsolete.txt");
        assumeTrue(Files.exists(file), "정답 파일 없음");
        List<String> want = new ArrayList<>();
        boolean in = false;
        for (String l : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (l.startsWith("## ")) {
                in = small ? l.startsWith("## 작은 것") : l.startsWith("## 5300 을");
            } else if (in && l.startsWith("dump")) {
                want.add(l);
            }
        }
        assertThat(want).isNotEmpty();
        return want;
    }

    @Test
    void listkeysObsoleteOverSshIsTheSameBytesAsOverHttpAndHidesTheNamespaceWhenOff() throws Exception { // RT-65 (EV-9)
        for (int count : new int[] {2, 150}) {
            java.io.ByteArrayOutputStream store = new java.io.ByteArrayOutputStream();
            store.write(1);
            for (int i = 0; i < count; i++) {
                String hex = count == 2 ? (i == 0 ? "1000000000000000000000000000000000000000" : "1000010000000000000000000000000000000000")
                        : String.format("%040x", new java.math.BigInteger("1000000000000000000000000000000000000000", 16)
                                .add(java.math.BigInteger.valueOf(i).multiply(new java.math.BigInteger("10000000000000000000000000000000000", 16))));
                store.writeBytes(ObsMarkerCodec.encodeV1(prune(java.util.HexFormat.of().parseHex(hex))));
            }
            Files.write(server.dir.resolve(".hg/store/obsstore"), store.toByteArray());
            try (Hg h = Hg.open(server.dir, io.github.search5.hg4j.OpenOptions.defaults().evolutionExchange(true))) {
                HgServerPolicy on = HgServerPolicy.builder().evolutionExchange(true).build();
                String viaHttp;
                HgHttpServer srv = HgHttpServer.builder(h, on).enforceWebPermissions(false).build();
                try (MiniContainer c = new MiniContainer(srv::service)) {
                    viaHttp = http("http://127.0.0.1:" + c.port() + "/", "listkeys&namespace=obsolete");
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                HgSshServer.builder(h, on).build().handle(
                        new ByteArrayInputStream("listkeys\nnamespace 8\nobsolete".getBytes(StandardCharsets.ISO_8859_1)), out,
                        new ByteArrayOutputStream(), false);
                String viaSsh = out.toString(StandardCharsets.ISO_8859_1);
                assertThat(viaSsh).as("기록 %d개", count).isEqualTo(frame(viaHttp));
                assertThat(List.of(viaHttp.split("\n"))).containsExactlyInAnyOrderElementsOf(observedDumps(count == 2));
                assertThat(sshAnswer(h, false, "listkeys\nnamespace 10\nnamespaces")).doesNotContain("obsolete");
            }
            try (Hg h = Hg.open(server.dir)) {
                String off = sshAnswer(h, false, "listkeys\nnamespace 10\nnamespaces");
                assertThat(off).contains("namespaces").doesNotContain("obsolete");
                assertThat(sshAnswer(h, false, "listkeys\nnamespace 8\nobsolete")).isEqualTo("0\n");
            }
        }
    }
}
