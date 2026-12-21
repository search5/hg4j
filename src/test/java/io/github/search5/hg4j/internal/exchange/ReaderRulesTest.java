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

import static io.github.search5.hg4j.internal.exchange.RawBundles.bundle2;
import static io.github.search5.hg4j.internal.exchange.RawBundles.chunk;
import static io.github.search5.hg4j.internal.exchange.RawBundles.part;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.internal.exchange.BundleException.Reason;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Implementation checks for the reader layer: the framing rules (S04 section 3), exercised with hand-assembled input. */
class ReaderRulesTest {
    private static final String[][] NONE = {};

    private static BundleReader open(byte[] b) throws IOException {
        return BundleReader.open(new ByteArrayInputStream(b), ExchangeLimits.defaults());
    }

    private static List<String> kinds(byte[] b) throws IOException {
        BundleReader r = open(b);
        List<String> out = new ArrayList<>();
        Part p;
        while ((p = r.nextPart()) != null) {
            out.add(p.kind());
        }
        return out;
    }

    private static Reason reasonOf(byte[] b) {
        try {
            BundleReader r = open(b);
            while (r.nextPart() != null) {
                // drain all parts
            }
            return null;
        } catch (BundleException e) {
            return e.reason();
        } catch (IOException e) {
            throw new AssertionError("분류되지 않은 오류", e);
        }
    }

    @Test
    void emptyBundleIs12BytesAndValid() throws IOException {
        byte[] b = bundle2("");
        assertThat(b).hasSize(12);
        assertThat(kinds(b)).isEmpty();
    }

    @Test
    void streamParameterGrammar() throws IOException {
        // percent-quoting, names without a value, and unknown advisory (lowercase) names are accepted and ignored
        BundleReader r = open(bundle2("foo bar=a%20b Compression=UN"));
        assertThat(r.streamParams()).hasSize(3);
        assertThat(new String(r.streamParams().get(1).value(), StandardCharsets.ISO_8859_1)).isEqualTo("a b");
        assertThat(r.streamParams().get(0).hasValue()).isFalse();
        assertThatThrownBy(() -> open(bundle2("Extra"))).isInstanceOfSatisfying(BundleException.class,
                e -> {
                    assertThat(e.reason()).isEqualTo(Reason.UNSUPPORTED_SPARAM);
                    assertThat(e.detail()).isEqualTo("Extra");
                });
        assertThatThrownBy(() -> open(bundle2("Compression=XX"))).isInstanceOf(BundleException.class);
        assertThatThrownBy(() -> open(bundle2("1abc"))).isInstanceOf(BundleException.class);
    }

    @Test
    void partKindCaseDecidesMandatoryAndIsCompared() throws IOException {
        byte[] b = bundle2("", part("ChangeGroup", 0, 0, NONE), part("check:heads", 1, 0, NONE));
        BundleReader r = open(b);
        Part p = r.nextPart();
        assertThat(p.kind()).isEqualTo("changegroup");
        assertThat(p.mandatory()).isTrue();
        assertThat(r.nextPart().mandatory()).isFalse();
    }

    @Test
    void unknownAdvisoryPartIsSkippedWithPayloadAndUnknownMandatoryRejected() throws IOException {
        byte[] skip = bundle2("", part("x-new", 0, 0, NONE, chunk("abc"), chunk("def")), part("output", 1, 0, NONE));
        assertThat(kinds(skip)).containsExactly("output");
        assertThat(reasonOf(bundle2("", part("X-NEW", 0, 0, NONE)))).isEqualTo(Reason.UNSUPPORTED_PART);
    }

    @Test
    void unknownMandatoryParamsAreAllReportedUnknownAdvisoryIgnored() throws IOException {
        byte[] many = bundle2("", part("CHANGEGROUP", 0, 3, new String[][] {{"zeta", "1"}, {"version", "02"},
                {"alpha", "1"}, {"extra", "x"}}));
        assertThatThrownBy(() -> open(many).nextPart()).isInstanceOfSatisfying(BundleException.class, e -> {
            assertThat(e.reason()).isEqualTo(Reason.UNSUPPORTED_PARAM);
            assertThat(e.detail()).isEqualTo("changegroup alpha,zeta");
        });
        // unknown advisory parameters are ignored, and {@code version} is read even when it appears in the advisory section
        byte[] ok = bundle2("", part("CHANGEGROUP", 0, 0, new String[][] {{"version", "03"}, {"zzz", "1"}}));
        Part p = open(ok).nextPart();
        assertThat(new String(p.param("version"), StandardCharsets.ISO_8859_1)).isEqualTo("03");
    }

