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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.query.ObsMarker;
import io.github.search5.hg4j.internal.query.ObsStore;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.Transaction;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S17 U1 (RT-12, the storage part of RT-45, RT-59): appending to the obsstore, conversion between version 0 and version 1, de-duplication, rollback. */
class ObsStoreWriterTest {
    private Path root;
    private Path repo;

    @BeforeEach
    void setUp() throws Exception {
        root = SafeFiles.newTempDir("obsw");
        repo = root.resolve("r");
        Hg.init().setDirectory(repo).call().close();
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(root);
    }

    private static byte[] node(int n) {
        byte[] b = new byte[20];
        Arrays.fill(b, (byte) n);
        return b;
    }

    private static byte[][] kv(String k, String v) {
        return new byte[][] {k.getBytes(StandardCharsets.ISO_8859_1), v.getBytes(StandardCharsets.ISO_8859_1)};
    }

    private static List<byte[][]> ml(byte[][]... entries) {
        return new ArrayList<>(Arrays.asList(entries));
    }

    private static ObsMarker marker(int p, int s, int flags, double time, int tzSeconds, List<byte[]> parents,
            List<byte[][]> meta) {
        return new ObsMarker(node(p), List.of(node(s)), flags, time, tzSeconds, parents, meta);
    }

    private Path obsstore() {
        return repo.resolve(".hg/store/obsstore");
    }

    private long append(boolean commit, Collection<ObsMarker> markers) throws Exception {
        try (Transaction tx = Transaction.open(RepoLayout.open(repo), "test", List.of(), 1000)) {
            long n = ObsStoreWriter.append(markers, tx);
            if (commit) {
                tx.commit();
            }
            return n;
        }
    }

    /** Writes the same value as version 0 and reads it back (the read-back of a version 0 record as {@code listkeys obsolete} produces it). */
    private static ObsMarker viaV0(ObsMarker m) throws Exception {
        byte[] rec = ObsMarkerCodec.encodeV0(m);
        Path f = Files.createTempFile("v0", ".obs");
        try {
            byte[] all = new byte[rec.length + 1];
            System.arraycopy(rec, 0, all, 1, rec.length);
            Files.write(f, all);
            return ObsStore.read(f).get(0);
        } finally {
            Files.delete(f);
        }
    }

    @Test
    void aNewFileIsVersionOneAndDuplicatesAreSkipped() throws Exception {
        ObsMarker a = marker(1, 2, 0, 1000.0, 3600, null, ml(kv("user", "u")));
        assertThat(append(true, List.of(a, a))).isEqualTo(1);
        assertThat(Files.readAllBytes(obsstore())[0]).isEqualTo((byte) 1);
        assertThat(append(true, List.of(a))).isZero();
        long len = Files.size(obsstore());
        assertThat(append(true, List.of(a, marker(3, 4, 0, 1000.0, 3600, null, List.of())))).isEqualTo(1);
        assertThat(Files.size(obsstore())).isGreaterThan(len);
        assertThat(ObsStore.read(obsstore())).hasSize(2);
    }

    @Test
    void anAbortedTransactionLeavesTheFileUnchanged() throws Exception {
        ObsMarker a = marker(1, 2, 0, 1000.0, 0, null, List.of());
        assertThat(append(false, List.of(a))).isEqualTo(1);
        assertThat(obsstore()).satisfiesAnyOf(p -> assertThat(p).doesNotExist(), p -> assertThat(Files.size(p)).isZero());
        append(true, List.of(a));
        long len = Files.size(obsstore());
        append(false, List.of(marker(9, 8, 0, 5.0, 0, null, List.of())));
        assertThat(Files.size(obsstore())).isEqualTo(len);
    }

    @Test
    void versionZeroTimeZonesAreRoundedDownToMinutes() throws Exception {
        int[][] cases = {{30, 0}, {-30, -60}, {90, 60}, {3600, 3600}, {-32400, -32400}, {0, 0}};
        List<ObsMarker> in = new ArrayList<>();
        for (int i = 0; i < cases.length; i++) {
            in.add(marker(10 + i, 2, 0, i == 0 ? 1000.5 : 1000.0, cases[i][0], null, List.of()));
        }
        assertThat(append(true, in)).isEqualTo(cases.length);
        List<ObsMarker> got = ObsStore.read(obsstore());
        for (int i = 0; i < cases.length; i++) {
            assertThat(got.get(i).tzSeconds()).as("case %d", i).isEqualTo(cases[i][1]);
        }
        assertThat(got.get(0).time()).isEqualTo(1000.5);
    }

