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

import static io.github.search5.hg4j.internal.revlog.TestRevlogWriter.Chunk.EMPTY;
import static io.github.search5.hg4j.internal.revlog.TestRevlogWriter.Chunk.RAW_ZERO;
import static io.github.search5.hg4j.internal.revlog.TestRevlogWriter.Chunk.UNCOMPRESSED_U;
import static io.github.search5.hg4j.internal.revlog.TestRevlogWriter.Chunk.ZLIB;
import static io.github.search5.hg4j.internal.revlog.TestRevlogWriter.Chunk.ZSTD;
import static io.github.search5.hg4j.internal.revlog.TestRevlogWriter.concat;
import static io.github.search5.hg4j.internal.revlog.TestRevlogWriter.delta;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.revlog.TestRevlogWriter.Chunk;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Checks the S01 section 4 rules (F-1, F-20 to F-31, F-37a, section 6) with hand-built revlogs. These are implementation tests with no expected answers. */
class RevlogFormatTest {
    private Path dir;
    private Path idx;
    private Path dat;

    @BeforeEach
    void setUp() throws IOException {
        dir = SafeFiles.newTempDir("revlog-");
        idx = dir.resolve("f.i");
        dat = dir.resolve("f.d");
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(dir);
    }

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private Revlog open(TestRevlogWriter w) throws IOException {
        w.write(idx, dat);
        return Revlog.open(idx, dat);
    }

    @Test
    void F1_파일이_없거나_길이_0_이면_개정_0개이다() throws Exception {
        assertThat(Revlog.open(idx, dat).count()).isZero();
        Files.write(idx, new byte[0]);
        Revlog r = Revlog.open(idx, dat);
        assertThat(r.count()).isZero();
        assertThat(r.find(new byte[20])).isEqualTo(-1);
        assertThrows(IndexOutOfBoundsException.class, () -> r.node(0));
        assertThrows(IndexOutOfBoundsException.class, () -> r.p1(0));
    }

    @Test
    void F22_F23_inline_와_분리형이_같은_글을_준다() throws Exception {
        for (boolean inline : new boolean[] {true, false}) {
            for (boolean gd : new boolean[] {true, false}) {
                TestRevlogWriter w = new TestRevlogWriter(inline, gd);
                w.addFull(b("first\n"), -1, -1, 0, ZLIB);
                w.addFull(b("second revision text second revision text second revision text\n"), 0, -1, 0, ZLIB);
                w.addFull(b(""), 1, -1, 0, EMPTY);
                Revlog r = open(w);
                assertThat(r.count()).as("inline=%s gd=%s", inline, gd).isEqualTo(3);
                assertThat(r.inline()).isEqualTo(inline);
                assertThat(r.generalDelta()).isEqualTo(gd);
                assertThat(r.rawText(0)).isEqualTo(b("first\n"));
                assertThat(r.rawText(1)).isEqualTo(b("second revision text second revision text second revision text\n"));
                assertThat(r.rawText(2)).isEmpty();
                assertThat(r.find(w.node(1))).isEqualTo(1);
            }
        }
    }

    @Test
    void F25_조각_종류는_한_revlog_안에_섞일_수_있다() throws Exception {
        TestRevlogWriter w = new TestRevlogWriter(false, true);
        byte[] text = b("hello hello hello hello hello hello hello hello hello hello hello\n");
        w.addFull(text, -1, -1, 0, ZLIB);
        w.addFull(text, 0, -1, 0, ZSTD);
        w.addFull(text, 1, -1, 0, UNCOMPRESSED_U);
        w.addFull(concat(new byte[] {0}, text), 2, -1, 0, RAW_ZERO);
        w.addFull(new byte[0], 3, -1, 0, EMPTY);
        Revlog r = open(w);
        assertThat(r.rawText(0)).isEqualTo(text);
        assertThat(r.rawText(1)).isEqualTo(text);
        assertThat(r.rawText(2)).isEqualTo(text);
        assertThat(r.rawText(3)).isEqualTo(concat(new byte[] {0}, text));
        assertThat(r.rawText(4)).isEmpty();
    }

