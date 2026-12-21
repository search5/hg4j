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
package io.github.search5.hg4j.internal.push;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.PartParam;
import io.github.search5.hg4j.internal.query.ObsStore;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.Transaction;
import io.github.search5.hg4j.internal.write.BookmarkWriter;
import io.github.search5.hg4j.internal.write.PhaseWriter;
import io.github.search5.hg4j.internal.write.Pushkey;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** AUD-B2c: mismatches found by comparing the S10 rule statements with the code line by line. */
class AudB2cS10Test {
    private Path dir;
    private Path repo;
    private String c0;
    private String c1;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        dir = SafeFiles.newTempDir("audb2c-");
        repo = dir.resolve("r");
        assertThat(TestHg.run(dir, "init", repo.toString()).rc()).isZero();
        Files.writeString(repo.resolve("a"), "a\n");
        assertThat(hg("ci", "-qAm", "c1", "-u", "t", "-d", "1 0").rc()).isZero();
        Files.writeString(repo.resolve("a"), "a\nb\n");
        assertThat(hg("ci", "-qm", "c2", "-u", "t", "-d", "2 0").rc()).isZero();
        c0 = hg("log", "-r", "0", "-T", "{node}").out().trim();
        c1 = hg("log", "-r", "1", "-T", "{node}").out().trim();
        Files.writeString(repo.resolve(".hg/hgrc"), "[phases]\npublish = False\n");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (dir != null) {
            SafeFiles.deleteTree(dir);
        }
    }

    private TestHg.Out hg(String... a) throws Exception {
        List<String> args = new ArrayList<>(List.of("-R", repo.toString()));
        args.addAll(Arrays.asList(a));
        return TestHg.run(repo, args.toArray(String[]::new));
    }

    private OpenRepo open() throws Exception {
        return OpenRepo.open(repo, HgEnvironment.builder().build());
    }

    private String bookmarks() throws IOException {
        Path f = repo.resolve(".hg/bookmarks");
        return Files.exists(f) ? Files.readString(f) : "";
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** B-57: through the pushkey command too, a name that can be read as a revision specifier is neither created nor moved, while deletion is accepted. */
    @Test
    void thePushkeyCommandRefusesNamesThatReadAsRevisions() throws Exception {
        for (String name : new String[] {"tip", ".", "null", "a:b", "5", "-1"}) {
            assertThat(Pushkey.bookmark(open(), null, 10_000, true, utf8(name), "", c0)).as(name).isFalse();
        }
        assertThat(bookmarks()).isEmpty();
        Files.writeString(repo.resolve(".hg/bookmarks"), c0 + " a:b\n");
        assertThat(Pushkey.bookmark(open(), null, 10_000, true, utf8("a:b"), c0, c1)).isFalse();
        assertThat(Pushkey.bookmark(open(), null, 10_000, true, utf8("a:b"), c0, "")).isTrue();
        assertThat(bookmarks()).isEmpty();
    }

    /** B-59a, B-90: if another write changed the value to the same one while waiting for the lock, then c = new, so the answer is 1. */
    @Test
    void aPhasePushkeyThatLosesTheRaceToTheSameValueAnswersTrue() throws Exception {
        RepoLayout layout = open().layout();
        CompletableFuture<Boolean> answer;
        try (Transaction tx = Transaction.open(layout, "phase", List.of(), 10_000)) {
            OpenRepo other = open();
            answer = CompletableFuture.supplyAsync(() -> {
                try {
                    return Pushkey.phase(other, null, 30_000, true, HexFormat.of().parseHex(c1), 1, 0);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            Thread.sleep(500);
            PhaseWriter.publish(tx, new byte[0]);
            tx.commit();
        }
        assertThat(answer.get(60, TimeUnit.SECONDS)).isTrue();
    }

    /** D-1: a pushkey part also does not change the phase of a changeset outside the range the server exposes (hidden). */
    @Test
    void thePushkeyPartDoesNotPublishAHiddenChangeset() throws Exception {
        assertThat(hg("update", "-q", "-r", "0").rc()).isZero();
        assertThat(hg("--config", "experimental.evolution=all", "debugobsolete", c1).rc()).isZero();
        byte[] before = Files.readAllBytes(repo.resolve(".hg/store/phaseroots"));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
            w.writePart("REPLYCAPS", List.of(), utf8("HG20\nerror=abort,pushkey,pushraced\npushkey"));
            w.writePart("pushkey", List.of(PartParam.mandatory("namespace", "phases"), PartParam.mandatory("key", c1),
                    PartParam.mandatory("old", "1"), PartParam.mandatory("new", "0")), new byte[0]);
            w.finish();
        }
        new PushReceiver(open(), new PushPolicy()).unbundle(new UnbundleRequest(new ByteArrayInputStream(out.toByteArray()))).bodyBytes();
        assertThat(Files.readAllBytes(repo.resolve(".hg/store/phaseroots"))).isEqualTo(before);
    }

    private String phaseHeadsPush(String node, int phase) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
            w.writePart("REPLYCAPS", List.of(), utf8("HG20\nerror=abort,pushkey,pushraced\npushkey"));
            w.writePart("phase-heads", List.of(), ByteBuffer.allocate(24).putInt(phase).put(HexFormat.of().parseHex(node)).array());
            w.finish();
        }
        return new String(new PushReceiver(open(), new PushPolicy()).unbundle(new UnbundleRequest(
                new ByteArrayInputStream(out.toByteArray()))).bodyBytes(), StandardCharsets.ISO_8859_1);
    }

    /** D-1 (phase-heads part): a hidden draft cannot be made public and the answer is the same as for a nonexistent node (hg 7.2 makes it public). */
    @Test
    void thePhaseHeadsPartDoesNotPublishAHiddenChangeset() throws Exception {
        assertThat(hg("update", "-q", "-r", "0").rc()).isZero();
        assertThat(hg("--config", "experimental.evolution=all", "debugobsolete", c1).rc()).isZero();
        byte[] before = Files.readAllBytes(repo.resolve(".hg/store/phaseroots"));
        String hidden = phaseHeadsPush(c1, 0);
        String missing = phaseHeadsPush("12".repeat(20), 0);
        assertThat(hidden).isEqualTo(missing);
        assertThat(Files.readAllBytes(repo.resolve(".hg/store/phaseroots"))).isEqualTo(before);
    }

    /** Moving a visible draft to public works as before. */
    @Test
    void thePhaseHeadsPartStillPublishesAVisibleDraft() throws Exception {
        assertThat(phaseHeadsPush(c1, 0)).doesNotContain("ERROR");
        assertThat(hg("log", "-r", c1, "-T", "{phase}").out()).isEqualTo("public");
    }

    /** A secret entry without proof gets the same answer as a nonexistent node (the existing rule). */
    @Test
    void thePhaseHeadsPartHidesAnUnprovenSecretLikeAMissingNode() throws Exception {
        assertThat(hg("phase", "-s", "-f", "-r", "1").rc()).isZero();
        byte[] before = Files.readAllBytes(repo.resolve(".hg/store/phaseroots"));
        assertThat(phaseHeadsPush(c1, 0)).isEqualTo(phaseHeadsPush("12".repeat(20), 0));
        assertThat(Files.readAllBytes(repo.resolve(".hg/store/phaseroots"))).isEqualTo(before);
    }

    private static byte[] marker(String precursor) {
        ByteBuffer b = ByteBuffer.allocate(4 + 8 + 2 + 2 + 3 + 20);
        b.putInt(b.capacity()).putDouble(0).putShort((short) 0).putShort((short) 0).put((byte) 0).put((byte) 3).put((byte) 0);
        b.put(HexFormat.of().parseHex(precursor));
        return b.array();
    }

    /** B-70: a file of 0 or 1 byte has no markers whatever the version byte is (real hg 7.2 behaves the same). */
    @Test
    void aOneByteObsstoreHasNoMarkers() throws Exception {
        Path f = dir.resolve("obsstore");
        Files.write(f, new byte[] {5});
        assertThat(ObsStore.read(f)).isEmpty();
        Files.write(f, new byte[] {5, 0});
        assertThatThrownBy(() -> ObsStore.read(f)).hasMessageContaining("unknown version 5");
    }

    /** B-74: when a journal exists, only the obsstore length recorded in the journal is read; damage within that range, and truncation without a journal, are errors. */
    @Test
    void anObsstoreBeingWrittenIsReadUpToTheJournaledLength() throws Exception {
        Path f = dir.resolve("obsstore");
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(1);
        o.writeBytes(marker(c0));
        int committed = o.size();
        o.write(marker(c1), 0, 11);
        Files.write(f, o.toByteArray());
        assertThatThrownBy(() -> ObsStore.read(f)).hasMessageContaining("truncated");
        Files.writeString(dir.resolve("journal"), "00changelog.i\u0000128\nobsstore\u0000" + committed + "\n");
        assertThat(ObsStore.read(f)).hasSize(1);
        Files.writeString(dir.resolve("journal"), "obsstore\u0000" + (committed - 2) + "\n");
        assertThatThrownBy(() -> ObsStore.read(f)).hasMessageContaining("truncated");
        Files.writeString(dir.resolve("journal"), "obsstore\u00000\n");
        assertThat(ObsStore.read(f)).isEmpty();
    }

    /** B-40: when one name contains several forbidden characters, the report follows the table order (: NUL newline), as in real hg 7.2. */
    @Test
    void theColonIsReportedBeforeALineBreak() {
        assertThatThrownBy(() -> BookmarkWriter.checkName(utf8("a\nb:c"), null)).hasMessage("':' cannot be used in a name");
    }

    /** B-13: the text for something that does not exist (including a secret changeset referred to without being named explicitly) is {@code unknown revision '<text>'}. */
    @Test
    void anUnknownPhaseTargetIsNamed() throws Exception {
        String absent = "12".repeat(20);
        assertThatThrownBy(() -> PhaseWriter.move(open(), null, 10_000, false, List.of(HexFormat.of().parseHex(absent)), 0, false))
                .hasMessage("unknown revision '" + absent + "'");
    }

    /** B-7: the phaseroots written by a commit are also the minimal roots in ascending revision order, and a line for an unknown node disappears (B-3). */
    @Test
    void aCommitRewritesPhaserootsInOrder() throws Exception {
        assertThat(hg("phase", "-p", "-r", "0").rc()).isZero();
        Files.writeString(repo.resolve(".hg/store/phaseroots"), "2 " + c1 + "\n2 " + "ab".repeat(20) + "\n");
        String node;
        try (Hg h = Hg.open(repo)) {
            node = h.commit().setParent(new io.github.search5.hg4j.write.ParentSpec.Node(io.github.search5.hg4j.NodeId.fromHex(c0)))
                    .setUser(new io.github.search5.hg4j.HgUser("t <t@x>")).setMessage("side")
                    .addChange(new io.github.search5.hg4j.write.FileChange.Put("s",
                            io.github.search5.hg4j.FileContent.of(new byte[] {1}), null))
                    .call().node().toHex();
        }
        assertThat(Files.readString(repo.resolve(".hg/store/phaseroots"))).isEqualTo("1 " + node + "\n2 " + c1 + "\n");
    }

    /** B-110, B-111: a diverged name whose body is an excluded target is not copied into a fork either. */
    @Test
    void forkLeavesOutDivergentNamesOfAnExcludedBody() throws Exception {
        assertThat(hg("phase", "-p", "-r", "1").rc()).isZero();
        Files.writeString(repo.resolve(".hg/bookmarks"), c0 + " keep\n" + c0 + " reserved\n" + c0 + " reserved@x\n");
        Path forked = dir.resolve("forked");
        var env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allowLocalSources(true).build())
                .bookmarkExclusion("reserved"::equals);
        try (Hg h = Hg.open(repo, OpenOptions.defaults().environment(env.build()))) {
            h.fork().setDestination(forked).call();
        }
        assertThat(Files.readString(forked.resolve(".hg/bookmarks"))).isEqualTo(c0 + " keep\n");
    }

    /** B-52, B-54: diverged names sent by the remote are not fetched (same as pull from a local path). */
    @Test
    void aDivergentNameFromARemoteIsNotTaken() throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", h -> {
            String q = h.getRequestURI().getRawQuery();
            String cmd = q.replaceFirst("^cmd=", "").replaceFirst("&.*", "");
            String body = switch (cmd) {
                case "capabilities" -> "lookup pushkey known";
                case "heads" -> c1 + "\n";
                case "known" -> "1";
                case "listkeys" -> q.contains("bookmarks") || String.valueOf(h.getRequestHeaders().getFirst("X-HgArg-1")).contains("bookmarks")
                        ? "m@evil\t" + c0 + "\nok\t" + c0 : "publishing\tTrue";
                default -> "";
            };
            byte[] b = utf8(body);
            h.getResponseHeaders().add("Content-Type", "application/mercurial-0.1");
            h.sendResponseHeaders(200, b.length == 0 ? -1 : b.length);
            h.getResponseBody().write(b);
            h.close();
        });
        s.start();
        try {
            var env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build());
            try (Hg h = Hg.open(repo, OpenOptions.defaults().environment(env.build()))) {
                h.pull().setSource("http://127.0.0.1:" + s.getAddress().getPort() + "/").call();
            }
        } finally {
            s.stop(0);
        }
        assertThat(bookmarks()).isEqualTo(c0 + " ok\n");
    }
}
