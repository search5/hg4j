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
package io.github.search5.hg4j.internal.revlog;

import static io.github.search5.hg4j.internal.revlog.TestRevlogWriter.Chunk.ZLIB;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Gap checks for S01: C-5, C-8, and the 16 MiB header limit of F-35. */
class S01SpecGapTest {
    private Path dir;
    private Path idx;
    private Path dat;

    @BeforeEach
    void setUp() throws IOException {
        dir = SafeFiles.newTempDir("s01gap-");
        idx = dir.resolve("f.i");
        dat = dir.resolve("f.d");
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(dir);
    }

    private Revlog open(TestRevlogWriter w) throws IOException {
        w.write(idx, dat);
        return Revlog.open(idx, dat);
    }

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    @Test
    void S01_C_5_범위_밖_개정은_IndexOutOfBounds_이고_node_는_바꿔도_내부에_영향이_없고_부모는_번호_또는_마이너스_1() throws Exception {
        TestRevlogWriter w = new TestRevlogWriter(true, true);
        int r0 = w.addFull(b("zero"), -1, -1, 0, ZLIB);
        int r1 = w.addFull(b("one"), r0, -1, 0, ZLIB);
        Revlog r = open(w);
        assertThat(r.count()).isEqualTo(2);
        for (int bad : new int[] {-1, 2, 100, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            assertThrows(IndexOutOfBoundsException.class, () -> r.node(bad), "node " + bad);
            assertThrows(IndexOutOfBoundsException.class, () -> r.p1(bad), "p1 " + bad);
            assertThrows(IndexOutOfBoundsException.class, () -> r.p2(bad), "p2 " + bad);
        }
        byte[] n = r.node(r1);
        assertThat(n).hasSize(20);
        byte[] keep = n.clone();
        Arrays.fill(n, (byte) 0);
        assertThat(r.node(r1)).as("호출자가 돌려받은 배열을 바꿔도 내부는 그대로").isEqualTo(keep);
        assertThat(r.find(keep)).isEqualTo(r1);
        assertThat(r.p1(r0)).isEqualTo(-1);
        assertThat(r.p2(r0)).isEqualTo(-1);
        assertThat(r.p1(r1)).isEqualTo(r0);
        assertThat(r.p2(r1)).isEqualTo(-1);
    }

    @Test
    void S01_C_8_fromHex_는_40자_16진수가_아니면_IllegalArgumentException() {
        String ok = "0123456789abcdefABCDEF0123456789abcdef01";
        assertThat(NodeId.fromHex(ok).toHex()).isEqualTo(ok.toLowerCase());
        for (String bad : new String[] {"", "0".repeat(39), "0".repeat(41), "g".repeat(40), "0".repeat(39) + "z", " " + "0".repeat(39),
            "0".repeat(39) + "\n", "0x" + "0".repeat(38), "é".repeat(40), "0".repeat(80)}) {
            assertThrows(IllegalArgumentException.class, () -> NodeId.fromHex(bad), "[" + bad.length() + "]");
        }
    }

    private static byte[] header(int innerBytes, boolean terminated) {
        byte[] head = b("\1\nk: ");
        byte[] out = new byte[head.length + innerBytes + (terminated ? 3 : 0)];
        System.arraycopy(head, 0, out, 0, head.length);
        Arrays.fill(out, head.length, head.length + innerBytes, (byte) 'x');
        if (terminated) {
            out[head.length + innerBytes] = '\n';
            out[head.length + innerBytes + 1] = 1;
            out[head.length + innerBytes + 2] = '\n';
        }
        return out;
    }

    @Test
    void S01_F_35b_끝맺지_않은_머리가_16_MiB_를_넘으면_거절하고_한도_안의_긴_머리는_받는다() throws Exception {
        int limit = 16 << 20;
        TestRevlogWriter w = new TestRevlogWriter(false, true);
        w.addFull(header(limit + 1024, false), -1, -1, 0, ZLIB);
        w.addFull(concat(header(limit - 1024, true), b("body\n")), -1, -1, 0, ZLIB);
        Revlog r = open(w);
        Filelog f = Filelog.of(r, false);
        RepoFormatException e = assertThrows(RepoFormatException.class, () -> f.content(0));
        assertThat(e.kind()).isEqualTo(HgErrorKind.CORRUPT);
        assertThat(e.getMessage()).contains("too long");
        assertThat(f.content(1)).isEqualTo(b("body\n"));
        assertThat(f.metadata(1)).containsKey("k");
    }

    private static byte[] concat(byte[]... parts) {
        return TestRevlogWriter.concat(parts);
    }
}