    @Test
    void F25_zstd_프레임에_내용_길이가_없어도_읽는다() throws Exception {
        byte[] text = new byte[50000];
        Arrays.fill(text, (byte) 'z');
        com.github.luben.zstd.ZstdOutputStream unused = null;
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        try (com.github.luben.zstd.ZstdOutputStream zs = new com.github.luben.zstd.ZstdOutputStream(frame)) {
            zs.write(text); // a stream compressor does not record the content length in the header
        }
        TestRevlogWriter w = new TestRevlogWriter(true, true);
        w.add(text, -1, -1, 0, 0, frame.toByteArray());
        assertThat(open(w).rawText(0)).isEqualTo(text);
    }

    @Test
    void F25_모르는_첫_바이트는_오류이다() throws Exception {
        TestRevlogWriter w = new TestRevlogWriter(false, true);
        w.add(b("abc"), -1, -1, 0, 0, b("Zabc"));
        w.addFull(b("ok text"), -1, -1, 0, UNCOMPRESSED_U);
        Revlog r = open(w);
        assertThrows(IOException.class, () -> r.rawText(0));
        assertThat(r.rawText(1)).isEqualTo(b("ok text")); // the corruption of one revision does not block the others (F-31)
    }

    @Test
    void F26_F27_delta_연쇄를_적용한다_generaldelta_와_비_generaldelta() throws Exception {
        byte[] t0 = b("0123456789abcdefghij");
        byte[] t1 = b("0123XXXX89abcdefghij"); // [4,8) -> XXXX
        byte[] t2 = b("0123XXXX89abcdZZZZZZghij"); // [14,16) -> ZZZZZZ
        byte[] t3 = b("0123XXXX89abcdZZZZZZghij"); // an empty delta means the same text
        for (boolean gd : new boolean[] {true, false}) {
            TestRevlogWriter w = new TestRevlogWriter(true, gd);
            w.addFull(t0, -1, -1, 0, ZLIB);
            w.addDelta(t1, 0, -1, gd ? 0 : 0, TestRevlogWriter.chunk(delta(4, 8, b("XXXX")), ZLIB));
            w.addDelta(t2, 1, -1, gd ? 1 : 0, TestRevlogWriter.chunk(delta(14, 16, b("ZZZZZZ")), UNCOMPRESSED_U));
            w.addDelta(t3, 2, -1, gd ? 2 : 0, new byte[0]);
            Revlog r = open(w);
            assertThat(r.rawText(1)).as("gd=" + gd).isEqualTo(t1);
            assertThat(r.rawText(2)).isEqualTo(t2);
            assertThat(r.rawText(3)).isEqualTo(t3);
        }
    }

    @Test
    void F26_generaldelta_는_부모가_아닌_바탕을_가리킬_수_있다() throws Exception {
        byte[] t0 = b("aaaaabbbbbccccc");
        byte[] t1 = b("aaaaaBBBBBccccc");
        byte[] t2 = b("aaaaabbbbbCCCCC"); // base = 0 (not parent 1)
        TestRevlogWriter w = new TestRevlogWriter(false, true);
        w.addFull(t0, -1, -1, 0, ZLIB);
        w.addDelta(t1, 0, -1, 0, TestRevlogWriter.chunk(delta(5, 10, b("BBBBB")), ZLIB));
        w.addDelta(t2, 1, -1, 0, TestRevlogWriter.chunk(delta(10, 15, b("CCCCC")), ZLIB));
        Revlog r = open(w);
        assertThat(r.rawText(2)).isEqualTo(t2);
    }

