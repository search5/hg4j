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

import io.github.search5.hg4j.internal.common.DeltaCodec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** A manifest delta must start and end on line boundaries (S01 F-41): randomly checks the result of aligning a byte-level delta to lines. */
class LineAlignTest {
    private static String line(Random r, int maxLen) {
        StringBuilder sb = new StringBuilder();
        int len = 1 + r.nextInt(maxLen);
        for (int i = 0; i < len; i++) {
            sb.append((char) ('a' + r.nextInt(26)));
        }
        return sb + "\0" + "%x".formatted(r.nextInt(maxLen > 5 ? 1 << 30 : 16)) + "\n";
    }

    private static byte[] streamDelta(byte[] a, byte[] b) throws Exception {
        StreamDelta sd = new StreamDelta(new ByteArrayInputStream(b));
        sd.write(a);
        return sd.finish();
    }

    private static String dump(byte[] d) {
        StringBuilder sb = new StringBuilder();
        ByteBuffer x = ByteBuffer.wrap(d);
        while (x.remaining() > 0) {
            int f = x.getInt();
            int t = x.getInt();
            int l = x.getInt();
            byte[] data = new byte[l];
            x.get(data);
            sb.append("[").append(f).append(",").append(t).append(")<-").append(new String(data, StandardCharsets.ISO_8859_1).replace("\0", "@").replace("\n", "|")).append(" ");
        }
        return sb.toString();
    }

    private static void check(byte[] a, byte[] b, byte[] delta) throws Exception {
        ChunkDelta.Basis basis = sink -> sink.write(a);
        byte[] aligned = LineAlign.align(basis, a.length, delta);
        assertThat(aligned).isNotNull();
        if (!java.util.Arrays.equals(DeltaCodec.apply(a, aligned), b)) {
            throw new AssertionError("a=" + new String(a, StandardCharsets.ISO_8859_1).replace("\0", "@").replace("\n", "|") + "\nb=" + new String(b, StandardCharsets.ISO_8859_1).replace("\0", "@").replace("\n", "|")
                    + "\norig=" + dump(delta) + "\naligned=" + dump(aligned) + "\napplied=" + new String(DeltaCodec.apply(a, aligned), StandardCharsets.ISO_8859_1).replace("\0", "@").replace("\n", "|"));
        }
        ByteBuffer bb = ByteBuffer.wrap(aligned);
        long prevEnd = -1;
        while (bb.remaining() > 0) {
            long from = bb.getInt() & 0xffffffffL;
            long to = bb.getInt() & 0xffffffffL;
            int len = bb.getInt();
            assertThat(from == 0 || a[(int) from - 1] == '\n').as("from " + from).isTrue();
            assertThat(to == a.length || a[(int) to - 1] == '\n').as("to " + to).isTrue();
            assertThat(from).isGreaterThan(prevEnd == -1 ? -1 : prevEnd - 1);
            if (len > 0) {
                assertThat(bb.get(bb.position() + len - 1)).as("data end").isEqualTo((byte) '\n');
            }
            bb.position(bb.position() + len);
            prevEnd = to;
        }
    }

    @Test
    void 무작위_manifest_변경의_바이트_delta_를_줄_경계에_맞춘다() throws Exception {
        randomRounds(3, 6, 2000);
        randomRounds(30, 120, 300);
    }

    private static void randomRounds(int maxLen, int maxLines, int rounds) throws Exception {
        Random r = new Random(77 + maxLen);
        for (int round = 0; round < rounds; round++) {
            List<String> ls = new ArrayList<>();
            int n = 1 + r.nextInt(maxLines);
            for (int i = 0; i < n; i++) {
                ls.add(line(r, maxLen));
            }
            String a = String.join("", ls);
            List<String> nl = new ArrayList<>(ls);
            int edits = 1 + r.nextInt(8);
            for (int e = 0; e < edits && !nl.isEmpty(); e++) {
                int at = r.nextInt(nl.size());
                switch (r.nextInt(4)) {
                    case 0 -> nl.remove(at);
                    case 1 -> nl.add(at, line(r, maxLen));
                    case 2 -> {
                        // Change only a few characters inside a line: the byte delta starts and ends in the middle of the line
                        String s = nl.get(at);
                        int p = r.nextInt(s.length() - 1);
                        nl.set(at, s.substring(0, p) + (char) ('A' + r.nextInt(20)) + s.substring(p + 1));
                    }
                    default -> nl.set(at, line(r, maxLen));
                }
            }
            String b = String.join("", nl);
            byte[] ab = a.getBytes(StandardCharsets.ISO_8859_1);
            byte[] bbytes = b.getBytes(StandardCharsets.ISO_8859_1);
            check(ab, bbytes, streamDelta(ab, bbytes));
        }
    }

    @Test
    void 끝에_줄을_덧붙이고_처음_줄을_지우는_경우() throws Exception {
        byte[] a = "a\u0000111\nb\u0000222\nc\u0000333\n".getBytes(StandardCharsets.ISO_8859_1);
        byte[] b = "b\u0000222\nc\u0000333\nd\u0000444\n".getBytes(StandardCharsets.ISO_8859_1);
        check(a, b, streamDelta(a, b));
    }

    @Test
    void 줄이_너무_길면_맞추지_못하고_null() throws Exception {
        byte[] a = new byte[3 * LineAlign.LINE_MAX];
        java.util.Arrays.fill(a, (byte) 'x');
        byte[] b = a.clone();
        b[a.length / 2] = 'y';
        byte[] delta = streamDelta(a, b);
        assertThat(LineAlign.align(sink -> sink.write(a), a.length, delta)).isNull();
        ByteArrayOutputStream unused = new ByteArrayOutputStream();
        assertThat(unused.size()).isZero();
    }
}
