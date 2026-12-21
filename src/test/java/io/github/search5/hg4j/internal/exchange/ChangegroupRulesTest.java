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

import io.github.search5.hg4j.internal.exchange.BundleException.Reason;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.Hex;

/** Implementation checks for changegroup reading (S04 section 7): chunk framing, delta base rules, flags, and truncation. */
class ChangegroupRulesTest {
    private static byte[] n(int v) {
        byte[] b = new byte[20];
        Arrays.fill(b, (byte) v);
        return b;
    }

    private static byte[] chunkOf(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            o.writeBytes(p);
        }
        byte[] body = o.toByteArray();
        return new RawBundles.B().u32(body.length + 4).bytes(body).done();
    }

    private static byte[] header(int version, byte[] node, byte[] p1, byte[] p2, byte[] base, byte[] link, int flags) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(node);
        o.writeBytes(p1);
        o.writeBytes(p2);
        if (version >= 2) {
            o.writeBytes(base);
        }
        o.writeBytes(link);
        if (version == 3) {
            o.write(flags >> 8);
            o.write(flags);
        }
        return o.toByteArray();
    }

    private static final byte[] END = new byte[4];

    private static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            o.writeBytes(p);
        }
        return o.toByteArray();
    }

    private static List<String> read(byte[] data, int version) throws IOException {
        List<String> out = new ArrayList<>();
        new ChangegroupReader(new ByteArrayInputStream(data), version, ExchangeLimits.defaults())
                .read(new ChangegroupReader.Visitor() {
                    @Override
                    public void segment(Segment s) {
                        out.add("seg " + s.kind() + " " + new String(s.name(), StandardCharsets.ISO_8859_1));
                    }

                    @Override
                    public void delta(DeltaEntry e) throws IOException {
                        out.add("rev " + Hex.encode(e.node()).substring(0, 2) + " base " + Hex.encode(e.base()).substring(0, 2)
                                + " flags " + e.flags() + " " + new String(e.data().readAllBytes(), StandardCharsets.ISO_8859_1));
                    }
                });
        return out;
    }

    @Test
    void version01BaseIsPreviousEntryThenP1() throws IOException {
        byte[] cg = cat(
                chunkOf(header(1, n(0xa1), n(0x11), n(0), null, n(0xa1), 0), "AA".getBytes()),
                chunkOf(header(1, n(0xa2), n(0xa1), n(0), null, n(0xa2), 0), "BB".getBytes()),
                END, END, END);
        assertThat(read(cg, 1)).containsExactly("seg CHANGELOG ", "rev a1 base 11 flags 0 AA", "rev a2 base a1 flags 0 BB",
                "seg MANIFEST ");
    }

    @Test
    void version02AndVersion03CarryBaseAndFlags() throws IOException {
        byte[] file = "f.txt".getBytes();
        byte[] cg3 = cat(END, END, END, chunkOf(file),
                chunkOf(header(3, n(0xb1), n(0x11), n(0), n(0x22), n(0xb1), 0x2000), "xy".getBytes()), END, END);
        assertThat(read(cg3, 3)).containsExactly("seg CHANGELOG ", "seg MANIFEST ", "seg FILE f.txt",
                "rev b1 base 22 flags 8192 xy");
        byte[] cg2 = cat(END, END, chunkOf(file),
                chunkOf(header(2, n(0xb1), n(0x11), n(0), n(0), n(0xb1), 0), new byte[0]), END, END);
        assertThat(read(cg2, 2)).contains("rev b1 base 00 flags 0 ");
    }

    @Test
    void badChunkLengthsAndShortHeaders() {
        for (int len : new int[] {1, 2, 3, 4, -1, -100}) {
            byte[] cg = new RawBundles.B().u32(len & 0xffffffffL).done();
            assertThatThrownBy(() -> read(cg, 1)).isInstanceOfSatisfying(BundleException.class,
                    e -> assertThat(e.reason()).isEqualTo(Reason.FORMAT));
        }
        byte[] shortHdr = cat(chunkOf(new byte[79]), END, END, END);
        assertThatThrownBy(() -> read(shortHdr, 1)).isInstanceOfSatisfying(BundleException.class,
                e -> assertThat(e.reason()).isEqualTo(Reason.FORMAT));
    }

    @Test
    void missingEndChunkAndTruncatedChunkAreTruncation() {
        byte[] noEnd = cat(END, END); // the empty chunk that ends the file section is missing
        assertThatThrownBy(() -> read(noEnd, 1)).isInstanceOfSatisfying(BundleException.class,
                e -> assertThat(e.reason()).isEqualTo(Reason.TRUNCATED));
        byte[] cut = cat(new RawBundles.B().u32(200).bytes(new byte[50]).done());
        assertThatThrownBy(() -> read(cut, 1)).isInstanceOfSatisfying(BundleException.class,
                e -> assertThat(e.reason()).isEqualTo(Reason.TRUNCATED));
    }

    @Test
    void version03TreeSectionMustBeEmpty() {
        byte[] withTree = cat(END, END, chunkOf("d1/".getBytes()), END, END, END);
        assertThatThrownBy(() -> read(withTree, 3)).isInstanceOfSatisfying(BundleException.class,
                e -> assertThat(e.reason()).isEqualTo(Reason.FORMAT));
    }

    @Test
    void fileNameChunkAboveLimitIsRejectedWithoutAllocation() {
        byte[] cg = cat(END, END, new RawBundles.B().u32(Integer.MAX_VALUE).done());
        assertThatThrownBy(() -> read(cg, 1)).isInstanceOfSatisfying(BundleException.class,
                e -> assertThat(e.reason()).isEqualTo(Reason.LIMIT));
    }

    @Test
    void unknownVersionsAreRejected() {
        for (String v : new String[] {"04", "00", "1", "05", ""}) {
            assertThatThrownBy(() -> ChangegroupReader.parseVersion(v)).isInstanceOf(BundleException.class);
        }
    }

    /** Treemanifest is not supported, so a directory chunk is rejected whether or not its name ends with {@code /}. */
    @Test
    void version03DirectorySegmentsAreRejectedWhateverTheName() {
        for (String name : List.of("d/", "d", "/", ".")) {
            byte[] cg = cat(END, END, chunkOf(name.getBytes(StandardCharsets.ISO_8859_1)), END, END, END);
            assertThatThrownBy(() -> read(cg, 3)).as(name).isInstanceOfSatisfying(BundleException.class,
                    e -> assertThat(e.reason()).isEqualTo(Reason.FORMAT));
        }
    }
}
