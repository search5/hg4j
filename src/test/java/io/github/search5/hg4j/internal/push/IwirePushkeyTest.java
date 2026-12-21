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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.BundleReader;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.exchange.PartParam;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Server behavior for the S07 R-27a, R-27b, R-30a, R-41b and R-71a, S03 H-16a~d and S04 E-99 additions. The expected values are the spec; the hook environment and order were
 * re-observed with hg 7.2 {@code serve --stdio}.
 */
class IwirePushkeyTest {
    private static final String[] HOOKS = {"pretxnopen", "prechangegroup", "pretxnchangegroup", "prepushkey", "pretxnclose-bookmark",
            "pretxnclose-phase", "pretxnclose", "txnabort", "pushkey", "txnclose-bookmark", "txnclose-phase", "txnclose"};

    private Path dir;
    private Path repo;
    private Path log;
    private String c0;
    private String c1;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        dir = SafeFiles.newTempDir("iwire-pk-");
        repo = dir.resolve("r");
        log = dir.resolve("hooks.log");
        assertThat(TestHg.run(dir, "init", repo.toString()).rc()).isZero();
        Files.writeString(repo.resolve("a"), "a\n");
        assertThat(hg("ci", "-qAm", "c1", "-u", "t", "-d", "1 0").rc()).isZero();
        Files.writeString(repo.resolve("a"), "a\nb\n");
        assertThat(hg("ci", "-qm", "c2", "-u", "t", "-d", "2 0").rc()).isZero();
        c0 = hg("log", "-r", "0", "-T", "{node}").out().trim();
        c1 = hg("log", "-r", "1", "-T", "{node}").out().trim();
        hgrc("");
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

    /** Each hook appends one line with its name and several environment variables. {@code extra} is additional lines inside {@code [hooks]}. */
    private void hgrc(String extra) throws IOException {
        StringBuilder s = new StringBuilder("[phases]\npublish = False\n[hooks]\n");
        for (String h : HOOKS) {
            s.append(h).append(".t = echo \"").append(h)
                    .append(" $HG_NAMESPACE|$HG_KEY|$HG_BOOKMARK|$HG_RET|$HG_PUSHKEYCOMPAT|$HG_SOURCE|$HG_BUNDLE2\" >> ").append(log)
                    .append("; echo out-").append(h).append('\n');
        }
        Files.writeString(repo.resolve(".hg/hgrc"), s.append(extra).toString());
    }

    private List<String> log() throws IOException {
        return Files.exists(log) ? Files.readAllLines(log) : List.of();
    }

    /** A short list that keeps only the name, key, bookmark and RET. */
    private List<String> shortLog() throws IOException {
        List<String> out = new ArrayList<>();
        for (String l : log()) {
            int sp = l.indexOf(' ');
            String[] f = l.substring(sp + 1).split("\\|", -1);
            StringBuilder b = new StringBuilder(l.substring(0, sp));
            if (!f[1].isEmpty()) {
                b.append(' ').append(f[1]);
            }
            if (!f[2].isEmpty()) {
                b.append(" =").append(f[2]);
            }
            if (!f[3].isEmpty()) {
                b.append(" ret=").append(f[3]);
            }
            out.add(b.toString());
        }
        return out;
    }

    // ------------------------------------------------------------------ requests

    private record P(String type, List<PartParam> params, byte[] data) {}

    private static P caps(String text) {
        return new P("REPLYCAPS", List.of(), text.getBytes(StandardCharsets.UTF_8));
    }

    private static P caps() {
        return caps("HG20\nerror=abort,pushkey,pushraced\npushkey\nbookmarks");
    }

    private static P pushkey(boolean mandatory, String ns, byte[] key, String old, String neu) {
        return new P(mandatory ? "PUSHKEY" : "pushkey", List.of(PartParam.mandatory("namespace", ns),
                new PartParam(true, "key".getBytes(StandardCharsets.US_ASCII), key), PartParam.mandatory("old", old),
                PartParam.mandatory("new", neu)), new byte[0]);
    }