    @Test
    void chunkSizesAreFreeAndStreamContinuesAcrossChunks() throws IOException {
        byte[] data = "0123456789".getBytes(StandardCharsets.ISO_8859_1);
        byte[][] ones = new byte[data.length][];
        for (int i = 0; i < data.length; i++) {
            ones[i] = chunk(new byte[] {data[i]});
        }
        BundleReader r = open(bundle2("", part("output", 0, 0, NONE, ones)));
        assertThat(r.nextPart().payload().readAllBytes()).isEqualTo(data);
        BundleReader r2 = open(bundle2("", part("output", 0, 0, NONE, chunk(data))));
        assertThat(r2.nextPart().payload().readAllBytes()).isEqualTo(data);
    }

    @Test
    void bytesAfterEndMarkerAreIgnoredButMissingEndMarkerIsTruncation() throws IOException {
        byte[] b = bundle2("", part("output", 0, 0, NONE, chunk("x")));
        byte[] tail = new byte[b.length + 5];
        System.arraycopy(b, 0, tail, 0, b.length);
        assertThat(kinds(tail)).containsExactly("output");
        byte[] cut = java.util.Arrays.copyOf(b, b.length - 4);
        assertThat(reasonOf(cut)).isEqualTo(Reason.TRUNCATED);
    }

    @Test
    void unreadPayloadIsSkippedToNextPart() throws IOException {
        BundleReader r = open(bundle2("", part("output", 0, 0, NONE, chunk("aaaa"), chunk("bbbb")),
                part("check:heads", 1, 0, NONE, chunk("cc"))));
        r.nextPart(); // without reading the payload
        Part second = r.nextPart();
        assertThat(second.kind()).isEqualTo("check:heads");
        assertThat(second.payload().readAllBytes()).hasSize(2);
    }

