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
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S04 E-85: the boundaries of the three length limits of stream installation (StreamStage): an entry name of 64 KiB, a line of 64 KiB, and all of
 * phaseroots at 64 MiB. Exceeding a limit is a format rejection and leaves no unpacked directory (the repository stays empty).
 */
class StreamStageLimitsTest {
    private Path work;
    private Path dir;
    private Watchdog wd;

    @BeforeEach
    void setUp() throws IOException {
        work = SafeFiles.newTempDir("stagelim-");
        dir = work.resolve("stage");
        wd = new Watchdog(0, 0, () -> false);
    }

    @AfterEach
    void tearDown() throws IOException {
        wd.close();
        SafeFiles.deleteTree(work);
    }

    private static void uvarint(ByteArrayOutputStream o, long v) {
        long x = v;
        while (x >= 0x80) {
            o.write((int) (x & 0x7f) | 0x80);
            x >>>= 7;
        }
        o.write((int) x);
    }

    private static InputStream v2Header(int nameLen) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write('s');
        uvarint(o, nameLen);
        uvarint(o, 1);
        o.writeBytes("a".repeat(Math.min(nameLen, 10)).getBytes(StandardCharsets.ISO_8859_1));
        return new ByteArrayInputStream(o.toByteArray());
    }

    @Test
    void S04_E_85_항목_이름은_64_KiB_까지_길이를_받고_넘으면_형식_거절() {
        int max = 1 << 16;
        assertThatThrownBy(() -> StreamStage.receiveV2(dir, "1".getBytes(), "1".getBytes(), "revlogv1".getBytes(), v2Header(max + 1), wd))
                .isInstanceOfSatisfying(RemoteException.class, e -> {
                    assertThat(e.kind()).isEqualTo(HgErrorKind.BAD_BUNDLE);
                    assertThat(e.getMessage()).contains("too long");
                });
        assertThat(dir).doesNotExist();
        // exactly 64 KiB does not hit the length limit (it ends for another reason, since the name bytes run short)
        assertThatThrownBy(() -> StreamStage.receiveV2(dir, "1".getBytes(), "1".getBytes(), "revlogv1".getBytes(), v2Header(max), wd))
                .isInstanceOfSatisfying(RemoteException.class, e -> assertThat(e.getMessage()).doesNotContain("too long"));
        assertThat(dir).doesNotExist();
    }

    private static InputStream v1Lines(String first, String second) {
        return new ByteArrayInputStream((first + "\n" + second + "\n").getBytes(StandardCharsets.ISO_8859_1));
    }

    @Test
    void S04_E_85_한_줄은_64_KiB_까지_받고_넘으면_거절() {
        int max = 1 << 16;
        assertThatThrownBy(() -> StreamStage.receiveV1(dir, v1Lines("0", "1".repeat(max + 1)), Set.of("revlogv1"), wd))
                .isInstanceOfSatisfying(RemoteException.class, e -> {
                    assertThat(e.kind()).isEqualTo(HgErrorKind.PROTOCOL);
                    assertThat(e.getMessage()).contains("too long");
                });
        // a line of exactly 64 KiB is accepted by length (it is rejected for another reason, a malformed header)
        assertThatThrownBy(() -> StreamStage.receiveV1(dir, v1Lines("0", "1".repeat(max)), Set.of("revlogv1"), wd))
                .isInstanceOfSatisfying(RemoteException.class, e -> assertThat(e.getMessage()).doesNotContain("too long"));
    }

    @Test
    void S04_E_85_phaseroots_전체는_64_MiB_까지_받고_넘으면_형식_거절하며_폴더가_남지_않는다() throws Exception {
        long over = (64L << 20) + 1;
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        head.write('s');
        uvarint(head, "phaseroots".length());
        uvarint(head, over);
        head.writeBytes("phaseroots".getBytes(StandardCharsets.ISO_8859_1));
        byte[] h = head.toByteArray();
        InputStream payload = new InputStream() {
            private int pos;
            private long sent;

            @Override
            public int read() {
                if (pos < h.length) {
                    return h[pos++] & 0xff;
                }
                if (sent < over) {
                    sent++;
                    return '\n';
                }
                return -1;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                int n = 0;
                while (n < len) {
                    int c = read();
                    if (c < 0) {
                        break;
                    }
                    b[off + n++] = (byte) c;
                }
                return n == 0 ? -1 : n;
            }
        };
        assertThatThrownBy(() -> StreamStage.receiveV2(dir, Long.toString(over).getBytes(), "1".getBytes(), "revlogv1".getBytes(), payload, wd))
                .isInstanceOfSatisfying(RemoteException.class, e -> {
                    assertThat(e.kind()).isEqualTo(HgErrorKind.BAD_BUNDLE);
                    assertThat(e.getMessage()).contains("too large");
                });
        assertThat(dir).doesNotExist();
    }

    @Test
    void S04_E_83_분리형_manifest_의_nodemap_이름을_받아들이고_저장소_파일로_두지_않는다() throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int count = 0;
        long bytes = 0;
        for (String[] e : new String[][] {{"00manifest.i", "MI"}, {"00manifest.d", "MD"}, {"00manifest.n", "docket"}, {"00changelog.n", "docket"},
            {"00manifest-0123456789abcdef.nd", "data"}, {"00changelog-0123456789abcdef.nd", "data"}, {"data/a.i", "A"}}) {
            o.write('s');
            uvarint(o, e[0].length());
            uvarint(o, e[1].length());
            o.writeBytes(e[0].getBytes(StandardCharsets.ISO_8859_1));
            o.writeBytes(e[1].getBytes(StandardCharsets.ISO_8859_1));
            count++;
            bytes += e[1].length();
        }
        try (StreamStage st = StreamStage.receiveV2(dir, Long.toString(bytes).getBytes(), Integer.toString(count).getBytes(), "revlogv1".getBytes(),
                new ByteArrayInputStream(o.toByteArray()), wd)) {
            // the nodemap file is accepted but not unpacked (the receiving side rebuilds it)
            assertThat(st.files()).extracting(StreamStage.Entry::logical).containsExactly("00manifest.i", "00manifest.d", "data/a.i");
        }
    }

    private static byte[] v2Entries(String[][] entries) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (String[] e : entries) {
            o.write('s');
            uvarint(o, e[0].length());
            uvarint(o, e[1].length());
            o.writeBytes(e[0].getBytes(StandardCharsets.ISO_8859_1));
            o.writeBytes(e[1].getBytes(StandardCharsets.ISO_8859_1));
        }
        return o.toByteArray();
    }

    private void refusedV2(String bytecount, String filecount, byte[] payload) {
        assertThatThrownBy(() -> StreamStage.receiveV2(dir, bytecount.getBytes(), filecount.getBytes(), "revlogv1".getBytes(),
                new ByteArrayInputStream(payload), wd))
                .as("bytecount %s filecount %s", bytecount, filecount)
                .isInstanceOfSatisfying(RemoteException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.BAD_BUNDLE));
        assertThat(dir).doesNotExist();
    }

    @Test
    void S08_R_89a_같은_이름_둘과_개수_길이_불일치는_거절한다() {
        byte[] two = v2Entries(new String[][] {{"data/a.i", "AA"}, {"data/b.i", "BB"}});
        refusedV2("4", "2", v2Entries(new String[][] {{"data/a.i", "AA"}, {"data/a.i", "ZZ"}}));
        refusedV2("4", "1", two);
        // ("2", "1") is bytes left over after one entry and is accepted like hg (S04 E-61b)
        refusedV2("4", "3", two);
        refusedV2("3", "2", two);
        refusedV2("5", "2", two);
    }

    private void refusedV1(String wire) {
        assertThatThrownBy(() -> StreamStage.receiveV1(dir, new ByteArrayInputStream(wire.getBytes(StandardCharsets.ISO_8859_1)),
                Set.of("revlogv1"), wd)).as(wire)
                .isInstanceOfSatisfying(RemoteException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.BAD_BUNDLE));
        assertThat(dir).doesNotExist();
    }

    @Test
    void S08_R_89a_v1_의_hg_덧붙임을_떼면_겹치는_이름과_개수_길이_불일치는_거절한다() {
        refusedV1("0\n2 4\ndata/a.i.hg/x.i\u00002\nAAdata/a.i/x.i\u00002\nBB");
        refusedV1("0\n1 4\ndata/a.i\u00002\nAAdata/b.i\u00002\nBB");
        refusedV1("0\n3 4\ndata/a.i\u00002\nAAdata/b.i\u00002\nBB");
        refusedV1("0\n2 3\ndata/a.i\u00002\nAAdata/b.i\u00002\nBB");
        refusedV1("0\n2 5\ndata/a.i\u00002\nAAdata/b.i\u00002\nBB");
    }
}
