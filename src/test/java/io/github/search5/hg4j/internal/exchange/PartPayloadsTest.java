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
import io.github.search5.hg4j.internal.exchange.PartPayloads.BookmarkEntry;
import io.github.search5.hg4j.internal.exchange.PartPayloads.BranchEntry;
import io.github.search5.hg4j.internal.exchange.PartPayloads.Fnode;
import io.github.search5.hg4j.internal.exchange.PartPayloads.Key;
import io.github.search5.hg4j.internal.exchange.PartPayloads.PhaseHead;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Verifies part payload formats (S04 5.1, E-24, E-25): encode/decode round trips and format errors on truncated records. */
class PartPayloadsTest {
    private static byte[] n(int v) {
        byte[] b = new byte[20];
        Arrays.fill(b, (byte) v);
        return b;
    }

    private static byte[] s(String x) {
        return x.getBytes(StandardCharsets.ISO_8859_1);
    }

    @Test
    void nodeListRoundTripAndTruncatedRecordIsAFormatError() throws Exception {
        byte[] p = PartPayloads.encodeNodes(List.of(n(1), n(2)));
        assertThat(p).hasSize(40);
        assertThat(PartPayloads.decodeNodes(p)).hasSize(2);
        assertThat(PartPayloads.decodeNodes(new byte[0])).isEmpty();
        assertThatThrownBy(() -> PartPayloads.decodeNodes(Arrays.copyOf(p, 39))).isInstanceOfSatisfying(
                BundleException.class, e -> assertThat(e.reason()).isEqualTo(Reason.FORMAT));
    }

    @Test
    void phaseListRoundTripUsesBigEndianNumbers() throws Exception {
        byte[] p = PartPayloads.encodePhases(List.of(new PhaseHead(0, n(1)), new PhaseHead(2, n(3))));
        assertThat(p).hasSize(48);
        assertThat(Arrays.copyOf(p, 4)).isEqualTo(new byte[4]);
        assertThat(p[27]).isEqualTo((byte) 2);
        List<PhaseHead> back = PartPayloads.decodePhases(p);
        assertThat(back.get(1).phase()).isEqualTo(2);
        assertThat(back.get(1).node()).isEqualTo(n(3));
        assertThatThrownBy(() -> PartPayloads.decodePhases(Arrays.copyOf(p, 47))).isInstanceOf(BundleException.class)
                .hasMessageContaining("phase-heads");
    }

    @Test
    void bookmarkListWithAbsentMarkerAndTruncation() throws Exception {
        byte[] ff = new byte[20];
        Arrays.fill(ff, (byte) 0xff);
        byte[] p = PartPayloads.encodeBookmarks(List.of(new BookmarkEntry(n(5), s("main")), new BookmarkEntry(ff, s("gone"))));
        List<BookmarkEntry> back = PartPayloads.decodeBookmarks(p);
        assertThat(back).hasSize(2);
        assertThat(back.get(0).name()).isEqualTo(s("main"));
        assertThat(PartPayloads.isAbsentMarker(back.get(1).node())).isTrue();
        assertThat(PartPayloads.isAbsentMarker(back.get(0).node())).isFalse();
        for (int cut : new int[] {10, 21, p.length - 1}) {
            assertThatThrownBy(() -> PartPayloads.decodeBookmarks(Arrays.copyOf(p, cut))).isInstanceOf(BundleException.class)
                    .hasMessageContaining("bookmark");
        }
    }

    @Test
    void keyLinesJoinWithNewlineAndEmptyListIsEmptyPayload() throws Exception {
        assertThat(PartPayloads.encodeKeys(List.of())).isEmpty();
        byte[] p = PartPayloads.encodeKeys(List.of(new Key(s("a"), s("1")), new Key(s("b"), s(""))));
        assertThat(p).isEqualTo(s("a\t1\nb\t"));
        List<Key> back = PartPayloads.decodeKeys(p);
        assertThat(back.get(1).value()).isEmpty();
        assertThat(PartPayloads.decodeKeys(new byte[0])).isEmpty();
        assertThatThrownBy(() -> PartPayloads.decodeKeys(s("no tab here"))).isInstanceOf(BundleException.class);
    }

    @Test
    void fnodesIgnoreATailShorterThan40Bytes() {
        byte[] p = PartPayloads.encodeFnodes(List.of(new Fnode(n(1), n(2)), new Fnode(n(3), new byte[20])));
        assertThat(PartPayloads.decodeFnodes(p)).hasSize(2);
        byte[] tail = Arrays.copyOf(p, p.length + 17);
        assertThat(PartPayloads.decodeFnodes(tail)).hasSize(2);
    }

    @Test
    void branchEntriesRoundTripAndTruncation() throws Exception {
        byte[] p = PartPayloads.encodeBranches(List.of(new BranchEntry(s("default"), List.of(n(1), n(2)), List.of(n(3))),
                new BranchEntry(s("stable"), List.of(n(4)), List.of())));
        List<BranchEntry> back = PartPayloads.decodeBranches(p);
        assertThat(back).hasSize(2);
        assertThat(back.get(0).open()).hasSize(2);
        assertThat(back.get(0).closed()).hasSize(1);
        assertThat(back.get(1).closed()).isEmpty();
        assertThatThrownBy(() -> PartPayloads.decodeBranches(Arrays.copyOf(p, p.length - 3))).isInstanceOf(BundleException.class);
        // a declared count larger than the input is rejected without pre-allocating for it
        byte[] huge = {0, 0, 0, 1, 0x7f, (byte) 0xff, (byte) 0xff, (byte) 0xff, 0, 0, 0, 0, 'x'};
        assertThatThrownBy(() -> PartPayloads.decodeBranches(huge)).isInstanceOf(BundleException.class);
    }

    @Test
    void changegroupReturnCodes() {
        assertThat(PartPayloads.changegroupReturn(1, 1)).isEqualTo(1);
        assertThat(PartPayloads.changegroupReturn(1, 3)).isEqualTo(3);
        assertThat(PartPayloads.changegroupReturn(3, 1)).isEqualTo(-3);
        assertThat(PartPayloads.changegroupReturn(0, 1)).isEqualTo(2);
    }
}
