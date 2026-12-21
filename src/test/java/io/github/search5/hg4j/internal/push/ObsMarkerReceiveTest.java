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
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.BundleReader;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.query.ObsMarker;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.write.ObsMarkerCodec;
import io.github.search5.hg4j.server.Decision;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S17 U2: server-side reception of the bundle2 {@code obsmarkers} part (RT-3, RT-4, RT-5, RT-7, RT-8, RT-9, RT-10, RT-11,
 * RT-42, RT-44, RT-57). Requires a real {@code hg} to build the fixture repository.
 *
 * <p>The repository holds x (rev 0), z (rev 1, child of x) and y (rev 2, also a child of x).
 */
class ObsMarkerReceiveTest {
    private Path root;
    private Path repo;
    private byte[] x;
    private byte[] y;
    private byte[] z;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        root = SafeFiles.newTempDir("obsrecv");
        repo = root.resolve("r");
        assertThat(TestHg.run(root, "init", repo.toString()).rc()).isZero();
        commit("x", "1 0");
        commit("z", "2 0");
        assertThat(TestHg.run(repo, "-R", repo.toString(), "up", "-q", "0").rc()).isZero();
        commit("y", "3 0");
        x = node(0);
        z = node(1);
        y = node(2);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (root != null) {
            SafeFiles.deleteTree(root);
        }
    }

    private void commit(String name, String date) throws Exception {
        Files.writeString(repo.resolve(name), name + "\n");
        assertThat(TestHg.run(repo, "-R", repo.toString(), "ci", "-qAm", name, "-d", date).rc()).isZero();
    }

    private byte[] node(int rev) throws Exception {
        return HexFormat.of().parseHex(TestHg.run(repo, "-R", repo.toString(), "log", "-r", Integer.toString(rev), "-T", "{node}").out().trim());
    }

    private static ObsMarker marker(byte[] p, byte[]... succ) {
        return new ObsMarker(p, List.of(succ), 0, 1000.0, 0, null, new ArrayList<>());
    }

    private static byte[] part(int version, ObsMarker... ms) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(version);
        for (ObsMarker m : ms) {
            o.writeBytes(version == 1 ? ObsMarkerCodec.encodeV1(m) : ObsMarkerCodec.encodeV0(m));
        }
        return o.toByteArray();
    }

    /** Outcome of one exchange: whether it was rejected, the {@code new} values of the reply parts, the relayed output text and the abort message. */
    private record Result(boolean rejected, List<String> news, String output, String abort) {}

    private Result send(PushPolicy policy, io.github.search5.hg4j.HgLimits limits, boolean mandatoryFirst, byte[]... payloads) throws Exception {
        return sendWith(policy, limits, null, payloads);
    }

    private Result sendWith(PushPolicy policy, HgLimits limits, UnbundleRequestTweak tweak, byte[]... payloads) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
            w.writePart("REPLYCAPS", List.of(), "HG20\nchangegroup=01,02,03\nobsmarkers=V0,V1".getBytes(StandardCharsets.ISO_8859_1));
            for (int i = 0; i < payloads.length; i++) {
                w.writePart(i % 2 == 0 ? "obsmarkers" : "OBSMARKERS", List.of(), payloads[i]);
            }
            w.finish();
        }
        OpenRepo open = OpenRepo.open(repo, limits == null ? HgEnvironment.builder().build() : HgEnvironment.builder().limits(limits).build());
        UnbundleRequest req = new UnbundleRequest(new ByteArrayInputStream(out.toByteArray()));
        if (tweak != null) {
            tweak.apply(req);
        }
        PushResponse r = new PushReceiver(open, policy).unbundle(req);
        return parse(r);
    }

    private interface UnbundleRequestTweak {
        void apply(UnbundleRequest r);
    }

    private static Result parse(PushResponse r) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        r.writeTo(bo);
        List<String> news = new ArrayList<>();
        StringBuilder output = new StringBuilder();
        String abort = null;
        byte[] all = bo.toByteArray();
        int at = indexOfMagic(all);
        if (at >= 0) {
            try (InputStream in = new ByteArrayInputStream(all, at, all.length - at);
                    BundleReader br = BundleReader.open(in, ExchangeLimits.defaults())) {
                Part p;
                while ((p = br.nextPart()) != null) {
                    switch (p.kind()) {
                        case "reply:obsmarkers" -> news.add(new String(p.param("new"), StandardCharsets.ISO_8859_1));
                        case "output" -> output.append(new String(p.payloadBytes(), StandardCharsets.UTF_8));
                        case "error:abort" -> abort = new String(p.param("message"), StandardCharsets.ISO_8859_1);
                        default -> p.payloadBytes();
                    }
                }
            }
        }
        return new Result(r.rejected() || abort != null, news, output.toString(), abort);
    }

    private static int indexOfMagic(byte[] b) {
        for (int i = 0; i + 4 <= b.length; i++) {
            if (b[i] == 'H' && b[i + 1] == 'G' && b[i + 2] == '2' && b[i + 3] == '0') {
                return i;
            }
        }
        return -1;
    }

    private PushPolicy on() {
        PushPolicy p = new PushPolicy();
        p.evolutionExchange = true;
        return p;
    }

    private Path obsstore() {
        return repo.resolve(".hg/store/obsstore");
    }

    private long obsSize() throws Exception {
        return Files.exists(obsstore()) ? Files.size(obsstore()) : 0;
    }

    @Test
    void aNewMarkerIsStoredRepliedAndReported() throws Exception {
        Result r = send(on(), null, true, part(1, marker(x, y)));
        assertThat(r.rejected()).isFalse();
        assertThat(r.news()).containsExactly("1");
        assertThat(r.output()).isEqualTo("1 new obsolescence markers\nobsoleted 1 changesets\n");
        assertThat(Files.readAllBytes(obsstore())[0]).isEqualTo((byte) 1);
        // the same marker again, as a mandatory part: new=0 and no lines
        Result again = send(on(), null, true, part(1, marker(x, z)), part(1, marker(x, y)));
        assertThat(again.news()).containsExactly("1", "0");
        assertThat(again.output()).isEqualTo("1 new obsolescence markers\n");
    }

    @Test
    void theSameMarkerTwiceInOnePartCountsOnce() throws Exception {
        Result r = send(on(), null, true, part(1, marker(x, y), marker(x, y)));
        assertThat(r.news()).containsExactly("1");
    }

    @Test
    void obsoletedCountsEachChangesetOnceAndSkipsPublicOnes() throws Exception {
        // x->y and y->x both obsolete (2), a repeated precursor is not counted twice
        Result r = send(on(), null, true, part(1, marker(x, y), marker(y, x), marker(x, z)));
        assertThat(r.output()).isEqualTo("3 new obsolescence markers\nobsoleted 2 changesets\n");
        assertThat(TestHg.run(repo, "-R", repo.toString(), "phase", "-p", "-r", "1").rc()).isZero();
        Result pub = send(on(), null, true, part(1, marker(z, y)));
        assertThat(pub.output()).isEqualTo("1 new obsolescence markers\n");
    }

    @Test
    void aMarkerOnASecretChangesetIsNotCountedInTheLine() throws Exception {
        assertThat(TestHg.run(repo, "-R", repo.toString(), "phase", "-f", "-s", "-r", "2").rc()).isZero();
        Result r = send(on(), null, true, part(1, marker(y, x)));
        assertThat(r.output()).isEqualTo("1 new obsolescence markers\n");
    }

    @Test
    void malformedPartsAreRefusedAndLeaveTheStoreAlone() throws Exception {
        byte[] good = part(1, marker(x, y));
        byte[] nullSucc = part(1, marker(x, new byte[20]));
        List<byte[]> bad = new ArrayList<>();
        bad.add(new byte[] {9, 0, 0, 0});
        bad.add(new byte[0]);
        bad.add(Arrays.copyOf(good, good.length - 5));
        byte[] trailing = Arrays.copyOf(good, good.length + 3);
        bad.add(trailing);
        byte[] lying = good.clone();
        lying[4] = (byte) 200; // record length bigger than what is there
        bad.add(lying);
        bad.add(nullSucc);
        byte[] fourParents = part(1, marker(x, y));
        // header: size(4) time(8) tz(2) flags(2) nsucc(1) nparents(1) nmeta(1) -> nparents is at 1+4+8+2+2+1
        fourParents[1 + 17] = 4;
        bad.add(fourParents);
        byte[] sha = part(1, marker(x, y));
        sha[1 + 14] = 0;
        sha[1 + 15] = 2; // flags 0x2 (32-byte nodes) but 20-byte nodes follow
        bad.add(sha);
        for (int i = 0; i < bad.size(); i++) {
            for (boolean first : new boolean[] {true, false}) {
                byte[][] ps = first ? new byte[][] {bad.get(i)} : new byte[][] {good, bad.get(i)};
                Result r = send(on(), null, true, ps);
                assertThat(r.rejected()).as("case %d first=%s", i, first).isTrue();
                assertThat(obsSize()).as("case %d first=%s", i, first).isZero();
            }
        }
    }

    @Test
    void aVersionZeroPartIsStoredInAVersionOneFile() throws Exception {
        ObsMarker m = new ObsMarker(x, List.of(y), 0, 1000.5, 3600, null, new ArrayList<>());
        Result r = send(on(), null, true, part(0, m));
        assertThat(r.news()).containsExactly("1");
        List<ObsMarker> stored = io.github.search5.hg4j.internal.query.ObsStore.read(obsstore());
        assertThat(stored).hasSize(1);
        assertThat(stored.get(0).tzSeconds()).isEqualTo(3600);
        assertThat(stored.get(0).time()).isEqualTo(1000.5);
        // a version zero record that version one cannot hold: nothing is stored
        List<byte[][]> meta = new ArrayList<>();
        meta.add(new byte[][] {"note".getBytes(StandardCharsets.ISO_8859_1), "n".repeat(300).getBytes(StandardCharsets.ISO_8859_1)});
        byte[] big = part(0, new ObsMarker(x, List.of(z), 0, 1.0, 0, null, meta));
        long before = obsSize();
        assertThat(send(on(), null, true, big).rejected()).isTrue();
        assertThat(obsSize()).isEqualTo(before);
    }

    @Test
    void theByteAndRecordLimitsCountDuplicatesAndAreRaisable() throws Exception {
        byte[] one = part(1, marker(x, y));
        assertThat(send(on(), null, true, one).rejected()).isFalse();
        byte[] dup2 = part(1, marker(x, y), marker(x, y), marker(x, y));
        HgLimits tinyRecords = HgLimits.builder().maxObsMarkerRecords(2L).build();
        assertThat(send(on(), tinyRecords, true, dup2).rejected()).isTrue();
        assertThat(send(on(), HgLimits.builder().maxObsMarkerRecords(3L).build(), true, dup2).rejected()).isFalse();
        HgLimits tinyBytes = HgLimits.builder().maxObsMarkerBytes((long) dup2.length - 1).build();
        assertThat(send(on(), tinyBytes, true, dup2).rejected()).isTrue();
        // the sum of two parts counts
        HgLimits sum = HgLimits.builder().maxObsMarkerBytes((long) one.length * 2 - 1).build();
        assertThat(send(on(), sum, true, one, one).rejected()).isTrue();
        assertThat(send(on(), HgLimits.builder().maxObsMarkerBytes(null).maxObsMarkerRecords(null).build(), true, dup2).rejected()).isFalse();
    }

    @Test
    void thePolicyIsCalledOncePerRequestWithOnlyNewMarkersAndCanRefuse() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        List<String> seen = new ArrayList<>();
        PushPolicy p = on();
        p.obsMarkerPolicy = (markers, count, ctx) -> {
            calls.incrementAndGet();
            markers.forEach(m -> seen.add(m.precursor().toString().substring(0, 4)));
            seen.add("count=" + count + " user=" + ctx.remoteUser());
            return Decision.allow();
        };
        assertThat(send(on(), null, true, part(1, marker(x, y))).rejected()).isFalse();
        Result r = sendWith(p, null, req -> req.origin(new PushOrigin("http", "1.2.3.4", "alice")),
                part(1, marker(x, y), marker(z, y)), part(1, marker(z, y), marker(y, z)));
        assertThat(r.rejected()).isFalse();
        assertThat(calls).hasValue(1);
        assertThat(seen).hasSize(3).last().isEqualTo("count=2 user=alice");
        long before = obsSize();
        PushPolicy refuse = on();
        refuse.obsMarkerPolicy = (m, c, ctx) -> Decision.reject("no markers for you");
        Result no = send(refuse, null, true, part(1, marker(y, x)));
        assertThat(no.rejected()).isTrue();
        assertThat(no.abort()).isEqualTo("no markers for you");
        assertThat(obsSize()).isEqualTo(before);
    }

    @Test
    void theTransactionHooksSeeTheNumberOfNewMarkers() throws Exception {
        Path pre = root.resolve("pre.txt");
        Path post = root.resolve("post.txt");
        Files.writeString(repo.resolve(".hg/hgrc"), "[hooks]\npretxnclose.t = echo \"$HG_NEW_OBSMARKERS\" > " + pre + "\ntxnclose.t = echo \"$HG_NEW_OBSMARKERS\" > "
                + post + "\n");
        Result r = send(on(), null, true, part(1, marker(x, y), marker(z, y)));
        assertThat(r.rejected()).isFalse();
        assertThat(Files.readString(pre).trim()).isEqualTo("2");
        assertThat(Files.readString(post).trim()).isEqualTo("2");
    }

    @Test
    void withTheSwitchOffTheOldBehaviourStays() throws Exception {
        PushPolicy off = new PushPolicy();
        Result mandatory = send(off, null, true, part(1, marker(x, y)), part(1, marker(x, y)));
        assertThat(mandatory.rejected()).isTrue(); // the second part is mandatory
        assertThat(obsSize()).isZero();
        Result advisory = send(off, null, true, part(1, marker(x, y)));
        assertThat(advisory.rejected()).isFalse();
        assertThat(advisory.news()).isEmpty();
        assertThat(obsSize()).isZero();
    }

    /** Version 02 changegroup for a child {@code w} branching off x in a clone (r2) of the repository. */
    private byte[] changegroupOfW() throws Exception {
        Path r2 = root.resolve("r2");
        assertThat(TestHg.run(root, "clone", "-q", "-r", "0", repo.toString(), r2.toString()).rc()).isZero();
        Files.writeString(r2.resolve("w"), "w\n");
        assertThat(TestHg.run(r2, "-R", r2.toString(), "ci", "-qAm", "w", "-d", "4 0").rc()).isZero();
        Path f = root.resolve("w.hg");
        assertThat(TestHg.run(r2, "-R", r2.toString(), "bundle", "-q", "--base", "0", "--type", "none-v2", f.toString()).rc()).isZero();
        try (InputStream in = Files.newInputStream(f); BundleReader r = BundleReader.open(in, ExchangeLimits.defaults())) {
            Part p;
            while ((p = r.nextPart()) != null) {
                if (p.kind().equals("changegroup")) {
                    return p.payload().readAllBytes();
                }
            }
        }
        throw new AssertionError("no changegroup");
    }

    private Result mixed(boolean obsFirst, byte[] obs, byte[] cg) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
            w.writePart("REPLYCAPS", List.of(), "HG20\nchangegroup=01,02,03\nobsmarkers=V1".getBytes(StandardCharsets.ISO_8859_1));
            if (obsFirst) {
                w.writePart("obsmarkers", List.of(), obs);
            }
            try (java.io.OutputStream po = w.beginPart("CHANGEGROUP", List.of(io.github.search5.hg4j.internal.exchange.PartParam.mandatory("version", "02")))) {
                po.write(cg);
            }
            if (!obsFirst) {
                w.writePart("obsmarkers", List.of(), obs);
            }
            w.finish();
        }
        OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
        return parse(new PushReceiver(open, on()).unbundle(new UnbundleRequest(new ByteArrayInputStream(out.toByteArray()))));
    }

    private int revCount() throws Exception {
        var o = TestHg.run(repo, "-R", repo.toString(), "log", "--hidden", "-T", "x");
        assertThat(o.rc()).as(o.out()).isZero();
        return o.out().length();
    }

    @Test
    void markersAndAChangegroupLandTogetherOrNotAtAll() throws Exception {
        byte[] cg = changegroupOfW();
        Files.writeString(repo.resolve(".hg/hgrc"), "[phases]\npublish = false\n");
        byte[] w = HexFormat.of().parseHex(TestHg.run(root.resolve("r2"), "-R", root.resolve("r2").toString(), "log", "-r", "1", "-T", "{node}").out().trim());
        for (boolean obsFirst : new boolean[] {true, false}) {
            Result bad = mixed(obsFirst, part(9 /* unknown version */, marker(x, w)), cg);
            assertThat(bad.rejected()).as("obsFirst=%s", obsFirst).isTrue();
            assertThat(revCount()).isEqualTo(3);
            assertThat(obsSize()).isZero();
        }
        // x is replaced by the incoming w: the line of added changesets counts heads before the marker hides x (S17 EV-6c)
        Result ok = mixed(false, part(1, marker(x, w)), cg);
        assertThat(ok.rejected()).isFalse();
        assertThat(revCount()).isEqualTo(4);
        assertThat(ok.output()).contains("1 new obsolescence markers\nobsoleted 1 changesets\n");
        assertThat(ok.output()).contains("added 1 changesets with 1 changes to 1 files (+1 heads)");
        assertThat(ok.output()).doesNotContain("orphan").doesNotContain("divergent");
    }

    @Test
    void aReadOnlyServerRefusesTheMarkerPartBeforeReadingItAndChangesNothing() throws Exception { // RT-55
        PushPolicy ro = on();
        ro.readOnly = true;
        AtomicInteger calls = new AtomicInteger();
        ro.obsMarkerPolicy = (markers, count, ctx) -> {
            calls.incrementAndGet();
            return Decision.allow();
        };
        Result r = send(ro, null, true, part(1, marker(x, y)));
        assertThat(r.rejected()).isTrue();
        assertThat(obsSize()).isZero();
        assertThat(calls).hasValue(0);
        assertThat(send(on(), null, true, part(1, marker(x, y))).rejected()).isFalse();
    }

    @Test
    void aVersionZeroRecordThatVersionOneCannotHoldAbortsTheWholeRequest() throws Exception { // RT-12 (c), the wire level
        List<byte[][]> meta = new ArrayList<>();
        meta.add(new byte[][] {"note".getBytes(StandardCharsets.ISO_8859_1), "n".repeat(300).getBytes(StandardCharsets.ISO_8859_1)});
        byte[] big = part(0, new ObsMarker(x, List.of(z), 0, 1.0, 0, null, meta));
        Result r = send(on(), null, true, part(1, marker(x, y)), big);
        assertThat(r.rejected()).isTrue();
        assertThat(r.abort()).isNotNull();
        assertThat(obsSize()).isZero();
    }

    /** Hand-encodes a version 1 marker record that uses 32-byte nodes (flags {@code 0x2}). */
    private static byte[] record32(byte[] pre32, byte[] succ32) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        java.nio.ByteBuffer h = java.nio.ByteBuffer.allocate(4 + 8 + 2 + 2 + 3);
        int size = 4 + 8 + 2 + 2 + 3 + 32 + 32;
        h.putInt(size).putDouble(1.0).putShort((short) 0).putShort((short) 2).put((byte) 1).put((byte) 3).put((byte) 0);
        body.writeBytes(h.array());
        body.writeBytes(pre32);
        body.writeBytes(succ32);
        return body.toByteArray();
    }

    @Test
    void theRemainingRowsOfTheDecisionTable() throws Exception { // RT-43
        // only the version byte: accepted, nothing new, no obsstore created
        Result v = send(on(), null, true, new byte[] {1});
        assertThat(v.rejected()).isFalse();
        assertThat(v.news()).containsExactly("0");
        assertThat(Files.exists(obsstore())).isFalse();
        Result v0 = send(on(), null, true, new byte[] {0});
        assertThat(v0.rejected()).isFalse();
        assertThat(Files.exists(obsstore())).isFalse();
        // null precursor, flags 0x8000 and 0xfffd, a doubled metadata key: all received and stored as sent
        List<byte[][]> twice = new ArrayList<>();
        twice.add(new byte[][] {"k".getBytes(StandardCharsets.ISO_8859_1), "1".getBytes(StandardCharsets.ISO_8859_1)});
        twice.add(new byte[][] {"k".getBytes(StandardCharsets.ISO_8859_1), "2".getBytes(StandardCharsets.ISO_8859_1)});
        ObsMarker nullPre = marker(new byte[20], y);
        ObsMarker f8 = new ObsMarker(x, List.of(y), 0x8000, 1.0, 0, null, new ArrayList<>());
        ObsMarker ff = new ObsMarker(z, List.of(y), 0xfffd, 1.0, 0, null, new ArrayList<>());
        ObsMarker dup = new ObsMarker(y, List.of(), 0, 3.0, 0, null, twice);
        Result r = send(on(), null, true, part(1, nullPre, f8, ff, dup));
        assertThat(r.rejected()).as(r.abort()).isFalse();
        assertThat(r.news()).containsExactly("4");
        List<ObsMarker> stored = io.github.search5.hg4j.internal.query.ObsStore.read(obsstore());
        assertThat(stored).hasSize(4);
        assertThat(stored.stream().map(ObsMarker::flags).toList()).contains(0x8000, 0xfffd);
        assertThat(stored.get(3).metadata()).hasSize(2);
        // a version zero part with one record: received, one changeset obsoleted
        long before = obsSize();
        Result z0 = send(on(), null, true, part(0, new ObsMarker(z, List.of(x), 0, 9.0, 0, null, new ArrayList<>())));
        assertThat(z0.rejected()).isFalse();
        assertThat(obsSize()).isGreaterThan(before);
    }

    @Test
    void aRecordWithThirtyTwoByteNodesIsStoredAndHidesNothing() throws Exception { // RT-43
        byte[] pre = new byte[32];
        Arrays.fill(pre, (byte) 0x11);
        byte[] succ = new byte[32];
        Arrays.fill(succ, (byte) 0x22);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(1);
        o.writeBytes(record32(pre, succ));
        Result r = send(on(), null, true, o.toByteArray());
        assertThat(r.rejected()).as(r.abort()).isFalse();
        assertThat(r.news()).containsExactly("1");
        assertThat(r.output()).doesNotContain("obsoleted");
    }

    @Test
    void theServerPrintsNoOrphanOrDivergentLines() throws Exception { // RT-49
        Result r = send(on(), null, true, part(1, marker(x, y)));
        assertThat(r.output()).contains("obsoleted 1 changesets");
        assertThat(r.output()).doesNotContain("orphan").doesNotContain("divergent");
    }

    @Test
    void aPolicyReasonOver255BytesIsAlsoSentWholeAsAnOutputLine() throws Exception { // CK-6 (the obsmarkers and policy path)
        String reason = "no markers: " + "r".repeat(400);
        PushPolicy p = on();
        p.obsMarkerPolicy = (markers, count, ctx) -> Decision.reject(reason);
        Result r = send(p, null, true, part(1, marker(x, y)));
        assertThat(r.rejected()).isTrue();
        assertThat(r.output()).contains(reason);
        assertThat(r.abort().getBytes(StandardCharsets.ISO_8859_1).length).isLessThanOrEqualTo(255);
        assertThat(obsSize()).isZero();
        // a short reason adds no output line
        PushPolicy q = on();
        q.obsMarkerPolicy = (markers, count, ctx) -> Decision.reject("short");
        assertThat(send(q, null, true, part(1, marker(x, y))).output()).doesNotContain("short");
    }
}