    @Test
    void aMarkerThatVersionOneCannotHoldIsRefusedAndNothingIsWritten() throws Exception {
        ObsMarker ok = marker(1, 2, 0, 1000.0, 0, null, List.of());
        ObsMarker big = marker(3, 4, 0, 1000.0, 0, null, ml(kv("note", "x".repeat(300))));
        assertThatThrownBy(() -> append(true, List.of(ok, big))).isInstanceOf(ObsMarkerRefusedException.class);
        assertThat(obsstore()).satisfiesAnyOf(p -> assertThat(p).doesNotExist(), p -> assertThat(Files.size(p)).isZero());
    }

    @Test
    void parentsAndMetaReadBackThroughVersionZeroWithTheSameValues() throws Exception {
        ObsMarker m = new ObsMarker(node(1), List.of(node(2), node(3)), 1, 1000.5, -32400,
                List.of(node(7), node(8)), ml(kv("note", "n"), kv("user", "alice")));
        ObsMarker back = viaV0(m);
        assertThat(back.describe()).isEqualTo(m.describe());
    }

    @Test
    void versionZeroCannotHoldSomeVersionOneMarkers() throws Exception {
        List<ObsMarker> unwritable = List.of(
                marker(1, 2, 256, 1.0, 0, null, List.of()),
                marker(1, 2, 0x8000, 1.0, 0, null, List.of()),
                marker(1, 2, 0, 1.0, 0, null, ml(kv("date", "x"))),
                marker(1, 2, 0, 1.0, 0, null, ml(kv("p1", "x"))),
                marker(1, 2, 0, 1.0, 0, null, ml(kv("p0", "x"))),
                marker(1, 2, 0, 1.0, 0, null, ml(kv("a:b", "x"))),
                marker(1, 2, 0, 1.0, 0, null, ml(kv("a", "x\0y"))));
        for (ObsMarker m : unwritable) {
            assertThat(ObsMarkerCodec.expressibleV0(m)).as(m.describe()).isFalse();
            assertThatThrownBy(() -> ObsMarkerCodec.encodeV0(m)).isInstanceOf(ObsMarkerRefusedException.class);
        }
        assertThat(ObsMarkerCodec.expressibleV0(marker(1, 2, 0, 1.0, 0, List.of(), List.of()))).isTrue();
        assertThat(ObsMarkerCodec.expressibleV0(marker(1, 2, 0, 1.0, 0, List.of(node(5), node(6)), List.of()))).isTrue();
    }

    @Test
    void appendingToAVersionZeroFileKeepsVersionZeroAndRefusesUnwritableMarkers() throws Exception {
        ObsMarker first = marker(1, 2, 0, 1000.0, 0, null, List.of());
        byte[] rec = ObsMarkerCodec.encodeV0(first);
        byte[] file = new byte[rec.length + 1];
        System.arraycopy(rec, 0, file, 1, rec.length);
        Files.createDirectories(obsstore().getParent());
        Files.write(obsstore(), file);
        // the same marker given in version 1 form is a duplicate
        assertThat(append(true, List.of(first))).isZero();
        assertThat(append(true, List.of(marker(3, 4, 0, 1000.0, 30, List.of(node(5), node(6)), ml(kv("user", "u"))))))
                .isEqualTo(1);
        assertThat(Files.readAllBytes(obsstore())[0]).isZero();
        long len = Files.size(obsstore());
        assertThatThrownBy(() -> append(true, List.of(marker(5, 6, 256, 1.0, 0, null, List.of()))))
                .isInstanceOf(ObsMarkerRefusedException.class);
        assertThat(Files.size(obsstore())).isEqualTo(len);
        assertThat(ObsStore.read(obsstore())).hasSize(2);
    }

    @Test
    void appendingManyMarkersWritesEachOnce() throws Exception {
        // Goes through the path where the index grows to 100,000 markers. Adding the same markers again writes nothing
        List<ObsMarker> many = new ArrayList<>();
        for (int i = 0; i < 100_000; i++) {
            byte[] p = new byte[20];
            p[0] = (byte) (i >>> 16);
            p[1] = (byte) (i >>> 8);
            p[2] = (byte) i;
            many.add(new ObsMarker(p, List.of(node(2)), 0, 1.0, 0, null, List.of()));
        }
        assertThat(append(true, many)).isEqualTo(100_000);
        assertThat(append(true, many)).isZero();
    }
}
