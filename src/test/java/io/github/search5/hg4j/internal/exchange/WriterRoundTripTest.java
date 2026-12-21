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
package io.github.search5.hg4j.internal.exchange;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.internal.exchange.Bundle2Writer.Compression;
import io.github.search5.hg4j.internal.exchange.BundleException.Reason;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Verifies bundle2 and changegroup writing by reading the output back through the reader layer (S04 sections 3 and 7, E-11, E-12, E-17, E-17a). */
class WriterRoundTripTest {
    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static BundleReader read(byte[] b) throws IOException {
        return BundleReader.open(new ByteArrayInputStream(b), ExchangeLimits.defaults());
    }

    @Test
    void partsRoundTripWithEveryCompressionAndSequentialIds() throws IOException {
        for (Compression c : Compression.values()) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (Bundle2Writer w = Bundle2Writer.create(bo, c)) {
                w.writePart("output", List.of(PartParam.advisory("in-reply-to", "7")), bytes("hello"));
                try (OutputStream p = w.beginPart("CHANGEGROUP", List.of(PartParam.mandatory("version", "02")))) {
                    byte[] big = new byte[200_000];
                    Arrays.fill(big, (byte) 'z');
                    p.write(big);
                }
                w.writePart("check:heads", List.of(), new byte[0]);
                w.finish();
            }
            BundleReader r = read(bo.toByteArray());
            assertThat(r.streamParams().size()).isEqualTo(c == Compression.NONE ? 0 : 1);
            Part a = r.nextPart();
            assertThat(a.id()).isZero();
            assertThat(new String(a.param("in-reply-to"))).isEqualTo("7");
            assertThat(a.payload().readAllBytes()).isEqualTo(bytes("hello"));
            Part b = r.nextPart();
            assertThat(b.id()).isEqualTo(1);
            assertThat(b.mandatory()).isTrue();
            assertThat(b.payload().readAllBytes()).hasSize(200_000);
            Part d = r.nextPart();
            assertThat(d.id()).isEqualTo(2);
            assertThat(d.payload().readAllBytes()).isEmpty();
            assertThat(r.nextPart()).isNull();
        }
    }

    @Test
    void emptyBundleIsTwelveBytes() throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(bo, Compression.NONE)) {
            w.finish();
        }
        assertThat(bo.toByteArray()).isEqualTo(bytes("HG20\0\0\0\0\0\0\0\0"));
    }

    @Test
    void overlongParameterValuesAreTruncatedAndKeysMustFit() throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(bo, Compression.NONE)) {
            w.writePart("ERROR:ABORT", List.of(PartParam.mandatory("message", "m".repeat(400))), new byte[0]);
            w.finish();
        }
        Part p = read(bo.toByteArray()).raw().nextPart();
        assertThat(p.param("message")).hasSize(255);
        try (Bundle2Writer w = Bundle2Writer.create(new ByteArrayOutputStream(), Compression.NONE)) {
            assertThatThrownBy(() -> w.writePart("output", List.of(PartParam.advisory("k".repeat(300), "v")), new byte[0]))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void failureInsideAPartInterruptsWithErrorAbortAndWritesNoEndMarkers() throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(bo, Compression.NONE)) {
            OutputStream p = w.beginPart("CHANGEGROUP", List.of(PartParam.mandatory("version", "02")));
            p.write(bytes("some data"));
            w.fail("read failed", "check the disk");
        }
        byte[] out = bo.toByteArray();
        BundleReader r = read(out);
        Part p = r.nextPart();
        assertThatThrownBy(() -> p.payload().readAllBytes()).isInstanceOfSatisfying(BundleException.class, e -> {
            assertThat(e.reason()).isEqualTo(Reason.REMOTE_ABORT);
            assertThat(e.detail()).isEqualTo("read failed");
        });
        // The stream ends without the bundle end marker: the last 8 bytes are the end-of-payload markers of the interrupting part and the original part.
        // The byte before them is not payload of the error part but the end of the last parameter (hint) in the part header.
        assertThat(Arrays.copyOfRange(out, out.length - 8, out.length)).isEqualTo(new byte[8]);
        assertThat(Arrays.copyOfRange(out, out.length - 9, out.length - 8)).isNotEqualTo(new byte[1]);
    }

    /**
     * The bytes that a real hg 7.2 and the Rust implementation 7.2.4 send when reading a filelog fails during a getbundle response (V08 observation,
     * captured by teeing the ssh stream): the interrupt marker (-1), a lowercase {@code error:abort} part (id 0, one mandatory parameter {@code message}),
     * the end of that part's payload (0), and the end of the interrupted part's payload (0), with no bundle end marker.
     */
    @Test
    void interruptBytesMatchRealHgObservation() throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(bo, Compression.NONE)) {
            w.beginPart("CHANGEGROUP", List.of(PartParam.mandatory("version", "03"), PartParam.advisory("nbchanges", "5")));
            w.fail("unexpected error: empty or missing file data for g.txt", "");
        }
        String expected = hex("HG20") + "00000000" + "00000029"
                + "0b" + hex("CHANGEGROUP") + "00000000" + "0101" + "0702" + "0901" + hex("version") + hex("03")
                + hex("nbchanges") + hex("5")
                + "ffffffff" + "00000051" + "0b" + hex("error:abort") + "00000000" + "0100" + "07" + "36"
                + hex("message") + hex("unexpected error: empty or missing file data for g.txt")
                + "00000000" + "00000000";
        assertThat(java.util.HexFormat.of().formatHex(bo.toByteArray())).isEqualTo(expected);
    }

    private static String hex(String s) {
        return java.util.HexFormat.of().formatHex(s.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
    }

    @Test
    void failureBetweenPartsWritesAnErrorAbortPart() throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(bo, Compression.GZIP)) {
            w.writePart("output", List.of(), bytes("x"));
            w.fail("boom", "");
        }
        BundleReader r = read(bo.toByteArray()).raw();
        assertThat(r.nextPart().kind()).isEqualTo("output");
        Part e = r.nextPart();
        assertThat(e.kind()).isEqualTo("error:abort");
        assertThat(new String(e.param("message"))).isEqualTo("boom");
        assertThat(e.param("hint")).isNull();
    }

    @Test
    void closeWithoutFinishWritesNoEndMarker() throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(bo, Compression.NONE)) {
            w.writePart("output", List.of(), bytes("x"));
            // closed without calling finish, as happens when an exception leaves the block
        }
        BundleReader r = read(bo.toByteArray());
        r.nextPart();
        assertThatThrownBy(r::nextPart).isInstanceOfSatisfying(BundleException.class,
                e -> assertThat(e.reason()).isEqualTo(Reason.TRUNCATED));
    }

    // ---- changegroup writing ----

    private static byte[] n(int v) {
        byte[] b = new byte[20];
        Arrays.fill(b, (byte) v);
        return b;
    }

    @Test
    void changegroupRoundTripAllVersions() throws IOException {
        for (int version = 1; version <= 3; version++) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            ChangegroupWriter w = new ChangegroupWriter(bo, version);
            w.startSegment(new Segment(Segment.Kind.CHANGELOG, new byte[0]));
            w.addDelta(n(1), n(0), n(0), n(0), n(1), 0, bytes("d1"));
            w.addDelta(n(2), n(1), n(0), n(1), n(2), 0, new byte[0]);
            w.startSegment(new Segment(Segment.Kind.MANIFEST, new byte[0]));
            w.addDelta(n(3), n(0), n(0), n(0), n(1), 0, bytes("m1"));
            w.startSegment(new Segment(Segment.Kind.FILE, bytes("a/b.txt")));
            w.addDelta(n(4), n(0), n(0), n(0), n(1), version == 3 ? 0x2000 : 0, 5, o -> o.write(bytes("hello")));
            w.finish();
            List<String> seen = new ArrayList<>();
            new ChangegroupReader(new ByteArrayInputStream(bo.toByteArray()), version, ExchangeLimits.defaults())
                    .read(new ChangegroupReader.Visitor() {
                        @Override
                        public void segment(Segment s) {
                            seen.add(s.kind() + ":" + new String(s.name()));
                        }

                        @Override
                        public void delta(DeltaEntry e) throws IOException {
                            seen.add(e.node()[0] + "/" + e.base()[0] + "/" + e.linknode()[0] + "/" + e.flags() + "/"
                                    + new String(e.data().readAllBytes()));
                        }
                    });
            String f = version == 3 ? "8192" : "0";
            // in version 01 the delta base is implicit and determined when reading (the previous entry, or p1)
            assertThat(seen).containsExactly("CHANGELOG:", "1/" + (version == 1 ? "0" : "0") + "/1/0/d1",
                    "2/" + (version == 1 ? "1" : "1") + "/2/0/", "MANIFEST:", "3/0/1/0/m1", "FILE:a/b.txt", "4/0/1/" + f + "/hello");
        }
    }

    @Test
    void version03WritesTheEmptyTreeSectionAndFinishFillsMissingGroups() throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        ChangegroupWriter w = new ChangegroupWriter(bo, 3);
        w.finish(); // ends the changelog, manifest, tree and file sections (4 bytes each)
        assertThat(bo.toByteArray()).isEqualTo(new byte[16]);
        ByteArrayOutputStream bo2 = new ByteArrayOutputStream();
        ChangegroupWriter w2 = new ChangegroupWriter(bo2, 2);
        w2.finish();
        assertThat(bo2.toByteArray()).isEqualTo(new byte[12]);
    }

    @Test
    void lengthMismatchFromTheSourceIsAnErrorAndFinishIsNotWritten() throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        ChangegroupWriter w = new ChangegroupWriter(bo, 2);
        w.startSegment(new Segment(Segment.Kind.CHANGELOG, new byte[0]));
        assertThatThrownBy(() -> w.addDelta(n(1), n(0), n(0), n(0), n(1), 0, 10, o -> o.write(bytes("short"))))
                .isInstanceOf(IOException.class);
    }

    @Test
    void entryAbove2GiBIsRejectedBeforeWritingAnything() throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        ChangegroupWriter w = new ChangegroupWriter(bo, 2);
        w.startSegment(new Segment(Segment.Kind.CHANGELOG, new byte[0]));
        int before = bo.size();
        assertThatThrownBy(() -> w.addDelta(n(1), n(0), n(0), n(0), n(1), 0, 2_147_483_600L, o -> { }))
                .isInstanceOf(IOException.class);
        assertThat(bo.size()).isEqualTo(before);
    }
}
