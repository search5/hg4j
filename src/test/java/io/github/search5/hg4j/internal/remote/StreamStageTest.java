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
package io.github.search5.hg4j.internal.remote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.errors.HgErrorKind;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import vectors.SafeFiles;

/**
 * 받은 stream(STREAM2 파트와 stream_out 답)을 임시 폴더에 풀어 두는 일(S08 R-88, R-89; S04 10절, E-53~E-58): 이름 검사(저장소 밖
 * 쓰기 금지), 요구 사항 점검(쓰기 전에 거절), 개수와 바이트 수 확인, 끊김, 취소. 정상과 거절 모두 풀어 둔 폴더 밖에는 아무것도 쓰지 않는다.
 */
class StreamStageTest {
    private Path work;
    private Path dir;
    private Watchdog wd;

    @BeforeEach
    void setUp() throws IOException {
        work = SafeFiles.newTempDir("stage-");
        dir = work.resolve("stage");
        wd = new Watchdog(0, 0, () -> false);
    }

    @AfterEach
    void tearDown() throws IOException {
        wd.close();
        SafeFiles.deleteTree(work);
    }

    // ---- 입력 만들기

    private static void uvarint(ByteArrayOutputStream o, long v) {
        long x = v;
        while (x >= 0x80) {
            o.write((int) (x & 0x7f) | 0x80);
            x >>>= 7;
        }
        o.write((int) x);
    }

    /** STREAM2 payload 를 만든다. */
    private static final class V2 {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        int count;
        long bytes;

        V2 entry(char kind, String name, byte[] data) {
            byte[] n = name.getBytes(StandardCharsets.ISO_8859_1);
            out.write(kind);
            uvarint(out, n.length);
            uvarint(out, data.length);
            out.writeBytes(n);
            out.writeBytes(data);
            count++;
            bytes += data.length;
            return this;
        }

        V2 s(String name, String data) {
            return entry('s', name, data.getBytes(StandardCharsets.ISO_8859_1));
        }

        InputStream in() {
            return new ByteArrayInputStream(out.toByteArray());
        }

        StreamStage stage(Path dir, String reqs, Watchdog wd) throws IOException {
            return StreamStage.receiveV2(dir, Long.toString(bytes).getBytes(StandardCharsets.US_ASCII),
                    Integer.toString(count).getBytes(StandardCharsets.US_ASCII), reqs.getBytes(StandardCharsets.US_ASCII), in(), wd);
        }
    }

    private static final String REQ = "generaldelta%2Crevlogv1%2Csparserevlog";

    private static String read(StreamStage.Entry e) throws IOException {
        return Files.readString(e.file(), StandardCharsets.ISO_8859_1);
    }

    private long fileCountOutside() throws IOException {
        try (Stream<Path> s = Files.list(work)) {
            return s.filter(p -> !p.equals(dir)).count();
        }
    }

    // ---- 정상

    @Test
    void v2EntriesAreStagedWithTheirBytesAndTheRequirementsAreDecoded() throws Exception {
        V2 p = new V2().s("data/a.i", "AAAA").s("data/a.d", "bb").s("00changelog.i", "CL").s("00manifest.i", "")
                .s("phaseroots", "1 " + "ab".repeat(20) + "\n");
        try (StreamStage st = p.stage(dir, REQ, wd)) {
            assertThat(st.requirements()).containsExactly("generaldelta", "revlogv1", "sparserevlog");
            assertThat(st.files()).extracting(StreamStage.Entry::logical)
                    .containsExactly("data/a.i", "data/a.d", "00changelog.i", "00manifest.i", "phaseroots");
            assertThat(st.files()).extracting(StreamStage.Entry::size).containsExactly(4L, 2L, 2L, 0L, 43L);
            assertThat(read(st.files().get(0))).isEqualTo("AAAA");
            assertThat(read(st.files().get(1))).isEqualTo("bb");
            for (StreamStage.Entry e : st.files()) {
                assertThat(e.file().toAbsolutePath().normalize()).startsWith(dir.toAbsolutePath().normalize());
            }
        }
        assertThat(dir).doesNotExist(); // 닫으면 풀어 둔 폴더가 사라진다
        assertThat(fileCountOutside()).isZero();
    }