    @Test
    void interruptOutputIsDeliveredAndZeroLengthInterruptIsIgnored() throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(RawBundles.partHeader("output", 0, 0));
        o.writeBytes(chunk("A"));
        o.writeBytes(new RawBundles.B().u32(0xffffffffL).bytes(part("output", 1, 0, NONE, chunk("hello"))).done());
        o.writeBytes(new RawBundles.B().u32(0xffffffffL).u32(0).done()); // interrupt header of length 0: carries nothing
        o.writeBytes(chunk("B"));
        o.writeBytes(new byte[4]);
        byte[] b = new RawBundles.B().str("HG20").u32(0).bytes(o.toByteArray()).u32(0).done();
        List<String> got = new ArrayList<>();
        BundleReader r = open(b).onInterrupt(p -> got.add(new String(p.payload().readAllBytes(), StandardCharsets.ISO_8859_1)));
        assertThat(r.nextPart().payload().readAllBytes()).isEqualTo("AB".getBytes(StandardCharsets.ISO_8859_1));
        assertThat(got).containsExactly("hello");
        assertThat(r.nextPart()).isNull();
    }

    @Test
    void interruptErrorAbortRejectsAndShapesOfBadInterruptAreFormatErrors() throws IOException {
        byte[] abort = part("error:abort", 1, 1, new String[][] {{"message", "boom"}});
        byte[] cg = part("changegroup", 1, 0, NONE);
        byte[] mid = new RawBundles.B().bytes(RawBundles.partHeader("output", 0, 0)).bytes(chunk("A"))
                .u32(0xffffffffL).bytes(abort).bytes(chunk("B")).u32(0).done();
        byte[] b = new RawBundles.B().str("HG20").u32(0).bytes(mid).u32(0).done();
        assertThatThrownBy(() -> open(b).nextPart().payload().readAllBytes())
                .isInstanceOfSatisfying(BundleException.class, e -> {
                    assertThat(e.reason()).isEqualTo(Reason.REMOTE_ABORT);
                    assertThat(e.detail()).isEqualTo("boom");
                });
        byte[] mid2 = new RawBundles.B().bytes(RawBundles.partHeader("output", 0, 0)).u32(0xffffffffL).bytes(cg)
                .u32(0).done();
        byte[] b2 = new RawBundles.B().str("HG20").u32(0).bytes(mid2).u32(0).done();
        assertThat(reasonOf(b2)).isEqualTo(Reason.FORMAT);
    }

    @Test
    void duplicateParamKeysAreRejected() {
        assertThat(reasonOf(bundle2("", part("output", 0, 0, new String[][] {{"a", "1"}, {"a", "2"}}))))
                .isEqualTo(Reason.FORMAT);
    }

    @Test
    void headerOverrunIsFormatErrorButExtraBytesInHeaderAreAccepted() throws IOException {
        byte[] hdr = new RawBundles.B().u8(6).str("output").u32(0).u8(0).u8(0).str("junk").done();
        byte[] ok = new RawBundles.B().str("HG20").u32(0).u32(hdr.length).bytes(hdr).u32(0).u32(0).done();
        assertThat(kinds(ok)).containsExactly("output");
        byte[] bad = new RawBundles.B().u8(6).str("output").u32(0).u8(1).u8(0).u8(200).u8(0).done();
        byte[] b = new RawBundles.B().str("HG20").u32(0).u32(bad.length).bytes(bad).u32(0).u32(0).done();
        assertThat(reasonOf(b)).isEqualTo(Reason.FORMAT);
    }

    @Test
    void declaredHugeLengthsAreRejectedImmediatelyOrTruncatedWithoutAllocation() {
        // inputs that only declare a huge length: part header length, stream parameter length, chunk size
        assertThat(reasonOf(new RawBundles.B().str("HG20").u32(0).u32(600 * 1024).done())).isEqualTo(Reason.FORMAT);
        assertThat(reasonOf(new RawBundles.B().str("HG20").u32(100_000).done())).isEqualTo(Reason.FORMAT);
        assertThat(reasonOf(new RawBundles.B().str("HG20").u32(0x80000000L).done())).isEqualTo(Reason.FORMAT);
        byte[] big = new RawBundles.B().str("HG20").u32(0).bytes(RawBundles.partHeader("output", 0, 0))
                .u32(Integer.MAX_VALUE - 15).str("12345").done();
        assertThat(reasonOf(big)).isEqualTo(Reason.TRUNCATED);
    }

    @Test
    void inMemoryPartsShareATotalBudget() throws IOException {
        ExchangeLimits small = new ExchangeLimits(512 * 1024, 64 * 1024, 64 * 1024, 100, 27);
        byte[] chunkOf60 = "x".repeat(60).getBytes(StandardCharsets.ISO_8859_1);
        byte[] b = bundle2("", part("check:heads", 0, 0, NONE, chunk(chunkOf60)), part("check:heads", 1, 0, NONE, chunk(chunkOf60)));
        BundleReader r = BundleReader.open(new ByteArrayInputStream(b), small);
        assertThat(r.nextPart().payloadBytes(1000)).hasSize(60);
        assertThatThrownBy(() -> r.nextPart().payloadBytes(1000)).isInstanceOfSatisfying(BundleException.class,
                e -> assertThat(e.reason()).isEqualTo(Reason.LIMIT));
        // the per-part limit applies separately
        BundleReader r2 = BundleReader.open(new ByteArrayInputStream(b), ExchangeLimits.defaults());
        assertThatThrownBy(() -> r2.nextPart().payloadBytes(10)).isInstanceOf(BundleException.class);
    }

    @Test
    void drainRemainingConsumesUnknownPartsToTheEndMarker() throws IOException {
        byte[] b = bundle2("", part("output", 0, 0, NONE, chunk("a")), part("X-UNKNOWN", 1, 0, NONE, chunk("b")));
        ByteArrayInputStream in = new ByteArrayInputStream(b);
        BundleReader r = BundleReader.open(in, ExchangeLimits.defaults());
        r.nextPart();
        r.drainRemaining();
        assertThat(in.available()).isZero();
    }

    @Test
    void bundle1HeadersAndUnknownVersions() throws IOException {
        assertThatThrownBy(() -> open("HG30".getBytes(StandardCharsets.ISO_8859_1))).isInstanceOfSatisfying(
                BundleException.class, e -> assertThat(e.reason()).isEqualTo(Reason.FORMAT));
        assertThatThrownBy(() -> open("HG".getBytes(StandardCharsets.ISO_8859_1))).isInstanceOfSatisfying(
                BundleException.class, e -> assertThat(e.reason()).isEqualTo(Reason.TRUNCATED));
        assertThatThrownBy(() -> open("HG10XX".getBytes(StandardCharsets.ISO_8859_1))).isInstanceOf(BundleException.class);
        BundleReader r = open(new RawBundles.B().str("HG10UN").u32(0).u32(0).u32(0).done());
        assertThat(r.kind()).isEqualTo(BundleReader.Kind.BUNDLE1);
        assertThat(r.bundle1Compression()).isEqualTo("UN");
    }

    @Test
    void zstdWindowAboveLimitIsRejectedBeforeDecoding() throws Exception {
        // window descriptor: exponent 31 (1<<(10+21)) exceeds the 128 MiB limit
        byte[] frameHead = {0x28, (byte) 0xb5, 0x2f, (byte) 0xfd, 0x00, (byte) (21 << 3), 0x01, 0x00, 0x00};
        byte[] b = new RawBundles.B().str("HG20").u32(14).str("Compression=ZS").bytes(frameHead).done();
        assertThat(reasonOf(b)).isEqualTo(Reason.LIMIT);
    }
}
