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
package vectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Unit tests of {@link HgRecording}. They need no real hg: a fake executable script that only prints a version line stands in for it. */
class HgRecordingTest {
    private static Path fakeHg(Path dir, String version) throws Exception {
        Path hg = dir.resolve("hg");
        Files.writeString(hg, "#!/bin/sh\necho 'Mercurial Distributed SCM (version " + version + ")'\n");
        hg.toFile().setExecutable(true);
        return hg;
    }

    /** Encoding to JSON and parsing back keeps every character (escapes, control characters, non-ASCII) and writes map keys in sorted order. */
    @Test
    void jsonRoundTripKeepsEveryCharacter() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("b", "줄\n탭\t따옴표\" 역슬래시\\ 제어\u0001 라틴é DEL\u007f");
        m.put("a", List.of(1L, true, "x"));
        m.put("n", null);
        String text = HgRecording.encode(m);
        assertThat(text).startsWith("{\"a\":[1,true,\"x\"],\"b\":");
        assertThat(HgRecording.encode(Json.parse(text))).isEqualTo(text);
        assertThat(Json.map(Json.parse(text)).get("b")).isEqualTo(m.get("b"));
    }

    /** A snapshot keeps only the files a reader needs (not caches, dirstate or undo files) and restores them, with fncache sorted. */
    @Test
    void snapshotRestoresTheFilesReadersNeed() throws Exception {
        Path src = SafeFiles.newTempDir("rec-src");
        Path dst = SafeFiles.newTempDir("rec-dst");
        try {
            Files.createDirectories(src.resolve(".hg/store/data"));
            Files.createDirectories(src.resolve(".hg/cache"));
            Files.writeString(src.resolve(".hg/requires"), "revlogv1\n");
            Files.write(src.resolve(".hg/store/data/a.i"), new byte[] {0, 1, (byte) 0xff});
            Files.writeString(src.resolve(".hg/store/fncache"), "data/b.i\ndata/a.i\n");
            Files.writeString(src.resolve(".hg/store/undo"), "x");
            Files.writeString(src.resolve(".hg/cache/tags2"), "x");
            Files.writeString(src.resolve(".hg/dirstate"), "x");
            Map<String, Object> snap = HgRecording.snapshotRepo(src);
            assertThat(snap.keySet()).containsExactlyInAnyOrder("requires", "store/data/a.i", "store/fncache");
            HgRecording.restoreRepo(snap, dst);
            assertThat(Files.readAllBytes(dst.resolve(".hg/store/data/a.i"))).containsExactly(0, 1, -1);
            // hg varies the fncache line order between runs, so the snapshot stores it sorted
            assertThat(Files.readString(dst.resolve(".hg/store/fncache"))).isEqualTo("data/a.i\ndata/b.i\n");
            assertThat(Files.exists(dst.resolve(".hg/dirstate"))).isFalse();
        } finally {
            SafeFiles.deleteTree(src);
            SafeFiles.deleteTree(dst);
        }
    }

    /** The uid in nodemap data file names and dockets is replaced by a zero placeholder, so runs with different uids give the same result. */
    @Test
    void nodemapUidInNamesAndDocketBecomesZero() {
        byte[] docket = new byte[2 + 32 + 8 + 20];
        docket[0] = 1;
        docket[1] = 8;
        System.arraycopy("2cdd1b1b".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1), 0, docket, 34, 8);
        Map<String, byte[]> in = new java.util.TreeMap<>();
        in.put("store/00changelog.n", docket);
        in.put("store/00changelog-2cdd1b1b.nd", new byte[] {7});
        in.put("store/00changelog.i", new byte[] {9});
        Map<String, byte[]> out = HgRecording.normalizeNodemapUid(in);
        assertThat(out.keySet()).containsExactly("store/00changelog-00000000.nd", "store/00changelog.i", "store/00changelog.n");
        assertThat(new String(out.get("store/00changelog.n"), 34, 8, java.nio.charset.StandardCharsets.ISO_8859_1)).isEqualTo("00000000");
        assertThat(out.get("store/00changelog-00000000.nd")).containsExactly(7);
        // two runs with different uids normalize to the same names
        System.arraycopy("deadbeef".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1), 0, docket, 34, 8);
        Map<String, byte[]> in2 = new java.util.TreeMap<>(in);
        in2.remove("store/00changelog-2cdd1b1b.nd");
        in2.put("store/00changelog-deadbeef.nd", new byte[] {7});
        in2.put("store/00changelog.n", docket);
        assertThat(HgRecording.normalizeNodemapUid(in2).keySet()).isEqualTo(out.keySet());
    }

    /** The uid of a data file is replaced even when its base name differs from that of the docket naming it, as with the undo backup docket {@code undo.backup.<base>.n.bck}. */
    @Test
    void nodemapUidOfADataFileIsReplacedEvenWhenOnlyABackupDocketNamesIt() {
        byte[] docket = new byte[2 + 32 + 8 + 20];
        docket[0] = 1;
        docket[1] = 8;
        System.arraycopy("2cdd1b1b".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1), 0, docket, 34, 8);
        Map<String, byte[]> in = new java.util.TreeMap<>();
        in.put("store/undo.backup.00changelog.n.bck", docket);
        in.put("store/00changelog-2cdd1b1b.nd", new byte[] {7});
        in.put("store/00manifest-2cdd1b1b.nd", new byte[] {8});
        assertThat(HgRecording.normalizeNodemapUid(in).keySet()).containsExactly(
                "store/00changelog-00000000.nd", "store/00manifest-00000000.nd", "store/undo.backup.00changelog.n.bck");
    }

    /** A scene without a recording runs the live code and leaves a notice (replay and check modes), and no recording file is written. */
    @Test
    void missingRecordingRunsLiveAndLeavesANotice() throws Exception {
        Path dir = SafeFiles.newTempDir("rec-fake");
        try {
            HgRecording rec = HgRecording.open("unit-no-such-recording-" + dir.getFileName(), fakeHg(dir, "7.2").toString());
            assertThat(rec.version()).isEqualTo("Mercurial Distributed SCM (version 7.2)");
            Map<String, Object> got = rec.obtain("s1", "script", () -> Map.of("x", 1L));
            assertThat(got).containsEntry("x", 1L);
            if (HgRecording.mode() == HgRecording.Mode.LIVE) {
                assertThat(rec.notices()).isEmpty(); // live mode records without a notice; flush is not called because it would write a file into the sources
            } else {
                assertThat(rec.notices()).singleElement().asString().contains("s1").contains("녹화가 없어");
                rec.flush(true); // in replay and check modes no file is written
            }
            assertThat(Files.exists(Path.of("src/test/resources/hg-recordings", "unit-no-such-recording-" + dir.getFileName() + ".jsonl.xz"))).isFalse();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /** Without a recording and without an hg executable the scene fails with an {@code AssertionError}. */
    @Test
    void missingRecordingWithoutHgFails() throws Exception {
        HgRecording rec = HgRecording.open("unit-no-hg-no-recording", "/nonexistent/hg");
        assertThat(rec.hgAvailable()).isFalse();
        assertThat(rec.hasRecordings()).isFalse();
        assertThatThrownBy(() -> rec.obtain("s", "script", () -> Map.of())).isInstanceOf(AssertionError.class).hasMessageContaining(HgRecording.mode() == HgRecording.Mode.REPLAY ? "hg 도 없음" : "실제 hg 가 필요함"); // the mode is decided by the environment variables
    }
}