    @Test
    void F27_여러_조각이_든_delta_와_긴_연쇄() throws Exception {
        TestRevlogWriter w = new TestRevlogWriter(true, true);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            sb.append("line ").append(i).append('\n');
        }
        byte[] text = b(sb.toString());
        w.addFull(text, -1, -1, 0, ZLIB);
        byte[] cur = text;
        // each revision inserts a line at the front and changes one place in the middle (chain length 60)
        for (int k = 1; k <= 60; k++) {
            byte[] ins = b("ins" + k + "\n");
            int replaceAt = ins.length + 20; // a position in the base text, not in the new text
            byte[] repl = b("R");
            byte[] d = concat(delta(0, 0, ins), delta(20, 21, repl));
            ByteArrayOutputStream next = new ByteArrayOutputStream();
            next.writeBytes(ins);
            next.write(cur, 0, 20);
            next.writeBytes(repl);
            next.write(cur, 21, cur.length - 21);
            cur = next.toByteArray();
            w.addDelta(cur, k - 1, -1, k - 1, TestRevlogWriter.chunk(d, ZLIB));
            assertThat(replaceAt).isPositive();
        }
        Revlog r = open(w);
        assertThat(r.rawText(60)).isEqualTo(cur);
    }

    @Test
    void F27_delta_형식_오류는_모두_IOException() throws Exception {
        byte[] t0 = b("0123456789");
        byte[][] bad = {
            delta(5, 4, b("x")), // start > end
            delta(0, 99, b("x")), // outside the base text
            concat(delta(4, 6, b("x")), delta(2, 3, b("y"))), // out of order
            concat(delta(2, 6, b("x")), delta(5, 7, b("y"))), // overlapping
            Arrays.copyOf(delta(0, 1, b("abc")), 13), // not enough data
            new byte[5], // truncated header
            ByteBuffer.allocate(12).putInt(0).putInt(0).putInt(-1).array(), // negative length
        };
        for (int i = 0; i < bad.length; i++) {
            TestRevlogWriter w = new TestRevlogWriter(true, true);
            w.addFull(t0, -1, -1, 0, ZLIB);
            // keep the full-length field honest (the delta itself is wrong even if the result would be right)
            w.addDelta(t0, 0, -1, 0, TestRevlogWriter.chunk(bad[i], UNCOMPRESSED_U));
            Revlog r = open(w);
            int n = i;
            assertThrows(IOException.class, () -> r.rawText(1), "사례 " + n);
            assertThat(r.rawText(0)).isEqualTo(t0);
        }
    }

    @Test
    void F27_적용_결과_길이가_색인의_전체_길이와_다르면_오류() throws Exception {
        byte[] t0 = b("0123456789");
        TestRevlogWriter w = new TestRevlogWriter(true, true);
        w.addFull(t0, -1, -1, 0, ZLIB);
        // the real result is 11 bytes but the index says 10 (the full length is recorded as the text length, so record the text one byte short)
        w.addDelta(b("0123X56789"), 0, -1, 0, TestRevlogWriter.chunk(delta(4, 5, b("XY")), ZLIB));
        assertThrows(IOException.class, () -> open(w).rawText(1));
    }

    @Test
    void F28_node_는_작은_부모를_먼저_해시한다_부모_순서는_해시에_영향이_없다() throws Exception {
        byte[] a = new byte[20];
        byte[] c = new byte[20];
        Arrays.fill(a, (byte) 1);
        Arrays.fill(c, (byte) 2);
        assertThat(NodeHash.of(a, c, b("t"))).isEqualTo(NodeHash.of(c, a, b("t")));
        // a revision whose p1/p2 in the index are swapped also passes verification
        TestRevlogWriter w = new TestRevlogWriter(true, true);
        w.addFull(b("p"), -1, -1, 0, ZLIB);
        w.addFull(b("q"), -1, -1, 0, ZLIB);
        w.addFull(b("merge"), 1, 0, 0, ZLIB);
        Revlog r = open(w);
        assertThat(r.p1(2)).isEqualTo(1);
        assertThat(r.p2(2)).isEqualTo(0);
        assertThat(r.rawText(2)).isEqualTo(b("merge"));
    }

    @Test
    void F30_node_가_다르면_오류이고_다른_개정은_읽힌다() throws Exception {
        TestRevlogWriter w = new TestRevlogWriter(true, true);
        w.addFull(b("good"), -1, -1, 0, ZLIB);
        w.addFull(b("bad"), 0, -1, 0, ZLIB);
        w.corruptNode(1);
        Revlog r = open(w);
        RepoFormatException e = assertThrows(RepoFormatException.class, () -> r.rawText(1));
        assertThat(e.kind()).isEqualTo(HgErrorKind.CORRUPT);
        assertThat(e.getMessage()).startsWith("integrity check failed on f.i:1");
        assertThat(e.getMessage()).doesNotContain(dir.toString());
        assertThat(r.rawText(0)).isEqualTo(b("good"));
    }

    @Test
    void F31_색인_항목_잘림과_데이터_부족() throws Exception {
        TestRevlogWriter w = new TestRevlogWriter(false, true);
        w.addFull(b("a long enough text a long enough text"), -1, -1, 0, UNCOMPRESSED_U);
        w.addFull(b("second second second second second"), 0, -1, 0, UNCOMPRESSED_U);
        w.write(idx, dat);
        byte[] i = Files.readAllBytes(idx);
        Files.write(idx, Arrays.copyOf(i, i.length - 10));
        assertThrows(IOException.class, () -> Revlog.open(idx, dat));
        Files.write(idx, Arrays.copyOf(i, 3));
        assertThrows(IOException.class, () -> Revlog.open(idx, dat));
        // .d is short: only the later revisions fail to read
        Files.write(idx, i);
        byte[] d = Files.readAllBytes(dat);
        Files.write(dat, Arrays.copyOf(d, d.length - 5));
        Revlog r = Revlog.open(idx, dat);
        assertThat(r.rawText(0)).isNotEmpty();
        assertThrows(IOException.class, () -> r.rawText(1));
        // .d is missing
        Files.delete(dat);
        Revlog r2 = Revlog.open(idx, dat);
        assertThrows(IOException.class, () -> r2.rawText(0));
    }

    @Test
    void F31_부모_base_길이_범위_오류는_그_개정만_막는다() throws Exception {
        TestRevlogWriter w = new TestRevlogWriter(false, true);
        w.addFull(b("ok0"), -1, -1, 0, UNCOMPRESSED_U);
        w.add(b("badparent"), 7, -1, 0, 1, TestRevlogWriter.chunk(b("badparent"), UNCOMPRESSED_U)); // p1 = 7 (out of range)
        w.add(b("badp2"), 0, 2, 0, 2, TestRevlogWriter.chunk(b("badp2"), UNCOMPRESSED_U)); // p2 = itself
        w.add(b("basefar"), 0, -1, 0, 9, TestRevlogWriter.chunk(b("basefar"), UNCOMPRESSED_U)); // base out of range
        w.add(b("base-neg"), 0, -1, 0, -2, TestRevlogWriter.chunk(b("base-neg"), UNCOMPRESSED_U));
        w.addFull(b("ok5"), 0, -1, 0, UNCOMPRESSED_U);
        Revlog r = open(w);
        for (int bad = 1; bad <= 4; bad++) {
            int n = bad;
            assertThrows(IOException.class, () -> r.rawText(n), "개정 " + n);
        }
        assertThat(r.rawText(0)).isEqualTo(b("ok0"));
        assertThat(r.rawText(5)).isEqualTo(b("ok5"));
    }

    @Test
    void F31_음수_길이는_오류이고_선언_길이로_메모리를_잡지_않는다() throws Exception {
        TestRevlogWriter w = new TestRevlogWriter(false, true);
        w.addFull(b("x"), -1, -1, 0, UNCOMPRESSED_U);
        w.write(idx, dat);
        byte[] i = Files.readAllBytes(idx);
        // entry 0: set the full length field (offset 12) to 2^31-1 (a large declaration, but the actual data is small)
        ByteBuffer.wrap(i).putInt(12, Integer.MAX_VALUE);
        Files.write(idx, i);
        Revlog r = Revlog.open(idx, dat);
        assertThrows(IOException.class, () -> r.rawText(0));
        // make the stored length negative
        ByteBuffer.wrap(i).putInt(12, 1).putInt(8, -5);
        Files.write(idx, i);
        Revlog r2 = Revlog.open(idx, dat);
        assertThrows(IOException.class, () -> r2.rawText(0));
    }

    @Test
    void F20_헤더_판과_표시_검사() throws Exception {
        TestRevlogWriter w = new TestRevlogWriter(true, true);
        w.addFull(b("x"), -1, -1, 0, ZLIB);
        w.write(idx, dat);
        byte[] good = Files.readAllBytes(idx);
        // versions 2, 3 and 57005 are rejected
        for (int version : new int[] {2, 3}) {
            byte[] c = good.clone();
            ByteBuffer.wrap(c).putInt(0, (3 << 16) | version);
            Files.write(idx, c);
            RepoFormatException e = assertThrows(RepoFormatException.class, () -> Revlog.open(idx, dat));
            assertThat(e.getMessage()).startsWith("unknown version (" + version + ") in revlog f.i");
        }
        // an unknown flag on version 1 (such as 0x10) is rejected; 0x0004 and 0x0008 are allowed (F-20)
        byte[] c = good.clone();
        ByteBuffer.wrap(c).putInt(0, (0x13 << 16) | 1);
        Files.write(idx, c);
        RepoFormatException e = assertThrows(RepoFormatException.class, () -> Revlog.open(idx, dat));
        assertThat(e.getMessage()).startsWith("unknown flags (0x13) in version 1 revlog");
        for (int ok : new int[] {0x04, 0x08, 0x0f, 0x0b}) {
            byte[] g = good.clone();
            ByteBuffer.wrap(g).putInt(0, ((ok | 3) << 16) | 1);
            Files.write(idx, g);
            assertThat(Revlog.open(idx, dat).rawText(0)).isEqualTo(b("x"));
        }
        // flags on version 0 (all-zero header) are rejected
        byte[] z = good.clone();
        ByteBuffer.wrap(z).putInt(0, 1 << 16);
        Files.write(idx, z);
        RepoFormatException e0 = assertThrows(RepoFormatException.class, () -> Revlog.open(idx, dat));
        assertThat(e0.getMessage()).startsWith("unknown flags (0x01) in version 0 revlog");
        // version 57005 without flags is an unknown version ("unknown flags" is reported only when flags are present, F-20)
        byte[] deadPlain = good.clone();
        ByteBuffer.wrap(deadPlain).putInt(0, 0xdead);
        Files.write(idx, deadPlain);
        RepoFormatException ep = assertThrows(RepoFormatException.class, () -> Revlog.open(idx, dat));
        assertThat(ep.getMessage()).startsWith("unknown version (57005) in revlog f.i");
        // version 57005 with flags
        byte[] dead = good.clone();
        ByteBuffer.wrap(dead).putInt(0, (3 << 16) | 0xdead);
        Files.write(idx, dead);
        RepoFormatException ed = assertThrows(RepoFormatException.class, () -> Revlog.open(idx, dat));
        assertThat(ed.getMessage()).startsWith("unknown flags (0x03) in version 57005 revlog");
    }

    @Test
    void F24_개정_표시_비트() throws Exception {
        byte[] text = b("flag text");
        for (int bit : new int[] {0x0040, 0x0080, 0x0100, 0x0200, 0x0400, 0x0800, 0x1000}) {
            TestRevlogWriter w = new TestRevlogWriter(true, true);
            w.addFull(text, -1, -1, bit, ZLIB);
            Revlog r = open(w);
            assertThat(r.flags(0)).isEqualTo(bit);
            assertThat(r.rawText(0)).as("무시하는 비트 0x%x", bit).isEqualTo(text);
        }
        for (int bit : new int[] {0x0001, 0x0002, 0x0004, 0x0008, 0x0010, 0x0020, 0x4000}) {
            TestRevlogWriter w = new TestRevlogWriter(true, true);
            w.addFull(text, -1, -1, bit, ZLIB);
            w.addFull(text, -1, -1, 0, ZLIB);
            Revlog r = open(w);
            RepoFormatException e = assertThrows(RepoFormatException.class, () -> r.rawText(0));
            assertThat(e.getMessage()).isEqualTo(bit == 0x4000 ? "missing processor for flag '0x4000'"
                    : "incompatible revision flag '0x" + Integer.toHexString(bit) + "'");
            assertThat(r.rawText(1)).isEqualTo(text);
        }
    }

    @Test
    void F29_F37_검열_개정은_node_검사_없이_저장_글을_주고_내용_읽기는_오류이다() throws Exception {
        byte[] tomb = b("\1\ncensored: because\n\1\n");
        TestRevlogWriter w = new TestRevlogWriter(true, true);
        w.addFull(b("normal"), -1, -1, 0, ZLIB);
        int c = w.addFull(tomb, 0, -1, Revlog.FLAG_CENSORED, ZLIB);
        w.corruptNode(c); // the node of a censored revision belongs to the original text that was erased
        Revlog r = open(w);
        assertThat(r.rawText(1)).isEqualTo(tomb);
        RepoFormatException e = assertThrows(RepoFormatException.class, () -> Filelog.of(r, false).content(1));
        assertThat(e.kind()).isEqualTo(HgErrorKind.CENSORED);
        assertThat(e.getMessage()).startsWith("censored node: ").hasSize("censored node: ".length() + 12);
        // F-37a censor.policy=ignore: empty content; the stored text and node are unchanged
        assertThat(Filelog.of(r, true).content(1)).isEmpty();
        assertThat(Filelog.of(r, true).metadata(1)).isEmpty();
        assertThat(r.rawText(1)).isEqualTo(tomb);
    }

    @Test
    void F29_F38_LFS_개정은_포인터_글이고_node_검사를_하지_않고_copy_정보를_답한다() throws Exception {
        byte[] pointer = b("version https://git-lfs.github.com/spec/v1\noid sha256:" + "ab".repeat(32) + "\nsize 12\n"
                + "x-hg-copy a/b.txt\nx-hg-copyrev " + "1".repeat(40) + "\n");
        TestRevlogWriter w = new TestRevlogWriter(true, true);
        int l = w.addFull(pointer, -1, -1, Revlog.FLAG_EXTSTORED, ZLIB);
        w.corruptNode(l);
        Revlog r = open(w);
        Filelog f = Filelog.of(r, false);
        assertThat(f.content(0)).isEqualTo(pointer);
        assertThat(f.metadata(0)).containsEntry("copy", "a/b.txt").containsEntry("copyrev", "1".repeat(40));
    }

    @Test
    void F35_filelog_머리를_떼고_메타데이터를_준다() throws Exception {
        byte[] stored = concat(b("\1\ncopy: x/y\ncopyrev: " + "2".repeat(40) + "\n\1\n"), b("body\n"));
        byte[] escaped = concat(b("\1\n\1\n"), b("\1\nreal start\n"));
        byte[] plain = b("plain\n");
        TestRevlogWriter w = new TestRevlogWriter(true, true);
        w.addFull(stored, -1, -1, 0, ZLIB);
        w.addFull(escaped, -1, -1, 0, ZLIB);
        w.addFull(plain, -1, -1, 0, ZLIB);
        w.addFull(b("\1\nnever ends"), -1, -1, 0, ZLIB); // the header is never closed: corruption
        Revlog r = open(w);
        Filelog f = Filelog.of(r, false);
        assertThat(f.content(0)).isEqualTo(b("body\n"));
        assertThat(f.metadata(0)).containsEntry("copy", "x/y").containsEntry("copyrev", "2".repeat(40)).hasSize(2);
        assertThat(f.content(1)).isEqualTo(b("\1\nreal start\n"));
        assertThat(f.metadata(1)).isEmpty();
        assertThat(f.content(2)).isEqualTo(plain);
        assertThat(f.metadata(2)).isEmpty();
        assertThrows(IOException.class, () -> f.content(3));
        assertThrows(IOException.class, () -> f.metadata(3));
        // streamed reads give the same result
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThat(f.content(0, out)).isEqualTo(5);
        assertThat(out.toByteArray()).isEqualTo(b("body\n"));
    }

    @Test
    void 스트림으로_읽은_글은_배열과_같고_node_가_틀리면_다_쓴_뒤_오류이다() throws Exception {
        byte[] t0 = b("0123456789abcdefghij");
        byte[] t1 = b("01234567ZZZZghij");
        TestRevlogWriter w = new TestRevlogWriter(false, true);
        w.addFull(t0, -1, -1, 0, ZLIB);
        w.addDelta(t1, 0, -1, 0, TestRevlogWriter.chunk(delta(8, 16, b("ZZZZ")), ZLIB));
        Revlog r = open(w);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThat(r.rawText(1, out)).isEqualTo(t1.length);
        assertThat(out.toByteArray()).isEqualTo(t1);
        w.corruptNode(1);
        Revlog bad = open(w);
        assertThrows(IOException.class, () -> bad.rawText(1, new ByteArrayOutputStream()));
    }

    @Test
    void 요구_9절_16진수_접두어에_맞는_개정들과_저장된_delta() throws Exception {
        TestRevlogWriter w = new TestRevlogWriter(false, true);
        byte[] t0 = b("0123456789abcdefghij");
        w.addFull(t0, -1, -1, 0, ZLIB);
        w.addDelta(b("0123XXXX89abcdefghij"), 0, -1, 0, TestRevlogWriter.chunk(delta(4, 8, b("XXXX")), ZLIB));
        for (int i = 2; i < 40; i++) {
            w.addFull(b("full " + i), -1, -1, 0, ZLIB);
        }
        Revlog r = open(w);
        for (int rev = 0; rev < r.count(); rev++) {
            String hex = java.util.HexFormat.of().formatHex(r.node(rev));
            for (int len : new int[] {1, 2, 4, 8, 12, 40}) {
                int[] found = r.findByPrefix(hex.substring(0, len));
                assertThat(found).contains(rev);
                if (len >= 12) {
                    assertThat(found).containsExactly(rev);
                }
            }
        }
        // a one-character prefix matches several of the 40 revisions (distinguish 0, 1 and many by length)
        int many = 0;
        for (char c : "0123456789abcdef".toCharArray()) {
            many = Math.max(many, r.findByPrefix(String.valueOf(c)).length);
        }
        assertThat(many).isGreaterThan(1);
        assertThat(r.findByPrefix("")).hasSize(r.count());
        assertThat(r.findByPrefix("zz")).isEmpty();
        assertThat(r.findByPrefix("0".repeat(41))).isEmpty();
        // stored delta: revision 1 is a delta against revision 0, revision 0 is a full text
        assertThat(r.deltaParent(1)).isEqualTo(0);
        assertThat(r.storedDelta(1)).isEqualTo(delta(4, 8, b("XXXX")));
        assertThat(r.deltaParent(0)).isEqualTo(-1);
        assertThat(r.storedDelta(0)).isNull();
    }
}
