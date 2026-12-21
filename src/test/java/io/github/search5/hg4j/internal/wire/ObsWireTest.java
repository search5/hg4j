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
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.query.ObsMarker;
import io.github.search5.hg4j.internal.write.ObsMarkerCodec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/** S17 U3, U4: capability advertisement, {@code listkeys obsolete}, and the {@code obsmarkers} part of getbundle (RT-1, RT-2, RT-16, RT-17, RT-46, and the rules of RT-14). */
class ObsWireTest {
    private static final String Z = "0".repeat(40);
    private static final String TIP = "bad81ee0f28c44af83e0a2de782d0e667afbcfd7";
    private static final HexFormat HEX = HexFormat.of();

    private static ObsMarker prune(byte[] pre, String user, double time) {
        List<byte[][]> meta = new ArrayList<>();
        meta.add(new byte[][] {"user".getBytes(StandardCharsets.ISO_8859_1), user.getBytes(StandardCharsets.ISO_8859_1)});
        return new ObsMarker(pre, List.of(), 0, time, 0, null, meta);
    }

    private static void writeStore(WireFixture f, int version, ObsMarker... ms) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(version);
        for (ObsMarker m : ms) {
            o.writeBytes(version == 1 ? ObsMarkerCodec.encodeV1(m) : ObsMarkerCodec.encodeV0(m));
        }
        Files.write(f.repo.resolve(".hg/store/obsstore"), o.toByteArray());
    }

    private static byte[] node(String hex) {
        return HEX.parseHex(hex);
    }

    private static List<String> bundle2Lines(String caps) {
        for (String w : caps.strip().split("[ \n]+")) {
            if (w.startsWith("bundle2=")) {
                return List.of(URLDecoder.decode(w.substring(8), StandardCharsets.ISO_8859_1).split("\n"));
            }
        }
        return List.of();
    }

    @Test
    void theAdvertisementFollowsTheSwitch() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            List<String> off = bundle2Lines(f.text(f.http("capabilities")));
            assertThat(off).noneMatch(l -> l.startsWith("obsmarkers"));
            assertThat(f.text(f.http("listkeys", "namespace", "namespaces"))).doesNotContain("obsolete");
        }
        try (WireFixture f = WireFixture.of("W1-linear", "[experimental]\nevolution = none\n")) {
            f.options.push.evolutionExchange = true;
            String caps = f.text(f.http("capabilities"));
            List<String> on = bundle2Lines(caps);
            int at = on.indexOf("obsmarkers=V0,V1");
            assertThat(at).isPositive();
            assertThat(on.get(at - 1)).startsWith("listkeys");
            assertThat(on.get(at + 1)).startsWith("phases");
            assertThat(caps).doesNotContain("_evoext");
            assertThat(f.text(f.http("listkeys", "namespace", "namespaces"))).isEqualTo("bookmarks\t\nnamespaces\t\nobsolete\t\nphases\t");
            assertThat(f.text(f.http("listkeys", "namespace", "obsolete"))).isEmpty();
            // pushkey into obsolete is refused (RT-18)
            assertThat(f.text(f.http("pushkey", "namespace", "obsolete", "key", "dump0", "old", "", "new", "x")).trim()).isEqualTo("0");
        }
    }

    /** The 150-record and 2-record dumps of the expectation file observed-listkeys-obsolete.txt. */
    @Test
    void listkeysObsoleteMatchesTheObservedDumps() throws Exception {
        Path vec = Path.of("vectors").toAbsolutePath();
        Path file = findVector();
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        for (int count : new int[] {2, 150}) {
            List<String[]> want = new ArrayList<>();
            boolean in = false;
            for (String l : lines) {
                if (l.startsWith("## ")) {
                    in = (count == 2 ? l.startsWith("## 작은 것") : l.startsWith("## 5300 을"));
                } else if (in && l.startsWith("dump")) {
                    want.add(l.split("\t", 2));
                }
            }
            assertThat(want).isNotEmpty();
            try (WireFixture f = WireFixture.of("W1-linear", "")) {
                f.options.push.evolutionExchange = true;
                List<ObsMarker> ms = new ArrayList<>();
                for (int i = 0; i < count; i++) {
                    byte[] pre = new byte[20];
                    if (count == 2) {
                        pre = node(i == 0 ? "1000000000000000000000000000000000000000" : "1000010000000000000000000000000000000000");
                    } else {
                        java.math.BigInteger v = new java.math.BigInteger("1000000000000000000000000000000000000000", 16)
                                .add(java.math.BigInteger.valueOf(i).multiply(new java.math.BigInteger("10000000000000000000000000000000000", 16)));
                        pre = node(String.format("%040x", v));
                    }
                    ms.add(prune(pre, "uuuuuuuuuuu", 0.0));
                }
                writeStore(f, 1, ms.toArray(new ObsMarker[0]));
                String got = f.text(f.http("listkeys", "namespace", "obsolete"));
                List<String> gotLines = Arrays.asList(got.split("\n"));
                List<String> wantLines = want.stream().map(a -> a[0] + "\t" + a[1]).toList();
                assertThat(gotLines).as("기록 %d개", count).containsExactlyInAnyOrderElementsOf(wantLines);
            }
        }
    }

    private static Path findVector() {
        Path p = vectors.Vectors.dir().resolve("S17/observed-listkeys-obsolete.txt");
        if (Files.exists(p)) {
            return p;
        }
        Assumptions.abort("정답 파일이 없다");
        return null;
    }

    private record Got(List<String> kinds, byte[] obs) {}

    private Got getbundle(WireFixture f, String obsCaps, String... extra) throws Exception {
        String caps = "HG20,bundle2=" + java.net.URLEncoder.encode("HG20\nchangegroup=01,02\nlistkeys\nphases=heads"
                + (obsCaps == null ? "" : "\nobsmarkers=" + obsCaps), StandardCharsets.UTF_8);
        List<String> args = new ArrayList<>(List.of("bundlecaps", caps, "common", Z, "heads", TIP, "obsmarkers", "1", "cg", "1",
                "listkeys", "phases", "phases", "1"));
        args.addAll(Arrays.asList(extra));
        WireReplay.Got g = f.http("getbundle", args.toArray(new String[0]));
        List<String> kinds = new ArrayList<>();
        byte[] obs = null;
        try (BundleReader r = BundleReader.open(new ByteArrayInputStream(g.data()), ExchangeLimits.defaults())) {
            Part p;
            while ((p = r.nextPart()) != null) {
                kinds.add(p.kind());
                byte[] b = p.payloadBytes();
                if (p.kind().equals("obsmarkers")) {
                    obs = b;
                }
            }
        }
        return new Got(kinds, obs);
    }

    @Test
    void getbundleSendsRelevantMarkersInTheHighestVersionAndOmitsThePartWhenNone() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            f.options.push.evolutionExchange = true;
            byte[] tip = node(TIP);
            byte[] r0 = node(TestHg.run(f.repo, "-R", f.repo.toString(), "log", "-r", "0", "-T", "{node}").out().trim());
            byte[] other = node("ab".repeat(20));
            byte[] other2 = node("cd".repeat(20));
            // no markers: no part
            assertThat(getbundle(f, "V0,V1").kinds()).doesNotContain("obsmarkers");
            ObsMarker toTip = new ObsMarker(other, List.of(tip), 0, 1.0, 0, null, new ArrayList<>());
            ObsMarker chain = new ObsMarker(other2, List.of(other), 0, 2.0, 0, null, new ArrayList<>());
            ObsMarker away = new ObsMarker(tip, List.of(other2), 0, 3.0, 0, null, new ArrayList<>());
            ObsMarker unrelated = new ObsMarker(node("11".repeat(20)), List.of(node("22".repeat(20))), 0, 4.0, 0, null, new ArrayList<>());
            ObsMarker pruneInA = prune(r0, "u", 5.0);
            writeStore(f, 1, toTip, chain, away, unrelated, pruneInA);
            Got g = getbundle(f, "V0,V1");
            List<String> kinds = g.kinds();
            assertThat(kinds).containsSubsequence("changegroup", "listkeys", "obsmarkers", "phase-heads");
            assertThat(g.obs()[0]).isEqualTo((byte) 1);
            // toTip and pruneInA are seeds; chain and then away are reached backwards (away: successor is chain's precursor);
            // unrelated touches nothing
            byte[] expected = concat(new byte[] {1}, ObsMarkerCodec.encodeV1(toTip), ObsMarkerCodec.encodeV1(chain),
                    ObsMarkerCodec.encodeV1(away), ObsMarkerCodec.encodeV1(pruneInA));
            assertThat(g.obs()).isEqualTo(expected);
            // version choice
            assertThat(getbundle(f, "V0").obs()[0]).isZero();
            assertThat(getbundle(f, "V1,V0").obs()[0]).isEqualTo((byte) 1);
            assertThat(getbundle(f, "V0,V1,V2").obs()[0]).isEqualTo((byte) 1);
            assertThat(getbundle(f, "V2").kinds()).doesNotContain("obsmarkers");
            assertThat(getbundle(f, "").kinds()).doesNotContain("obsmarkers");
            assertThat(getbundle(f, null).kinds()).doesNotContain("obsmarkers");
            // Turn the switch off (the absence of the part is checked below with the default-configuration fixture)
            f.options.push.evolutionExchange = false;
        }
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            writeStore(f, 1, prune(node(TIP), "u", 5.0));
            assertThat(getbundle(f, "V0,V1").kinds()).doesNotContain("obsmarkers");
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
