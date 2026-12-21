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

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.BundleReader;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.push.PushPolicy;
import io.github.search5.hg4j.internal.push.PushReceiver;
import io.github.search5.hg4j.internal.push.UnbundleRequest;
import io.github.search5.hg4j.internal.query.ObsMarker;
import io.github.search5.hg4j.internal.write.ObsMarkerCodec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * S17 U1, U4: hiding is reflected directly in wire responses, and cycles and skipping behave as expected (RT-6, RT-13, RT-45, RT-47, RT-59).
 */
class ObsWireGapTest {
    private static final String Z = "0".repeat(40);
    private static final String TIP = "bad81ee0f28c44af83e0a2de782d0e667afbcfd7";
    private static final HexFormat HEX = HexFormat.of();

    private static ObsMarker mark(byte[] pre, double time, byte[]... succ) {
        return new ObsMarker(pre, List.of(succ), 0, time, 0, null, new ArrayList<>());
    }

    private static byte[] part(ObsMarker... ms) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(1);
        for (ObsMarker m : ms) {
            o.writeBytes(ObsMarkerCodec.encodeV1(m));
        }
        return o.toByteArray();
    }

    private static byte[] node(String hex) {
        return HEX.parseHex(hex);
    }

    private static byte[] body(byte[]... parts) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
            w.writePart("REPLYCAPS", List.of(), "HG20\nchangegroup=01,02,03\nobsmarkers=V0,V1".getBytes(StandardCharsets.ISO_8859_1));
            for (byte[] p : parts) {
                w.writePart("obsmarkers", List.of(), p);
            }
            w.finish();
        }
        return out.toByteArray();
    }

    private static boolean send(WireFixture f, byte[] bundle) throws Exception {
        PushPolicy p = new PushPolicy();
        p.evolutionExchange = true;
        return new PushReceiver(f.open(), p).unbundle(new UnbundleRequest(new ByteArrayInputStream(bundle))).rejected();
    }

    /** The working directory parent is excluded from hiding, so the parent is cleared first. */
    private static void releaseWorkingCopy(WireFixture f) throws Exception {
        assertThat(TestHg.run(f.repo, "-R", f.repo.toString(), "update", "-q", "null").rc()).isZero();
    }

    private static String hgOut(WireFixture f, String... a) throws Exception {
        String[] all = new String[a.length + 3];
        all[0] = "-R";
        all[1] = f.repo.toString();
        all[2] = "--hidden";
        System.arraycopy(a, 0, all, 3, a.length);
        return TestHg.run(f.repo, all).out().trim();
    }

    @Test
    void aMarkerThatHidesTheTipShowsInTheNextReadsAndARolledBackRequestDoesNot() throws Exception { // RT-13, RT-45
        Assumptions.assumeTrue(TestHg.available());
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            f.options.push.evolutionExchange = true;
            releaseWorkingCopy(f);
            String heads0 = f.text(f.http("heads")).trim();
            assertThat(heads0).contains(TIP);
            String branchmap0 = f.text(f.http("branchmap"));
            assertThat(f.text(f.http("known", "nodes", TIP))).isEqualTo("1");
            // a request that is refused after the marker part leaves the readers as they were
            byte[] hideTip = part(mark(node(TIP), 1.0, node("ab".repeat(20))));
            ByteArrayOutputStream bad = new ByteArrayOutputStream();
            try (Bundle2Writer w = Bundle2Writer.create(bad, Bundle2Writer.Compression.NONE)) {
                w.writePart("REPLYCAPS", List.of(), "HG20\nchangegroup=01,02,03\nobsmarkers=V0,V1".getBytes(StandardCharsets.ISO_8859_1));
                w.writePart("obsmarkers", List.of(), hideTip);
                w.writePart("obsmarkers", List.of(), new byte[] {9});
                w.finish();
            }
            assertThat(send(f, bad.toByteArray())).isTrue();
            assertThat(f.text(f.http("heads")).trim()).isEqualTo(heads0);
            assertThat(f.text(f.http("known", "nodes", TIP))).isEqualTo("1");
            assertThat(f.text(f.http("branchmap"))).isEqualTo(branchmap0);
            // the accepted request hides it at once, on the same open repository
            assertThat(send(f, body(hideTip))).isFalse();
            assertThat(f.text(f.http("heads"))).doesNotContain(TIP);
            assertThat(f.text(f.http("known", "nodes", TIP))).isEqualTo("0");
            assertThat(f.text(f.http("branchmap"))).doesNotContain(TIP);
            assertThat(f.text(f.http("lookup", "key", TIP))).startsWith("0 ");
            // the effect is not stored: once the changeset is public the next read shows it again
            assertThat(TestHg.run(f.repo, "-R", f.repo.toString(), "--hidden", "phase", "--public", "-r", TIP).rc()).isLessThanOrEqualTo(1);
            assertThat(f.text(f.http("heads"))).contains(TIP);
            assertThat(f.text(f.http("known", "nodes", TIP))).isEqualTo("1");
        }
    }

    @Test
    void aHiddenChangesetIsNotInTheChangegroup() throws Exception { // RT-47
        Assumptions.assumeTrue(TestHg.available());
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            f.options.push.evolutionExchange = true;
            releaseWorkingCopy(f);
            String caps = "HG20,bundle2=" + java.net.URLEncoder.encode("HG20\nchangegroup=01,02\nlistkeys\nphases=heads\nobsmarkers=V0,V1", StandardCharsets.UTF_8);
            byte[] withTip = changegroup(f, caps, TIP);
            assertThat(indexOf(withTip, node(TIP))).isNotNegative();
            // the tip is hidden; its parent is the visible head and the changegroup does not carry the tip
            String parent = TestHg.run(f.repo, "-R", f.repo.toString(), "log", "-r", TIP + "^", "-T", "{node}").out().trim();
            assertThat(send(f, body(part(mark(node(TIP), 1.0, node("ab".repeat(20))))))).isFalse();
            byte[] without = changegroup(f, caps, parent);
            assertThat(indexOf(without, node(TIP))).isNegative();
            assertThat(f.text(f.http("heads"))).doesNotContain(TIP);
        }
    }

    private static byte[] changegroup(WireFixture f, String caps, String head) throws Exception {
        WireReplay.Got g = f.http("getbundle", "bundlecaps", caps, "common", Z, "heads", head, "obsmarkers", "1", "cg", "1");
        try (BundleReader r = BundleReader.open(new ByteArrayInputStream(g.data()), ExchangeLimits.defaults())) {
            Part p;
            while ((p = r.nextPart()) != null) {
                byte[] b = p.payloadBytes();
                if (p.kind().equals("changegroup")) {
                    return b;
                }
            }
        }
        throw new AssertionError("no changegroup part");
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    @Test
    @Timeout(120)
    void cyclesAndALongChainAreReadAndTheReadsEnd() throws Exception { // RT-6
        Assumptions.assumeTrue(TestHg.available());
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            f.options.push.evolutionExchange = true;
            byte[] x = node("11".repeat(20));
            byte[] y = node("22".repeat(20));
            byte[] t = node(TIP);
            assertThat(send(f, body(part(mark(x, 1.0, x), mark(x, 2.0, y), mark(y, 3.0, x), mark(t, 4.0, t))))).isFalse();
            // a chain of 10000 links ending at the tip
            List<ObsMarker> chain = new ArrayList<>();
            byte[] prev = node(String.format("%040x", 1L << 40));
            for (int i = 0; i < 10_000; i++) {
                byte[] next = i == 9_999 ? t : node(String.format("%040x", (1L << 40) + i + 1));
                chain.add(mark(prev, 10.0 + i, next));
                prev = next;
            }
            assertThat(send(f, body(part(chain.toArray(new ObsMarker[0]))))).isFalse();
            // every read that looks at the markers ends
            assertThat(f.text(f.http("heads"))).isNotNull();
            assertThat(f.text(f.http("known", "nodes", TIP))).hasSize(1);
            f.http("branchmap");
            assertThat(f.text(f.http("listkeys", "namespace", "obsolete"))).isNotEmpty();
            String caps = "HG20,bundle2=" + java.net.URLEncoder.encode("HG20\nchangegroup=01,02\nlistkeys\nphases=heads\nobsmarkers=V1", StandardCharsets.UTF_8);
            assertThat(changegroup(f, caps, TIP)).isNotEmpty();
        }
    }

    @Test
    void listkeysSkipsRecordsThatVersionZeroCannotHold() throws Exception { // RT-59
        Assumptions.assumeTrue(TestHg.available());
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            f.options.push.evolutionExchange = true;
            byte[] ok = node("31".repeat(20));
            List<byte[][]> colon = new ArrayList<>();
            colon.add(new byte[][] {"a:b".getBytes(StandardCharsets.ISO_8859_1), "v".getBytes(StandardCharsets.ISO_8859_1)});
            List<byte[][]> plain = new ArrayList<>();
            plain.add(new byte[][] {"user".getBytes(StandardCharsets.ISO_8859_1), "u".getBytes(StandardCharsets.ISO_8859_1)});
            ObsMarker flagged = new ObsMarker(node("32".repeat(20)), List.of(), 256, 1.0, 0, null, plain);
            ObsMarker keyed = new ObsMarker(node("33".repeat(20)), List.of(), 0, 1.0, 0, null, colon);
            ObsMarker good = new ObsMarker(ok, List.of(), 0, 1.0, 0, null, plain);
            Files.write(f.repo.resolve(".hg/store/obsstore"), concat(new byte[] {1}, ObsMarkerCodec.encodeV1(flagged), ObsMarkerCodec.encodeV1(keyed),
                    ObsMarkerCodec.encodeV1(good)));
            String keys = f.text(f.http("listkeys", "namespace", "obsolete"));
            assertThat(keys.strip().lines().toList()).hasSize(1);
            assertThat(keys).startsWith("dump0\t");
        }
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            o.writeBytes(p);
        }
        return o.toByteArray();
    }
}