    @Test
    void cacheEntriesAndNodemapFilesAreCheckedButNotStaged() throws Exception {
        V2 p = new V2().s("data/a.i", "A").entry('c', "branch2-served", new byte[] {1, 2, 3}).s("00changelog.n", "N")
                .s("00changelog-0123abcd.nd", "ND").s("00manifest.n", "M");
        try (StreamStage st = p.stage(dir, REQ, wd)) {
            assertThat(st.files()).extracting(StreamStage.Entry::logical).containsExactly("data/a.i");
        }
    }

    @Test
    void emptyStreamIsAccepted() throws Exception {
        try (StreamStage st = new V2().stage(dir, "revlogv1", wd)) {
            assertThat(st.files()).isEmpty();
            assertThat(st.requirements()).containsExactly("revlogv1");
        }
    }

    @Test
    void largeEntryIsCopiedWithoutHoldingItInTheHeap() throws Exception {
        byte[] block = new byte[1 << 16];
        java.util.Arrays.fill(block, (byte) 7);
        int blocks = 64; // 4 MiB
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write('s');
        uvarint(o, 8);
        uvarint(o, (long) block.length * blocks);
        o.writeBytes("data/b.d".getBytes(StandardCharsets.ISO_8859_1));
        InputStream in = new InputStream() {
            private final InputStream head = new ByteArrayInputStream(o.toByteArray());
            private int served;
            private int pos;

            @Override
            public int read() throws IOException {
                byte[] one = new byte[1];
                int n = read(one, 0, 1);
                return n < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                int n = head.read(b, off, len);
                if (n >= 0) {
                    return n;
                }
                if (served == blocks) {
                    return -1;
                }
                int k = Math.min(len, block.length - pos);
                System.arraycopy(block, pos, b, off, k);
                pos += k;
                if (pos == block.length) {
                    pos = 0;
                    served++;
                }
                return k;
            }
        };
        try (StreamStage st = StreamStage.receiveV2(dir, Long.toString((long) block.length * blocks).getBytes(StandardCharsets.US_ASCII),
                "1".getBytes(StandardCharsets.US_ASCII), "revlogv1".getBytes(StandardCharsets.US_ASCII), in, wd)) {
            assertThat(Files.size(st.files().get(0).file())).isEqualTo((long) block.length * blocks);
        }
    }

    // ---- 이름 검사: 저장소 밖에 아무것도 쓰지 않는다

