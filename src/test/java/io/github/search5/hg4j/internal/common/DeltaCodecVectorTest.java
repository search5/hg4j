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
package io.github.search5.hg4j.internal.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import vectors.Hex;
import vectors.Json;

/** S16 section 5: the 16 {@code delta_format} reference cases, the 16 reference delta pairs, and further tests derived from spec rules D-1 to D-5. */
class DeltaCodecVectorTest {
    @Test
    void 정답_delta_format_유효한_입력은_같은_결과_틀린_입력은_IOException() throws Exception {
        Map<String, Object> f = S16Expected.map("delta_format");
        byte[] base = Hex.decode(Json.str(f.get("base")));
        List<String> wrong = new ArrayList<>();
        int valid = 0;
        for (Object o : Json.list(f.get("valid"))) {
            Map<String, Object> c = Json.map(o);
            valid++;
            byte[] got = DeltaCodec.apply(base, Hex.decode(Json.str(c.get("delta"))));
            if (!Hex.encode(got).equals(Json.str(c.get("text")))) {
                wrong.add("유효 " + c.get("id"));
            }
        }
        int invalid = 0;
        for (Object o : Json.list(f.get("invalid"))) {
            Map<String, Object> c = Json.map(o);
            invalid++;
            try {
                DeltaCodec.apply(base, Hex.decode(Json.str(c.get("delta"))));
                wrong.add("틀린 입력을 받음 " + c.get("id"));
            } catch (IOException expected) {
                // expected failure
            }
        }
        assertThat(valid).isEqualTo(6);
        assertThat(invalid).isEqualTo(10);
        assertThat(wrong).isEmpty();
    }

    @Test
    void 정답_delta_16쌍_hg_가_만든_delta_를_적용하면_새_글이다() throws Exception {
        int n = 0;
        for (Object o : S16Expected.list("delta")) {
            Map<String, Object> c = Json.map(o);
            if (c.get("hg_delta") == null) {
                continue;
            }
            n++;
            byte[] got = DeltaCodec.apply(Hex.decode(Json.str(c.get("base"))), Hex.decode(Json.str(c.get("hg_delta"))));
            assertThat(Hex.encode(got)).as(Json.str(c.get("id"))).isEqualTo(Json.str(c.get("text")));
        }
        assertThat(n).isEqualTo(14);
    }

    @Test
    void 만든_delta_는_바탕에_적용하면_새_글이고_크기는_hg_의_125퍼센트_더하기_64_이하다() throws Exception {
        List<String> wrong = new ArrayList<>();
        int total = 0;
        for (Object o : S16Expected.list("delta")) {
            Map<String, Object> c = Json.map(o);
            byte[] base = Hex.decode(Json.str(c.get("base")));
            byte[] text = Hex.decode(Json.str(c.get("text")));
            for (boolean line : new boolean[] {true, false}) {
                total++;
                byte[] d = DeltaCodec.make(base, text, line);
                if (!java.util.Arrays.equals(DeltaCodec.apply(base, d), text)) {
                    wrong.add(c.get("id") + " 적용 결과가 다름 line=" + line);
                    continue;
                }
                if (c.get("hg_delta") != null) {
                    long limit = (long) (Json.str(c.get("hg_delta")).length() / 2 * 1.25) + 64;
                    if (d.length > limit) {
                        wrong.add(c.get("id") + " line=" + line + " 크기 " + d.length + " > " + limit);
                    }
                }
            }
        }
        assertThat(total).isEqualTo(32);
        assertThat(wrong).isEmpty();
    }

