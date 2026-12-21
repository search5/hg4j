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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgTransportException;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.SecretObjects;
import io.github.search5.hg4j.model.FetchObjectsResult;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.model.UnfetchedObject;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.BundleSpec;
import io.github.search5.hg4j.transport.Credentials;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Deviations found by the exhaustive comparison of the S08 and S09 specification sentences with the code (AUD-B2b). Each test names the rule number it covers. */
class AuditS08S09Test {
    private static final HgUser USER = new HgUser("t <t@e>");
    private static final OffsetDateTime WHEN = OffsetDateTime.parse("2020-01-01T00:00:00Z");

    private Path work;
    private final List<HttpServer> servers = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        work = SafeFiles.newTempDir("audb2b-");
    }

    @AfterEach
    void tearDown() throws IOException {
        servers.forEach(s -> s.stop(0));
        SafeFiles.deleteTree(work);
    }

    private String hg(Path cwd, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$@\"", "hg", RemoteFixtures.HG,
                "--config", "ui.username=t"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(cwd.toFile()).redirectErrorStream(true);
        pb.environment().put("HGRCPATH", "");
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).describedAs("hg %s: %s", List.of(args), out).isZero();
        return out;
    }

    private Path init(String name) throws Exception {
        assumeTrue(Files.isExecutable(Path.of(RemoteFixtures.HG)), "hg 가 없다");
        Path r = work.resolve(name);
        hg(work, "init", name);
        return r;
    }

    private void commit(Path repo, String file) throws Exception {
        Files.writeString(repo.resolve(file), file);
        hg(repo, "add", file);
        hg(repo, "commit", "-m", file);
    }

    /** History a(default) - b(feat) - c(feat, not closed), b - d(feat), a - e(default); bookmark bm0 points to a. */
    private Path branched() throws Exception {
        Path r = init("src");
        commit(r, "a");
        hg(r, "branch", "-q", "feat");
        commit(r, "b");
        commit(r, "c");
        hg(r, "update", "-q", "1");
        commit(r, "d");
        hg(r, "update", "-q", "0");
        commit(r, "e");
        hg(r, "bookmark", "-r", "0", "bm0");
        return r;
    }

    private Hg open(Path repo, AddressPolicy policy, HgLimits limits) throws Exception {
        HgEnvironment.Builder eb = HgEnvironment.builder().addressPolicy(policy)
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"));
        if (limits != null) {
            eb.limits(limits);
        }
        return Hg.open(repo, OpenOptions.defaults().environment(eb.build()));
    }

    private static AddressPolicy local() {
        return AddressPolicy.builder().allowLocalSources(true).allow("127.0.0.1").allow("::1").build();
    }

    private int pulled(String source, java.util.function.UnaryOperator<PullCommand> options) throws Exception {
        Path dst = Files.createTempDirectory(work, "dst");
        Hg.init().setDirectory(dst).call().close();
        try (Hg h = open(dst, local(), null)) {
            return options.apply(h.pull().setSource(source)).call().newNodes().size();
        }
    }

    // ---- R-10, R-53: a branch in a URL fragment selects all heads of that branch, a branch given to -r selects only its tip, and -b takes branches only
    @Test
    void aBranchFragmentTakesAllHeadsButARevisionTakesTheTip() throws Exception {
        Path src = branched();
        try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of())) {
            for (String source : List.of(src.toString(), "http://127.0.0.1:" + serve.port + "/")) {
                assertThat(pulled(source + "#feat", c -> c)).describedAs("%s #feat", source).isEqualTo(4);
                assertThat(pulled(source, c -> c.setBranches(List.of("feat")))).describedAs("%s -b", source).isEqualTo(4);
                assertThat(pulled(source, c -> c.setRevisions(List.of("feat")))).describedAs("%s -r", source).isEqualTo(3);
                assertThat(pulled(source + "#null", c -> c)).describedAs("%s #null", source).isZero();
                assertThatThrownBy(() -> pulled(source, c -> c.setBranches(List.of("bm0"))))
                        .describedAs("%s -b bm0", source).isInstanceOf(HgLookupException.class)
                        .hasMessageContaining("unknown branch");
            }
            // R-10: an empty fragment in a URL is an invalid address, while an empty fragment on a plain path means everything (observed on hg 7.2)
            assertThatThrownBy(() -> pulled("http://127.0.0.1:" + serve.port + "/#", c -> c))
                    .isInstanceOf(HgException.class).hasMessageContaining("does not appear to be an hg repository");
            assertThat(pulled(src + "#", c -> c)).isEqualTo(5);
        }
    }

    // ---- R-65: a failed bundle does not delete an output file that already existed. R-64: a branch that has only secret changesets is an unknown branch
    @Test
    void aFailedBundleKeepsTheExistingFileAndASecretBranchIsUnknown() throws Exception {
        Path src = branched();
        hg(src, "phase", "--force", "--secret", "-r", "1");
        Path out = work.resolve("out.hg");
        Files.writeString(out, "previous");
        try (Hg h = open(src, local(), null)) {
            assertThatThrownBy(() -> h.bundle().setOutput(out).setBranches(List.of(new BranchName("feat")))
                    .setBase(List.of()).call()).isInstanceOf(HgLookupException.class).hasMessageContaining("unknown branch");
            assertThatThrownBy(() -> h.bundle().setOutput(out).setSpec(BundleSpec.parse("none-v2"))
                    .setBase(List.of(NodeId.fromHex("1".repeat(40)))).call()).isInstanceOf(HgException.class);
        }
        assertThat(out).hasContent("previous");
    }

    // ---- R-70: error text for a wrong header
    @Test
    void unbundleNamesTheKindOfAWrongHeader() throws Exception {
        Path dst = work.resolve("dst");
        Hg.init().setDirectory(dst).call().close();
        Path junk = work.resolve("junk");
        Files.writeString(junk, "junk-not-a-bundle");
        Path next = work.resolve("next");
        Files.write(next, "HG30\0\0\0\0".getBytes(StandardCharsets.ISO_8859_1));
        try (Hg h = open(dst, local(), null)) {
            assertThatThrownBy(() -> h.unbundle().setSource(junk).setSourceName("up").call())
                    .hasMessage("up: not a Mercurial bundle");
            assertThatThrownBy(() -> h.unbundle().setSource(next).call()).hasMessage("unknown bundle version 30");
        }
    }

    // ---- R-75a: phase-heads naming an unknown node are rejected even when there is no changegroup
    @Test
    void phaseHeadsWithoutAChangegroupStillRejectAnUnknownNode() throws Exception {
        Path dst = work.resolve("dst");
        Hg.init().setDirectory(dst).call().close();
        byte[] name = "PHASE-HEADS".getBytes(StandardCharsets.US_ASCII);
        ByteBuffer b = ByteBuffer.allocate(128);
        b.put("HG20".getBytes(StandardCharsets.US_ASCII)).putInt(0);
        b.putInt(name.length + 7).put((byte) name.length).put(name).putInt(0).put((byte) 0).put((byte) 0);
        byte[] unknown = new byte[20];
        java.util.Arrays.fill(unknown, (byte) 0x11);
        b.putInt(24).putInt(0).put(unknown).putInt(0).putInt(0);
        Path file = work.resolve("p.hg");
        Files.write(file, java.util.Arrays.copyOf(b.array(), b.position()));
        try (Hg h = open(dst, local(), null)) {
            assertThatThrownBy(() -> h.unbundle().setSource(file).call()).hasMessageContaining("unknown node");
        }
    }

    // ---- R-31, R-31a, R-24: a relative redirect keeps the named host, and the message for a 302 without Location
    @Test
    void aRelativeRedirectKeepsTheNamedHostAndItsCredentials() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        servers.add(s);
        s.createContext("/", h -> {
            String path = h.getRequestURI().getPath();
            String auth = h.getRequestHeaders().getFirst("Authorization");
            if (path.equals("/nowhere/")) {
                h.sendResponseHeaders(302, -1);
            } else if (!path.startsWith("/r/")) {
                h.getResponseHeaders().add("Location", "/r/");
                h.sendResponseHeaders(302, -1);
            } else {
                seen.add(String.valueOf(auth));
                h.sendResponseHeaders(auth == null ? 401 : 403, -1);
            }
            h.close();
        });
        s.start();
        Path dst = work.resolve("dst");
        Hg.init().setDirectory(dst).call().close();
        String base = "http://localhost:" + s.getAddress().getPort();
        try (Hg h = open(dst, local(), null)) {
            assertThatThrownBy(() -> h.pull().setSource(base + "/").setCredentials(Credentials.password("u", "pw".toCharArray()))
                    .call()).isInstanceOf(HgException.class).hasMessageContaining("403");
            assertThatThrownBy(() -> h.pull().setSource(base + "/nowhere/").call()).isInstanceOf(HgTransportException.class)
                    .hasMessageContaining("HTTP Error 302: Found");
        }
        assertThat(seen).hasSize(2).last().asString().startsWith("Basic ");
    }

    // ---- R-90b, R-116: the LFS batch response obeys the remote response limit. L-51: exactly one User-Agent header
    @Test
    void theLfsBatchAnswerFollowsTheRemoteResponseLimit() throws Exception {
        Path src = init("lfs");
        Files.writeString(src.resolve("f"), "large content\n");
        hg(src, "--config", "extensions.lfs=", "--config", "lfs.track=all()", "commit", "-A", "-m", "f");
        SafeFiles.deleteTree(src.resolve(".hg/store/lfs"));
        List<List<String>> agents = new CopyOnWriteArrayList<>();
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        servers.add(s);
        s.createContext("/", h -> {
            agents.add(h.getRequestHeaders().get("User-Agent"));
            String body = new String(h.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String oid = body.replaceAll("(?s).*\"oid\":\"([0-9a-f]{64})\".*", "$1");
            byte[] out = ("{\"objects\":[{\"oid\":\"" + oid + "\",\"error\":{\"code\":404}}],\"pad\":\"" + "x".repeat(4000) + "\"}")
                    .getBytes(StandardCharsets.UTF_8);
            h.sendResponseHeaders(200, out.length);
            h.getResponseBody().write(out);
            h.close();
        });
        s.start();
        String url = "http://127.0.0.1:" + s.getAddress().getPort() + "/";
        try (Hg h = open(src, local(), HgLimits.builder().remoteResponseBufferMaxBytes(1000).build())) {
            FetchObjectsResult r = h.fetchObjects().setSource(url).setLfsUrl(url).call();
            assertThat(r.unfetchedObjects()).extracting(UnfetchedObject::reason)
                    .containsExactly(UnfetchedObject.Reason.NOT_AVAILABLE);
        }
        assertThat(agents).containsExactly(List.of("hg4j-lfs-client"));
    }

    // ---- G-2a: only ASCII whitespace is stripped from a standin (NUL is not whitespace)
    @Test
    void aStandinWithOtherControlBytesNamesNoObject() throws Exception {
        Path src = init("std");
        Files.createDirectories(src.resolve(".hglf"));
        Files.writeString(src.resolve(".hglf/big"), "\0" + "a".repeat(40) + "\n");
        hg(src, "commit", "-A", "-m", "s");
        hg(src, "bundle", "-a", "-t", "none-v2", "../s.hg");
        Path dst = work.resolve("dst");
        Hg.init().setDirectory(dst).call().close();
        try (Hg h = open(dst, local(), null)) {
            assertThat(h.unbundle().setSource(work.resolve("s.hg")).call().unfetchedObjects())
                    .extracting(UnfetchedObject::id).containsExactly((String) null);
        }
    }

    // ---- S09 section 8, G-17: a secret-only largefile referenced by a standin in an LFS revision is hidden as well
    @Test
    void aSecretLargefileBehindAnLfsStandinStaysHidden() throws Exception {
        Path src = init("both");
        Files.writeString(src.resolve("big"), "large file content\n");
        String[] both = {"--config", "extensions.largefiles=", "--config", "extensions.lfs=", "--config", "lfs.track=all()",
            "--config", "largefiles.usercache=" + work.resolve("cache")};
        List<String> add = new ArrayList<>(List.of(both));
        add.addAll(List.of("add", "--large", "big"));
        hg(src, add.toArray(String[]::new));
        List<String> ci = new ArrayList<>(List.of(both));
        ci.addAll(List.of("commit", "-m", "big", "--secret"));
        hg(src, ci.toArray(String[]::new));
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1")
                .digest("large file content\n".getBytes(StandardCharsets.UTF_8)));
        OpenRepo repo = OpenRepo.open(src, HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
        try {
            assertThat(repo.requirements()).contains("lfs", "largefiles");
            assertThat(SecretObjects.largefiles(repo).hidden(sha)).isTrue();
        } finally {
            repo.close();
        }
    }

    private void write(Path repo, String file, String data) throws Exception {
        Files.createDirectories(repo.resolve(file).getParent());
        Files.writeString(repo.resolve(file), data);
        hg(repo, "commit", "-A", "-m", file);
    }

    private NodeId node(Path repo) throws Exception {
        return NodeId.fromHex(hg(repo, "log", "-r", ".", "-T", "{node}").strip());
    }

    private MergeOutcome merge(Path repo, NodeId x, NodeId y) throws Exception {
        try (Hg h = open(repo, local(), null)) {
            return h.merge().setP1(x).setP2(y).setUser(USER).setMessage("m").setDate(WHEN).call();
        }
    }

    // ---- G-10 (S13 L-6): identical standin text is not a conflict even if the file revisions differ
    @Test
    void theSameStandinTextFromDifferentHistoriesDoesNotConflict() throws Exception {
        Path r = init("m");
        write(r, ".hglf/big", "1".repeat(40) + "\n");
        write(r, ".hglf/big", "3".repeat(40) + "\n");
        NodeId x = node(r);
        hg(r, "update", "-q", "0");
        write(r, ".hglf/big", "2".repeat(40) + "\n");
        write(r, ".hglf/big", "3".repeat(40) + "\n");
        assertThat(merge(r, x, node(r))).isInstanceOf(MergeOutcome.Created.class);
    }

    // ---- L-18b: an .hglfs larger than 8 MiB is rejected even when a merge creates the new file revision
    @Test
    void aMergeRefusesAnOversizedHglfs() throws Exception {
        Path r = init("m");
        String lines = "a\nb\nc\nd\ne\nf\ng\n";
        write(r, "d/f", lines);
        write(r, "d/f", lines.replace("a\n", "A\n"));
        write(r, ".hglfs", ("# " + "y".repeat(1000) + "\n").repeat(9000));
        NodeId x = node(r);
        hg(r, "update", "-q", "0");
        write(r, "d/f", lines.replace("g\n", "G\n"));
        NodeId y = node(r);
        Files.writeString(r.resolve(".hg/hgrc"), "[extensions]\nlfs =\n");
        assertThatThrownBy(() -> merge(r, x, y)).hasMessageContaining(".hglfs is too large");
    }
}
