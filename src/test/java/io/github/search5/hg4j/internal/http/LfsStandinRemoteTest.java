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
package io.github.search5.hg4j.internal.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.api.RemoteFixtures;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.ConflictedFile;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.model.VerifyReport;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.SshHostVerification;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S09 G-16 to G-19 scenes: remote exchange of standins stored through LFS, graft, squash, merge and {@code verify}. */
class LfsStandinRemoteTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final String BIG = "the large content\n";

    private Path work;
    private Path src;
    private String rc;
    private String node;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(TestHg.available());
        work = SafeFiles.newTempDir("lfsstandinremote");
        rc = "[extensions]\nlfs=\nlargefiles=\n[lfs]\ntrack=all()\nusercache=" + work.resolve("lfscache")
                + "\n[largefiles]\nusercache=" + work.resolve("largecache") + "\npatterns=*.big\n[web]\npush_ssl=false\nallow-push=*\n";
        src = repo("src");
        Files.writeString(src.resolve("a.big"), BIG);
        hg(src, "add", "--large", "a.big");
        hg(src, "commit", "-m", "one");
        node = TestHg.run(src, "log", "-r", "tip", "-T", "{node}").out().strip();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private Path repo(String name) throws Exception {
        hg(work, "init", name);
        Files.writeString(work.resolve(name).resolve(".hg/hgrc"), rc);
        return work.resolve(name);
    }

    private static void hg(Path cwd, String... args) throws Exception {
        TestHg.Out o = TestHg.run(cwd, args);
        assertThat(o.rc()).as(String.join(" ", args) + "\n" + o.out()).isZero();
    }

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build());
    }

    private static String sha(String algorithm, String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    private static Path lfsObject(Path repo, String content) throws Exception {
        String oid = sha("SHA-256", sha("SHA-1", content) + "\n");
        return repo.resolve(".hg/store/lfs/objects").resolve(oid.substring(0, 2)).resolve(oid.substring(2));
    }

    private static Path largeObject(Path repo, String content) throws Exception {
        return repo.resolve(".hg/largefiles").resolve(sha("SHA-1", content));
    }

    private static String commit(Hg hg, String parent, FileChange change) throws Exception {
        return hg.commit().setParent(new ParentSpec.Node(NodeId.fromHex(parent))).setUser(USER).setMessage("c").setDate(WHEN)
                .addChange(change).call().node().toHex();
    }

    private static FileChange put(String path, String text) {
        return new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null);
    }

    private static String cat(Hg hg, String rev, String path) throws Exception {
        return new String(hg.cat().setRevision(NodeId.fromHex(rev)).setPath(path).call(), StandardCharsets.UTF_8);
    }

    private static NodeId id(String hex) {
        return NodeId.fromHex(hex);
    }

    private void pullOverHttp(boolean stream) throws Exception {
        Path dst = repo(stream ? "streamed" : "pulled");
        try (Hg server = Hg.open(src, options());
                var c = new MiniContainer(S06HttpVectorTest.buildServer(server, Map.of("anon", 1L))::service);
                Hg hg = Hg.open(dst, options())) {
            assertThat(hg.pull().setSource("http://127.0.0.1:" + c.port() + "/").setStream(stream).call().newNodes()).hasSize(1);
            assertThat(cat(hg, node, "a.big")).isEqualTo(BIG);
        }
        assertThat(lfsObject(dst, BIG)).exists();
        assertThat(largeObject(dst, BIG)).hasContent(BIG);
        assertThat(TestHg.run(dst, "cat", "-r", node, "a.big").out()).isEqualTo(BIG);
    }

    @Test
    void httpPullCarriesBothObjects() throws Exception {
        pullOverHttp(false);
    }

    @Test
    void streamCloneCarriesBothObjects() throws Exception {
        pullOverHttp(true);
    }

    /** Pull from an SSH source: the standin object (LFS) comes from a separately configured {@code lfs.url} (HTTP), while the large file arrives over SSH. */
    @Test
    void sshPullCarriesBothObjects() throws Exception {
        Path dst = repo("sshpulled");
        HgServerPolicy policy = HgServerPolicy.builder().build();
        try (Hg server = Hg.open(src, options());
                var c = new MiniContainer((req, res) -> HgHttpServer.builder(server, policy).build().service(req, res));
                RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(work,
                        (cmd, in, out, err) -> HgSshServer.builder(server, policy).build().handle(in, out, err, false));
                Hg hg = Hg.open(dst, options())) {
            var result = hg.pull().setSource("ssh://u@127.0.0.1:" + ssh.port + "/repo")
                    .setCredentials(Credentials.sshKey("u", ssh.clientKeyFile, null,
                            new SshHostVerification.PinnedFingerprints(Set.of(ssh.hostFingerprint))))
                    .setLfsUrl("http://127.0.0.1:" + c.port() + "/.git/info/lfs").call();
            assertThat(result.newNodes()).hasSize(1);
            assertThat(result.unfetchedObjects()).isEmpty();
            assertThat(cat(hg, node, "a.big")).isEqualTo(BIG);
        }
        assertThat(lfsObject(dst, BIG)).exists();
        assertThat(largeObject(dst, BIG)).hasContent(BIG);
        assertThat(TestHg.run(dst, "cat", "-r", node, "a.big").out()).isEqualTo(BIG);
    }

    @Test
    void realHgPushDeliversBothObjects() throws Exception {
        Path srv = repo("srv");
        try (Hg server = Hg.open(srv, options());
                var c = new MiniContainer(S06HttpVectorTest.buildServer(server, Map.of("anon", 1L))::service)) {
            hg(src, "push", "http://127.0.0.1:" + c.port() + "/");
            String requires = Files.readString(srv.resolve(".hg/requires")) + Files.readString(srv.resolve(".hg/store/requires"));
            assertThat(requires).contains("largefiles").contains("lfs");
            assertThat(cat(server, node, "a.big")).isEqualTo(BIG);
        }
        assertThat(lfsObject(srv, BIG)).exists();
        assertThat(largeObject(srv, BIG)).hasContent(BIG);
        hg(srv, "verify", "-q");
    }

    @Test
    void graftAndSquashKeepTheStandinReadable() throws Exception {
        try (Hg hg = Hg.open(src, options())) {
            String side = commit(hg, node, put("a.big", "side\n"));
            String main = commit(hg, node, put("other", "o\n"));
            var grafted = hg.graft().setDestination(id(main)).setSources(List.of(id(side))).setUser(USER).setDate(WHEN).call();
            MergeOutcome squashed = hg.squash().setP1(id(main)).setP2(id(side)).setUser(USER).setMessage("s").setDate(WHEN).call();
            assertThat(grafted.toString()).doesNotContain("Conflicted");
            assertThat(squashed).isInstanceOf(MergeOutcome.Created.class);
            String squashNode = ((MergeOutcome.Created) squashed).node().toHex();
            assertThat(cat(hg, squashNode, "a.big")).isEqualTo("side\n");
            String graftNode = TestHg.run(src, "log", "-r", "children(" + main + ") - " + squashNode, "-T", "{node}").out().strip();
            assertThat(cat(hg, graftNode, "a.big")).isEqualTo("side\n");
        }
        hg(src, "verify", "-q");
    }

    @Test
    void deleteAgainstModifyConflictsAndAMissingStandinObjectDoesNotWrite() throws Exception {
        try (Hg hg = Hg.open(src, options())) {
            String deleted = commit(hg, node, new FileChange.Delete("a.big"));
            String modified = commit(hg, node, put("a.big", "modified\n"));
            MergeOutcome out = hg.merge().setP1(id(deleted)).setP2(id(modified)).setUser(USER).setMessage("m").setDate(WHEN).call();
            assertThat(out).isInstanceOf(MergeOutcome.Conflicted.class);
            assertThat(((MergeOutcome.Conflicted) out).files()).extracting(ConflictedFile::path).containsExactly(".hglf/a.big");

            String ours = commit(hg, node, put("a.big", "ours\n"));
            Files.delete(lfsObject(src, "ours\n"));
            long before = Files.size(src.resolve(".hg/store/00changelog.i"));
            String result;
            try {
                result = hg.merge().setP1(id(ours)).setP2(id(modified)).setUser(USER).setMessage("m").setDate(WHEN).call().toString();
            } catch (Exception e) {
                result = e.toString();
            }
            System.out.println("[516] missing standin object merge: " + result);
            assertThat(Files.size(src.resolve(".hg/store/00changelog.i"))).isEqualTo(before);
        }
    }

    @Test
    void verifyChecksLargefilesThroughTheLfsStandin() throws Exception {
        try (Hg hg = Hg.open(src, options())) {
            VerifyReport ok = hg.verify().setCheckLargefiles(true).setCheckAllLargefileRevisions(true).setCheckLargefileContents(true).call();
            assertThat(ok.ok()).as(ok.problems().toString()).isTrue();
            Files.delete(largeObject(src, BIG));
            Files.deleteIfExists(work.resolve("largecache").resolve(sha("SHA-1", BIG)));
            VerifyReport bad = hg.verify().setCheckLargefiles(true).setCheckAllLargefileRevisions(true).call();
            System.out.println("[516] verify without large object: " + bad.problems());
            assertThat(bad.ok()).isFalse();
        }
    }
}