    @Test
    void 열_줄에_한_줄씩_흩어진_수정의_delta_는_바뀐_줄에_비례한다() throws Exception {
        // Text made of many consecutive common stretches of equal length: if only the first of the longest stretches is picked, the
        // work limit is used up and the whole text ends up replaced (at 50,000 lines the delta was 1.9 MB, versus 308,889 bytes from hg)
        for (int lines : new int[] {10_000, 50_000}) {
            StringBuilder a = new StringBuilder();
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < lines; i++) {
                a.append("line ").append(i).append(" abcdefghijklmnopqrstuvwxyz\n");
                b.append("line ").append(i).append(i % 10 == 0 ? " edited in 1" : "").append(" abcdefghijklmnopqrstuvwxyz\n");
            }
            byte[] base = a.toString().getBytes();
            byte[] text = b.toString().getBytes();
            byte[] d = DeltaCodec.make(base, text, false);
            assertThat(DeltaCodec.apply(base, d)).isEqualTo(text);
            // The delta hg produces for the same input is about 6.2 bytes per line, and ours must stay within 125 percent of that
            assertThat(d.length).as("%d줄", lines).isLessThan((int) (lines * 6.2 * 1.25));
        }
    }

    @Test
    void 줄_모드의_delta_는_바탕의_줄_경계에서만_자른다() throws Exception {
        for (Object o : S16Expected.list("delta")) {
            Map<String, Object> c = Json.map(o);
            byte[] base = Hex.decode(Json.str(c.get("base")));
            byte[] text = Hex.decode(Json.str(c.get("text")));
            byte[] d = DeltaCodec.make(base, text, true);
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(d);
            while (bb.remaining() > 0) {
                int start = bb.getInt();
                int end = bb.getInt();
                int len = bb.getInt();
                bb.position(bb.position() + len);
                for (int p : new int[] {start, end}) {
                    assertThat(p == 0 || p == base.length || base[p - 1] == '\n')
                        .as("%s 의 경계 %d", c.get("id"), p).isTrue();
                }
            }
        }
    }

    @Test
    void 줄바꿈이_없는_이진_파일의_작은_수정은_작은_delta_다() throws Exception {
        Random r = new Random(7);
        byte[] base = new byte[200_000];
        r.nextBytes(base);
        for (int i = 0; i < base.length; i++) {
            if (base[i] == '\n') {
                base[i] = 'x';
            }
        }
        byte[] text = base.clone();
        text[100_000] ^= 1;
        text[150_000] ^= 1;
        byte[] d = DeltaCodec.make(base, text, false);
        assertThat(DeltaCodec.apply(base, d)).isEqualTo(text);
        assertThat(d.length).isLessThan(2_000);
    }

    @Test
    void 같은_줄이_아주_많거나_뒤섞인_글에서도_시간이_제곱으로_늘지_않는다() throws Exception {
        StringBuilder a = new StringBuilder();
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 150_000; i++) {
            a.append("same line\n");
            b.append(i % 1000 == 0 ? "other\n" : "same line\n");
        }
        long t0 = System.nanoTime();
        byte[] base = a.toString().getBytes();
        byte[] text = b.toString().getBytes();
        byte[] d = DeltaCodec.make(base, text, true);
        assertThat(DeltaCodec.apply(base, d)).isEqualTo(text);
        // shuffled text
        Random r = new Random(3);
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < 100_000; i++) {
            lines.add("line " + i + "\n");
        }
        StringBuilder s1 = new StringBuilder();
        lines.forEach(s1::append);
        java.util.Collections.shuffle(lines, r);
        StringBuilder s2 = new StringBuilder();
        lines.forEach(s2::append);
        byte[] d2 = DeltaCodec.make(s1.toString().getBytes(), s2.toString().getBytes(), true);
        assertThat(DeltaCodec.apply(s1.toString().getBytes(), d2)).isEqualTo(s2.toString().getBytes());
        assertThat((System.nanoTime() - t0) / 1_000_000_000.0).as("초").isLessThan(20.0);
    }

    @Test
    void 두_delta_를_합친_것은_차례로_적용한_것과_같다() throws Exception {
        Random r = new Random(11);
        for (int round = 0; round < 200; round++) {
            byte[] base = randomText(r, 1 + r.nextInt(300));
            byte[] mid = mutate(r, base);
            byte[] fin = mutate(r, mid);
            byte[] d1 = DeltaCodec.make(base, mid, false);
            byte[] d2 = DeltaCodec.make(mid, fin, false);
            byte[] both = DeltaCodec.compose(d1, d2);
            assertThat(DeltaCodec.apply(base, both)).as("round %d", round).isEqualTo(fin);
        }
    }

    @Test
    void 흐름_적용은_선언한_길이만큼_미리_할당하지_않는다() {
        byte[] base = new byte[10];
        // declares a length of about 2 GB but carries no data
        byte[] d = Hex.decode("00000000" + "00000000" + "7fffffff");
        assertThatThrownBy(() -> DeltaCodec.apply(base, d)).isInstanceOf(IOException.class);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThatThrownBy(() -> DeltaCodec.apply(new MemBase(base), new ByteArrayInputStream(d), out))
            .isInstanceOf(IOException.class);
    }

    static byte[] randomText(Random r, int n) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) {
            b[i] = (byte) ("abc\n".charAt(r.nextInt(4)));
        }
        return b;
    }

    static byte[] mutate(Random r, byte[] in) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int pos = 0;
        while (pos < in.length) {
            int n = Math.min(in.length - pos, 1 + r.nextInt(40));
            int k = r.nextInt(4);
            if (k == 0) {
                pos += n; // delete
            } else if (k == 1) {
                o.writeBytes(randomText(r, 1 + r.nextInt(30))); // insert, then copy
                o.write(in, pos, n);
                pos += n;
            } else {
                o.write(in, pos, n);
                pos += n;
            }
        }
        return o.toByteArray();
    }

    /** In-memory delta base. */
    static final class MemBase implements DeltaCodec.BaseSource {
        private final byte[] data;

        MemBase(byte[] data) {
            this.data = data;
        }

        @Override
        public long length() {
            return data.length;
        }

        @Override
        public void readFully(long position, byte[] dst, int off, int len) {
            System.arraycopy(data, (int) position, dst, off, len);
        }
    }
}