    @ParameterizedTest
    @ValueSource(strings = {"/etc/passwd", "../x.i", "data/../../x.i", "data/a/../../../x.i", "data//a.i", "data/./a.i", "data/",
            "data/.i/..", "", "x", "data/a.txt", "data/a", "00changelog", "00changelog.x", "obsstore", "fncache", "requires",
            "store/data/a.i", "undo", "journal", ".hg/hgrc", "data/a\0b.i"})
    void badStoreNamesAreRejectedAndNothingIsWrittenOutside(String name) throws Exception {
        V2 p = new V2().s(name, "x");
        assertThatThrownBy(() -> p.stage(dir, REQ, wd)).isInstanceOfSatisfying(RemoteException.class,
                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.BAD_BUNDLE));
        assertThat(dir).doesNotExist();
        assertThat(fileCountOutside()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"../x", "/abs", "a/../../b", "", "a/./b", "a\0b"})
    void badCacheNamesAreRejectedToo(String name) throws Exception {
        V2 p = new V2().entry('c', name, new byte[] {1});
        assertThatThrownBy(() -> p.stage(dir, REQ, wd)).isInstanceOfSatisfying(RemoteException.class,
                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.BAD_BUNDLE));
        assertThat(dir).doesNotExist();
    }

    @Test
    void treeManifestDirectoriesAreUnsupported() {
        V2 p = new V2().s("meta/dir/00manifest.i", "x");
        assertThatThrownBy(() -> p.stage(dir, "revlogv1", wd)).isInstanceOfSatisfying(RemoteException.class,
                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.UNSUPPORTED_REQUIREMENT));
        assertThat(dir).doesNotExist();
    }

    @Test
    void unknownEntryKindAndDuplicateNamesAreRejected() {
        V2 a = new V2().entry('x', "data/a.i", new byte[] {1});
        assertThatThrownBy(() -> a.stage(dir, REQ, wd)).isInstanceOfSatisfying(RemoteException.class,
                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.BAD_BUNDLE));
        V2 b = new V2().s("data/a.i", "1").s("data/a.i", "2");
        assertThatThrownBy(() -> b.stage(dir, REQ, wd)).isInstanceOfSatisfying(RemoteException.class,
                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.BAD_BUNDLE));
        assertThat(dir).doesNotExist();
    }

    /** R3-14: 이름 길이 0, 10바이트를 넘는 uvarint(대소문자만 다른 이름은 거절이 아니라 별개 파일로 받는다: {@code namesThatDifferOnlyInCaseAreTwoFiles}). */
    @Test
    void zeroLengthNamesAndOverlongVarintsAreRejected() {
        ByteArrayOutputStream empty = new ByteArrayOutputStream();
        empty.write('s');
        uvarint(empty, 0);
        uvarint(empty, 1);
        empty.write(7);
        assertThatThrownBy(() -> StreamStage.receiveV2(dir, "1".getBytes(), "1".getBytes(), "revlogv1".getBytes(),
                new ByteArrayInputStream(empty.toByteArray()), wd)).isInstanceOfSatisfying(RemoteException.class,
                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.BAD_BUNDLE));
        assertThat(dir).doesNotExist();
        // 이름 길이가 11바이트짜리 uvarint(끝 표시 없이 10바이트 넘게 이어짐)
        ByteArrayOutputStream wide = new ByteArrayOutputStream();
        wide.write('s');
        for (int i = 0; i < 11; i++) {
            wide.write(0x81);
        }
        wide.write(1);
        assertThatThrownBy(() -> StreamStage.receiveV2(dir, "1".getBytes(), "1".getBytes(), "revlogv1".getBytes(),
                new ByteArrayInputStream(wide.toByteArray()), wd)).isInstanceOfSatisfying(RemoteException.class,
                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.BAD_BUNDLE));
        assertThat(dir).doesNotExist();
    }

    @Test
    void namesThatDifferOnlyInCaseAreTwoFiles() throws Exception {
        V2 v = new V2().s("data/A.i", "upper").s("data/a.i", "lower");
        try (StreamStage st = v.stage(dir, REQ, wd)) {
            assertThat(st.files()).hasSize(2);
            assertThat(st.files().stream().map(StreamStage.Entry::logical)).containsExactlyInAnyOrder("data/A.i", "data/a.i");
            assertThat(st.files().stream().map(StreamStageTest::fileName).distinct()).hasSize(2);
        }
    }

    private static String fileName(StreamStage.Entry e) {
        return e.file().getFileName().toString();
    }

    @Test
    void phaserootsMustBePhaseLines() {
        V2 p = new V2().s("phaseroots", "garbage\n");
        assertThatThrownBy(() -> p.stage(dir, REQ, wd)).isInstanceOfSatisfying(RemoteException.class,
                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.BAD_BUNDLE));
        assertThat(dir).doesNotExist();
    }

    // ---- 요구 사항: 쓰기 전에 거절

    @ParameterizedTest
    @ValueSource(strings = {"revlogv1%2Cexp-foo", "treemanifest", "store", "fncache", "dotencode", "share-safe", "shared",
            "persistent-nodemap", "bad name", "", "revlogv1%2C%2Cgeneraldelta", "REVLOGV1"})
    void unsupportedRequirementsAreRejectedBeforeAnyEntryIsRead(String reqs) {
        InputStream neverRead = new InputStream() {
            @Override
            public int read() {
                throw new AssertionError("요구 사항을 점검하기 전에 항목을 읽었다");
            }
        };
        assertThatThrownBy(() -> StreamStage.receiveV2(dir, "0".getBytes(StandardCharsets.US_ASCII),
                "1".getBytes(StandardCharsets.US_ASCII), reqs.getBytes(StandardCharsets.US_ASCII), neverRead, wd))
                .isInstanceOfSatisfying(RemoteException.class,
                        e -> assertThat(e.kind()).isIn(HgErrorKind.UNSUPPORTED_REQUIREMENT, HgErrorKind.BAD_BUNDLE));
        assertThat(dir).doesNotExist();
    }

    @Test
    void missingOrBadCountParametersAreRejected() {
        assertThatThrownBy(() -> StreamStage.receiveV2(dir, "x".getBytes(), "1".getBytes(), "revlogv1".getBytes(),
                new ByteArrayInputStream(new byte[0]), wd)).isInstanceOf(RemoteException.class);
        assertThatThrownBy(() -> StreamStage.receiveV2(dir, "1".getBytes(), "-1".getBytes(), "revlogv1".getBytes(),
                new ByteArrayInputStream(new byte[0]), wd)).isInstanceOf(RemoteException.class);
        assertThat(dir).doesNotExist();
    }

    // ---- 개수, 바이트, 끊김

    @Test
    void entryCountOrByteCountMismatchesAreRejected() {
        V2 p = new V2().s("data/a.i", "AAAA");
        // 개수가 더 많다고 했는데 입력이 끝남
        assertThatThrownBy(() -> StreamStage.receiveV2(dir, "4".getBytes(), "2".getBytes(), "revlogv1".getBytes(), p.in(), wd))
                .isInstanceOfSatisfying(RemoteException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.BAD_BUNDLE));
        // 바이트 수가 다름
        assertThatThrownBy(() -> StreamStage.receiveV2(dir, "5".getBytes(), "1".getBytes(), "revlogv1".getBytes(), p.in(), wd))
                .isInstanceOfSatisfying(RemoteException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.BAD_BUNDLE));
        assertThatThrownBy(() -> StreamStage.receiveV2(dir, "3".getBytes(), "1".getBytes(), "revlogv1".getBytes(), p.in(), wd))
                .isInstanceOfSatisfying(RemoteException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.BAD_BUNDLE));
        assertThat(dir).doesNotExist();
    }

    @Test
    void trailingBytesAfterTheDeclaredEntriesAreAcceptedLikeHg() throws java.io.IOException {
        // S04 E-61b(2026-12-09 286회차): 마지막 항목 뒤에 남는 바이트는 hg 처럼 받는다(보안 근거 없음)
        V2 p = new V2().s("data/a.i", "AAAA");
        byte[] more = new byte[p.out.size() + 3];
        System.arraycopy(p.out.toByteArray(), 0, more, 0, p.out.size());
        try (StreamStage st = StreamStage.receiveV2(dir, "4".getBytes(), "1".getBytes(), "revlogv1".getBytes(),
                new ByteArrayInputStream(more), wd)) {
            assertThat(st).isNotNull();
            assertThat(st.files()).hasSize(1);
        }
    }

    @Test
    void truncatedInputInsideAnEntryIsRejectedAndLeavesNothing() {
        V2 p = new V2().s("data/a.i", "AAAAAAAA").s("data/b.i", "BBBB");
        byte[] all = p.out.toByteArray();
        for (int cut : new int[] {1, 2, 3, 5, 14, 15, all.length - 1}) {
            byte[] part = java.util.Arrays.copyOf(all, cut);
            assertThatThrownBy(() -> StreamStage.receiveV2(dir, "12".getBytes(), "2".getBytes(), "revlogv1".getBytes(),
                    new ByteArrayInputStream(part), wd)).as("cut " + cut).isInstanceOfSatisfying(RemoteException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.BAD_BUNDLE));
            assertThat(dir).doesNotExist();
        }
    }

    @Test
    void declaredHugeEntryWithFiveBytesFailsWithoutAllocating() {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write('s');
        uvarint(o, 8);
        uvarint(o, 1L << 40);
        o.writeBytes("data/a.d".getBytes(StandardCharsets.ISO_8859_1));
        o.writeBytes(new byte[] {1, 2, 3, 4, 5});
        assertThatThrownBy(() -> StreamStage.receiveV2(dir, Long.toString(1L << 40).getBytes(), "1".getBytes(), "revlogv1".getBytes(),
                new ByteArrayInputStream(o.toByteArray()), wd)).isInstanceOfSatisfying(RemoteException.class,
                e -> assertThat(e.kind()).isEqualTo(HgErrorKind.BAD_BUNDLE));
        assertThat(dir).doesNotExist();
    }

    @Test
    void entryLargerThanTheDeclaredTotalIsRejectedBeforeItIsCopied() {
        V2 p = new V2().s("data/a.i", "AAAAAAAAAA");
        assertThatThrownBy(() -> StreamStage.receiveV2(dir, "3".getBytes(), "1".getBytes(), "revlogv1".getBytes(), p.in(), wd))
                .isInstanceOfSatisfying(RemoteException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.BAD_BUNDLE));
    }

    @Test
    void overlongNameLengthIsRejected() {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write('s');
        uvarint(o, 1L << 20);
        uvarint(o, 1);
        o.writeBytes("data/a.i".getBytes(StandardCharsets.ISO_8859_1));
        assertThatThrownBy(() -> StreamStage.receiveV2(dir, "1".getBytes(), "1".getBytes(), "revlogv1".getBytes(),
                new ByteArrayInputStream(o.toByteArray()), wd)).isInstanceOfSatisfying(RemoteException.class,
                e -> assertThat(e.kind()).isIn(HgErrorKind.BAD_BUNDLE, HgErrorKind.LIMIT_EXCEEDED));
        assertThat(dir).doesNotExist();
    }

    @Test
    void cancellationStopsTheCopyAndLeavesNothing() throws Exception {
        try (Watchdog cancelled = new Watchdog(0, 0, () -> true)) {
            V2 p = new V2().s("data/a.i", "AAAA");
            assertThatThrownBy(() -> p.stage(dir, REQ, cancelled)).isInstanceOfSatisfying(RemoteException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CANCELLED));
        }
        assertThat(dir).doesNotExist();
    }

    // ---- v1: stream_out

    /** stream_out 의 답을 만든다. */
    private static InputStream v1(String status, String header, String... nameAndData) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes((status + "\n").getBytes(StandardCharsets.ISO_8859_1));
        if (header != null) {
            o.writeBytes((header + "\n").getBytes(StandardCharsets.ISO_8859_1));
        }
        for (int i = 0; i < nameAndData.length; i += 2) {
            o.writeBytes(nameAndData[i].getBytes(StandardCharsets.ISO_8859_1));
            o.write(0);
            o.writeBytes((nameAndData[i + 1].length() + "\n" + nameAndData[i + 1]).getBytes(StandardCharsets.ISO_8859_1));
        }
        return new ByteArrayInputStream(o.toByteArray());
    }

    @Test
    void v1NamesLoseTheHgSuffixOfDirectoryComponents() throws Exception {
        InputStream in = v1("0", "5 9", "data/Dir.d.hg/File.I.i", "AA", "data/x.i.hg/y.d.hg/z.i", "BB", "data/a.hg.hg/b.i", "C",
                "00changelog.i", "DDD", "data/plain/file.d", "E");
        try (StreamStage st = StreamStage.receiveV1(dir, in, Set.of("revlogv1"), wd)) {
            assertThat(st.files()).extracting(StreamStage.Entry::logical).containsExactly("data/Dir.d/File.I.i",
                    "data/x.i/y.d/z.i", "data/a.hg/b.i", "00changelog.i", "data/plain/file.d");
            assertThat(st.requirements()).containsExactly("revlogv1");
        }
    }

    @Test
    void v1RefusalAndLockFailureAreTransportErrors() {
        for (String status : new String[] {"1", "2"}) {
            assertThatThrownBy(() -> StreamStage.receiveV1(dir, v1(status, null), Set.of("revlogv1"), wd))
                    .isInstanceOfSatisfying(RemoteException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.TRANSPORT));
        }
        assertThatThrownBy(() -> StreamStage.receiveV1(dir, v1("7", null), Set.of("revlogv1"), wd))
                .isInstanceOfSatisfying(RemoteException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.PROTOCOL));
        assertThat(dir).doesNotExist();
    }

    @Test
    void v1CountsAndNamesAreChecked() {
        // 총 바이트 수가 다름
        assertThatThrownBy(() -> StreamStage.receiveV1(dir, v1("0", "1 9", "data/a.i", "AA"), Set.of("revlogv1"), wd))
                .isInstanceOf(RemoteException.class);
        // 끊김
        assertThatThrownBy(() -> StreamStage.receiveV1(dir, v1("0", "2 4", "data/a.i", "AA"), Set.of("revlogv1"), wd))
                .isInstanceOf(RemoteException.class);
        // 경로 탈출
        assertThatThrownBy(() -> StreamStage.receiveV1(dir, v1("0", "1 2", "../a.i", "AA"), Set.of("revlogv1"), wd))
                .isInstanceOfSatisfying(RemoteException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.BAD_BUNDLE));
        // 모르는 요구 사항
        assertThatThrownBy(() -> StreamStage.receiveV1(dir, v1("0", "0 0"), Set.of("revlogv1", "exp-x"), wd))
                .isInstanceOfSatisfying(RemoteException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.UNSUPPORTED_REQUIREMENT));
        // 머리 줄이 틀림
        assertThatThrownBy(() -> StreamStage.receiveV1(dir, v1("0", "a b"), Set.of("revlogv1"), wd))
                .isInstanceOf(RemoteException.class);
        assertThat(dir).doesNotExist();
    }

    @Test
    void emptyDirectoryNameListsAreAcceptedAndCloseIsIdempotent() throws Exception {
        StreamStage st = StreamStage.receiveV1(dir, v1("0", "0 0"), Set.of("revlogv1"), wd);
        assertThat(st.files()).isEqualTo(List.of());
        st.close();
        st.close();
    }
}
