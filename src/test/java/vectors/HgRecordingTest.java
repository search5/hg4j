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

/** 정답 녹화 도구의 단위 시험(실제 hg 없이: 가짜 hg 실행 파일 하나로 버전 글만 낸다). */
class HgRecordingTest {
    private static Path fakeHg(Path dir, String version) throws Exception {
        Path hg = dir.resolve("hg");
        Files.writeString(hg, "#!/bin/sh\necho 'Mercurial Distributed SCM (version " + version + ")'\n");
        hg.toFile().setExecutable(true);
        return hg;
    }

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
            // fncache 는 줄 순서를 hg 가 실행마다 바꾸므로 정렬해 뜬다
            assertThat(Files.readString(dst.resolve(".hg/store/fncache"))).isEqualTo("data/a.i\ndata/b.i\n");
            assertThat(Files.exists(dst.resolve(".hg/dirstate"))).isFalse();
        } finally {
            SafeFiles.deleteTree(src);
            SafeFiles.deleteTree(dst);
        }
    }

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
        // 다른 uid 두 실행이 같은 값이 된다
        System.arraycopy("deadbeef".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1), 0, docket, 34, 8);
        Map<String, byte[]> in2 = new java.util.TreeMap<>(in);
        in2.remove("store/00changelog-2cdd1b1b.nd");
        in2.put("store/00changelog-deadbeef.nd", new byte[] {7});
        in2.put("store/00changelog.n", docket);
        assertThat(HgRecording.normalizeNodemapUid(in2).keySet()).isEqualTo(out.keySet());
    }

    /** docket 의 기준 이름과 데이터 파일의 기준 이름이 다른 경우(undo 백업 docket {@code undo.backup.<기준>.n.bck})에도 데이터 파일 이름이 바뀐다. */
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

    @Test
    void missingRecordingRunsLiveAndLeavesANotice() throws Exception {
        Path dir = SafeFiles.newTempDir("rec-fake");
        try {
            HgRecording rec = HgRecording.open("unit-no-such-recording-" + dir.getFileName(), fakeHg(dir, "7.2").toString());
            assertThat(rec.version()).isEqualTo("Mercurial Distributed SCM (version 7.2)");
            Map<String, Object> got = rec.obtain("s1", "script", () -> Map.of("x", 1L));
            assertThat(got).containsEntry("x", 1L);
            if (HgRecording.mode() == HgRecording.Mode.LIVE) {
                assertThat(rec.notices()).isEmpty(); // 재녹화 모드는 알림 없이 녹화한다. flush 는 소스에 파일을 쓰므로 부르지 않는다
            } else {
                assertThat(rec.notices()).singleElement().asString().contains("s1").contains("녹화가 없어");
                rec.flush(true); // 재생과 대조 모드에서는 파일을 쓰지 않는다
            }
            assertThat(Files.exists(Path.of("src/test/resources/hg-recordings", "unit-no-such-recording-" + dir.getFileName() + ".jsonl.xz"))).isFalse();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void missingRecordingWithoutHgFails() throws Exception {
        HgRecording rec = HgRecording.open("unit-no-hg-no-recording", "/nonexistent/hg");
        assertThat(rec.hgAvailable()).isFalse();
        assertThat(rec.hasRecordings()).isFalse();
        assertThatThrownBy(() -> rec.obtain("s", "script", () -> Map.of())).isInstanceOf(AssertionError.class).hasMessageContaining(HgRecording.mode() == HgRecording.Mode.REPLAY ? "hg 도 없음" : "실제 hg 가 필요함"); // 모드는 환경 변수가 정한다
    }
}