    private static P pushkey(boolean mandatory, String ns, String key, String old, String neu) {
        return pushkey(mandatory, ns, key.getBytes(StandardCharsets.UTF_8), old, neu);
    }

    private static P bookmarks(String... nameNode) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (int i = 0; i < nameNode.length; i += 2) {
            b.writeBytes(HexFormat.of().parseHex(nameNode[i + 1]));
            byte[] n = nameNode[i].getBytes(StandardCharsets.UTF_8);
            b.write(n.length >> 8);
            b.write(n.length);
            b.writeBytes(n);
        }
        return new P("BOOKMARKS", List.of(), b.toByteArray());
    }

    private PushResponse push(P... parts) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
            for (P p : parts) {
                w.writePart(p.type(), p.params(), p.data());
            }
            w.finish();
        }
        OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
        return new PushReceiver(open, new PushPolicy()).unbundle(new UnbundleRequest(new ByteArrayInputStream(out.toByteArray())));
    }

    private record R(String type, boolean mandatory, List<PartParam> params, String data) {
        String param(String name) {
            for (PartParam p : params) {
                if (new String(p.key(), StandardCharsets.ISO_8859_1).equals(name)) {
                    return new String(p.value(), StandardCharsets.ISO_8859_1);
                }
            }
            return null;
        }

        List<String> names() {
            return params.stream().map(p -> new String(p.key(), StandardCharsets.ISO_8859_1) + (p.mandatory() ? "!" : "")).toList();
        }
    }

    private static List<R> parts(PushResponse r) throws IOException {
        List<R> out = new ArrayList<>();
        try (BundleReader rd = BundleReader.open(new ByteArrayInputStream(r.bodyBytes()), ExchangeLimits.defaults())) {
            Part p;
            while ((p = rd.nextPart()) != null) {
                out.add(new R(p.kind(), p.mandatory(), p.params(), new String(p.payload().readAllBytes(), StandardCharsets.UTF_8)));
            }
        }
        return out;
    }

    private static R error(List<R> parts) {
        return parts.stream().filter(p -> p.type().startsWith("error:")).findFirst().orElseThrow();
    }

    private String bookmarksFile() throws IOException {
        Path f = repo.resolve(".hg/bookmarks");
        return Files.exists(f) ? Files.readString(f) : "";
    }

    // ------------------------------------------------------------------ R-30a, E-99

    @Test
    void failedMandatoryPushkeyAnswersByThePeerReplycaps() throws Exception {
        P bad = pushkey(true, "bookmarks", "m", c0, c1);
        for (P[] req : new P[][] {{bad}, {caps(), bad}, {caps("HG20\nerror=pushkey"), bad}}) {
            R e = error(parts(push(req)));
            assertThat(e.type()).isEqualTo("error:pushkey");
            assertThat(e.names()).containsExactly("in-reply-to!", "namespace", "key", "new", "old");
            assertThat(e.param("in-reply-to")).isEqualTo(String.valueOf(req.length - 1));
        }
        for (String text : new String[] {"HG20\npushkey", "HG20\nerror=abort", ""}) {
            R e = error(parts(push(caps(text), bad)));
            assertThat(e.type()).as(text).isEqualTo("error:abort");
            assertThat(e.param("message")).isEqualTo("failed to update value for \"bookmarks/m\"");
        }
        assertThat(bookmarksFile()).isEmpty();
    }

    @Test
    void theAnswerCarriesTheReceivedKeyBytes() throws Exception {
        byte[] key = {(byte) 0xed, (byte) 0xa0, (byte) 0x80, (byte) 0xff};
        String latin = new String(key, StandardCharsets.ISO_8859_1);
        R abort = error(parts(push(caps("HG20"), pushkey(true, "bookmarks", key, c0, c1))));
        assertThat(abort.param("message")).isEqualTo("failed to update value for \"bookmarks/" + latin + "\"");
        R pk = error(parts(push(caps(), pushkey(true, "bookmarks", key, c0, c1))));
        assertThat(pk.param("key")).isEqualTo(latin);
    }

    @Test
    void aPrepushkeyShellRejectionFailsOnlyThatPart() throws Exception {
        hgrc("prepushkey.no = echo nope; exit 1\n");
        R e = error(parts(push(caps(), pushkey(true, "bookmarks", "m", "", c0))));
        assertThat(e.type()).isEqualTo("error:pushkey");
        assertThat(shortLog()).containsExactly("pretxnopen", "prepushkey m", "txnabort");
        Files.delete(log);
        e = error(parts(push(caps("HG20"), pushkey(true, "bookmarks", "m", "", c0))));
        assertThat(e.type()).isEqualTo("error:abort");
        Files.delete(log);
        List<R> ok = parts(push(caps(), pushkey(false, "bookmarks", "m", "", c0)));
        R reply = ok.stream().filter(p -> p.type().equals("reply:pushkey")).findFirst().orElseThrow();
        assertThat(reply.param("return")).isEqualTo("0");
        assertThat(ok.toString()).contains("pushkey-abort: prepushkey.no hook exited with status 1");
        assertThat(shortLog()).containsExactly("pretxnopen", "prepushkey m", "pretxnclose", "txnclose");
        assertThat(bookmarksFile()).isEmpty();
    }

    // ------------------------------------------------------------------ R-71a

    @Test
    void outputOfAPartFollowsItsReplyAndTheRestHasNoInReplyTo() throws Exception {
        List<R> res = parts(push(caps(), pushkey(true, "bookmarks", "p1", "", c0)));
        assertThat(res).extracting(R::type).containsExactly("reply:pushkey", "output", "output");
        assertThat(res.get(1).param("in-reply-to")).isEqualTo("1");
        assertThat(res.get(1).data()).isEqualTo("out-prepushkey\n");
        assertThat(res.get(2).param("in-reply-to")).isNull();
        assertThat(res.get(2).data()).isEqualTo(
                "out-pretxnclose-bookmark\nout-pretxnclose\nout-pushkey\nout-txnclose-bookmark\nout-txnclose\n");
    }

    @Test
    void aFailedMandatoryPartHasItsOutputThenTheRestThenTheError() throws Exception {
        List<R> res = parts(push(caps(), pushkey(true, "bookmarks", "m", c0, c1)));
        assertThat(res).extracting(R::type).containsExactly("output", "output", "error:pushkey");
        assertThat(res.get(0).param("in-reply-to")).isEqualTo("1");
        assertThat(res.get(1).param("in-reply-to")).isNull();
        assertThat(res.get(1).data()).contains("out-txnabort").contains("out-pushkey");
    }

    // ------------------------------------------------------------------ H-16a, H-16b, H-16c, R-27b

    @Test
    void pushkeyPartsRunTheHooksForAnyNamespaceWithABarePostEnvironment() throws Exception {
        for (String ns : new String[] {"obsolete", "foo"}) {
            Files.deleteIfExists(log);
            List<R> res = parts(push(caps(), pushkey(false, ns, "k", "", "v")));
            assertThat(res.get(0).param("return")).isEqualTo("0");
            assertThat(log()).containsExactly("pretxnopen ||||||", "prepushkey " + ns + "|k||||serve|1", "pretxnclose ||||" + "|serve|1",
                    "pushkey " + ns + "|k||0|||", "txnclose ||||" + "|serve|1");
        }
    }

    @Test
    void postHooksRunAfterAnAbortWithTheResultOfEachPart() throws Exception {
        push(caps(), pushkey(true, "bookmarks", "p1", "", c0), pushkey(true, "bookmarks", "a@b", "", c0));
        assertThat(shortLog()).containsExactly("pretxnopen", "prepushkey p1", "prepushkey a@b", "txnabort", "pushkey p1 ret=1",
                "pushkey a@b ret=0");
        assertThat(bookmarksFile()).isEmpty();
    }

    @Test
    void anUnchangedValueStillCountsAsABookmarkUpdate() throws Exception {
        assertThat(hg("bookmark", "-r", "0", "same").rc()).isZero();
        for (P p : new P[] {pushkey(true, "bookmarks", "nosuch", "", ""), pushkey(true, "bookmarks", "same", c0, c0),
                bookmarks("nosuch", "ff".repeat(20)), bookmarks("same", c0)}) {
            Files.deleteIfExists(log);
            PushResponse r = push(caps(), p);
            assertThat(r.rejected()).isFalse();
            assertThat(r.bookmarkMoves()).isEmpty();
            assertThat(shortLog()).extracting(l -> l.split(" ")[0]).containsExactly("pretxnopen", "prepushkey", "pretxnclose-bookmark",
                    "pretxnclose", "pushkey", "txnclose-bookmark", "txnclose");
        }
        assertThat(bookmarksFile()).isEqualTo(c0 + " same\n");
    }

    @Test
    void thePushkeyCommandCountsAnUnchangedValueToo() throws Exception {
        assertThat(hg("bookmark", "-r", "0", "same").rc()).isZero();
        for (String[] a : new String[][] {{"nosuch", "", ""}, {"same", c0, c0}}) {
            Files.deleteIfExists(log);
            OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
            PushResponse r = new PushReceiver(open, new PushPolicy())
                    .pushkey(new PushkeyRequest("bookmarks", a[0].getBytes(StandardCharsets.UTF_8), a[1], a[2]));
            assertThat(new String(r.bodyBytes(), StandardCharsets.UTF_8)).startsWith("1\n");
            assertThat(shortLog()).extracting(l -> l.split(" ")[0]).containsExactly("prepushkey", "pretxnopen", "pretxnclose-bookmark",
                    "pretxnclose", "txnclose-bookmark", "txnclose", "pushkey");
        }
    }

    // ------------------------------------------------------------------ R-27a

    @Test
    void mixedPartsRunTheHooksInPartOrderAndNameOrder() throws Exception {
        List<R> res = parts(push(caps(), bookmarks("b1", c0), pushkey(true, "bookmarks", "p1", "", c0),
                pushkey(true, "bookmarks", "p2", "", c0), bookmarks("b3", c0, "b2", c0), pushkey(true, "bookmarks", "p3", "", c0)));
        assertThat(res).filteredOn(p -> p.type().equals("reply:pushkey")).extracting(p -> p.param("in-reply-to"))
                .containsExactly("2", "3", "5");
        assertThat(shortLog()).extracting(l -> l.replaceAll(" ret=.", "")).containsExactly("pretxnopen", "prepushkey b1",
                "prepushkey p1", "prepushkey p2", "prepushkey b3", "prepushkey b2", "prepushkey p3", "pretxnclose-bookmark =b1",
                "pretxnclose-bookmark =b2", "pretxnclose-bookmark =b3", "pretxnclose-bookmark =p1", "pretxnclose-bookmark =p2",
                "pretxnclose-bookmark =p3", "pretxnclose", "pushkey b1", "pushkey p1", "pushkey p2", "pushkey b3", "pushkey b2",
                "pushkey p3", "txnclose-bookmark =b1", "txnclose-bookmark =b2", "txnclose-bookmark =b3", "txnclose-bookmark =p1",
                "txnclose-bookmark =p2", "txnclose-bookmark =p3", "txnclose");
    }

    @Test
    void partsAroundAChangegroupKeepTheObservedOrder() throws Exception {
        Path src = dir.resolve("src");
        assertThat(TestHg.run(dir, "clone", "-q", "--pull", repo.toString(), src.toString()).rc()).isZero();
        Files.writeString(src.resolve("a"), "new\n");
        assertThat(TestHg.run(src, "-R", src.toString(), "ci", "-qm", "c3", "-u", "t", "-d", "3 0").rc()).isZero();
        String c2 = TestHg.run(src, "-R", src.toString(), "log", "-r", "tip", "-T", "{node}").out().trim();
        Path b = dir.resolve("c.hg");
        assertThat(TestHg.run(src, "-R", src.toString(), "bundle", "-q", "--base", c1, "-r", "tip", "-t", "none-v2", b.toString()).rc())
                .isZero();
        byte[] cg = null;
        try (BundleReader rd = BundleReader.open(new ByteArrayInputStream(Files.readAllBytes(b)), ExchangeLimits.defaults())) {
            for (Part p = rd.nextPart(); p != null; p = rd.nextPart()) {
                if (p.kind().equals("changegroup")) {
                    cg = p.payload().readAllBytes();
                }
            }
        }
        P changegroup = new P("CHANGEGROUP", List.of(PartParam.mandatory("version", "02")), cg);
        assertThat(error(parts(push(caps(), pushkey(true, "bookmarks", "early", "", c2), changegroup))).type())
                .isEqualTo("error:pushkey");
        Files.deleteIfExists(log);
        List<R> res = parts(push(caps(), bookmarks("b1", c0), pushkey(true, "bookmarks", "p1", "", c0), changegroup,
                pushkey(true, "bookmarks", "p2", "", c2), bookmarks("b2", c2, "b3", c0), pushkey(true, "bookmarks", "p3", "", c0)));
        assertThat(res).filteredOn(p -> p.type().startsWith("reply:")).extracting(p -> p.param("in-reply-to"))
                .containsExactly("2", "3", "4", "6");
        List<String> got = shortLog().stream().map(l -> l.replaceAll(" ret=.", "")).toList();
        assertThat(got).filteredOn(l -> !l.contains("-phase")).containsExactly("pretxnopen", "prepushkey b1", "prepushkey p1",
                "prechangegroup", "pretxnchangegroup", "prepushkey p2", "prepushkey b2", "prepushkey b3", "prepushkey p3",
                "pretxnclose-bookmark =b1", "pretxnclose-bookmark =b2", "pretxnclose-bookmark =b3", "pretxnclose-bookmark =p1",
                "pretxnclose-bookmark =p2", "pretxnclose-bookmark =p3", "pretxnclose", "pushkey b1", "pushkey p1", "pushkey p2",
                "pushkey b2", "pushkey b3", "pushkey p3", "txnclose-bookmark =b1", "txnclose-bookmark =b2", "txnclose-bookmark =b3",
                "txnclose-bookmark =p1", "txnclose-bookmark =p2", "txnclose-bookmark =p3", "txnclose");
        assertThat(got.indexOf("pretxnclose-phase")).isBetween(got.indexOf("pretxnclose-bookmark =p3") + 1, got.indexOf("pretxnclose") - 1);
    }

    // ------------------------------------------------------------------ R-41b

    private static P checkPhases(int phase, byte[] node) {
        return new P("CHECK:PHASES", List.of(), ByteBuffer.allocate(24).putInt(phase).put(node).array());
    }

    @Test
    void checkPhasesNumbers() throws Exception {
        byte[] n = HexFormat.of().parseHex(c0);
        String[] names = {"public", "secret", "archived", "internal"};
        int[] nums = {0, 2, 32, 96};
        for (int i = 0; i < nums.length; i++) {
            R e = error(parts(push(caps(), checkPhases(nums[i], n))));
            assertThat(e.type()).isEqualTo("error:pushraced");
            assertThat(e.param("message")).endsWith("(" + c0.substring(0, 12) + " is draft expected " + names[i] + ")");
        }
        assertThat(push(caps(), checkPhases(1, n)).rejected()).isFalse();
        assertThat(push(caps(), checkPhases(0, new byte[20])).rejected()).isFalse();
        assertThat(error(parts(push(caps(), checkPhases(1, new byte[20])))).param("message"))
                .endsWith("(000000000000 is public expected draft)");
        for (int bad : new int[] {3, 7, 1000, -1}) {
            for (byte[] node : new byte[][] {n, new byte[20]}) {
                assertThat(push(caps(), checkPhases(bad, node)).kind()).as("%d", bad).isEqualTo(PushResponse.Kind.FAIL);
            }
        }
        assertThat(error(parts(push(caps(), new P("CHECK:PHASES", List.of(), new byte[23])))).param("message"))
                .isEqualTo("bad phase-heads stream");
        assertThat(push(caps(), new P("CHECK:PHASES", List.of(), new byte[0])).rejected()).isFalse();
    }
}
