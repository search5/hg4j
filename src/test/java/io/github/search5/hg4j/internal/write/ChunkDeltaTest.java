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

import io.github.search5.hg4j.internal.common.DeltaCodec;
import java.io.ByteArrayInputStream;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** S16 D-4, S01 Q-5: a delta made by aligning a large text with shifted positions on content chunks applies to give the new text, and is small. */
class ChunkDeltaTest {
    private static byte[] random(Random r, int n) {
        byte[] b = new byte[n];
        r.nextBytes(b);
        return b;
    }

    private static byte[] delta(byte[] base, byte[] text) throws Exception {
        return ChunkDelta.make(sink -> sink.write(base), base.length, () -> new ByteArrayInputStream(text));
    }

    private static byte[] insert(byte[] t, int at, byte[] x) {
        byte[] r = new byte[t.length + x.length];
        System.arraycopy(t, 0, r, 0, at);
        System.arraycopy(x, 0, r, at, x.length);
        System.arraycopy(t, at, r, at + x.length, t.length - at);
        return r;
    }

    private static byte[] cut(byte[] t, int at, int len) {
        byte[] r = new byte[t.length - len];
        System.arraycopy(t, 0, r, 0, at);
        System.arraycopy(t, at + len, r, at, t.length - at - len);
        return r;
    }

    private static void roundTrip(byte[] base, byte[] text) throws Exception {
        assertThat(DeltaCodec.apply(base, delta(base, text))).isEqualTo(text);
    }

    @Test
    void 가운데에_끼운_글은_끼운_바이트_정도의_delta() throws Exception {
        Random r = new Random(1);
        byte[] base = random(r, 4 << 20);
        byte[] ins = random(r, 100);
        byte[] text = insert(base, 2_000_001, ins);
        byte[] d = delta(base, text);
        assertThat(DeltaCodec.apply(base, d)).isEqualTo(text);
        assertThat(d.length).as("100바이트를 끼운 4 MiB 글의 delta").isLessThan(300);
    }

    @Test
    void 가운데를_지운_글과_맨_앞과_맨_뒤에_끼운_글() throws Exception {
        Random r = new Random(2);
        byte[] base = random(r, 3 << 20);
        byte[] cutText = cut(base, 1_500_000, 5000);
        assertThat(delta(base, cutText).length).isLessThan(100);
        roundTrip(base, cutText);
        byte[] ins = random(r, 7000);
        for (int at : new int[] {0, base.length}) {
            byte[] text = insert(base, at, ins);
            assertThat(delta(base, text).length).isLessThan(7100);
            roundTrip(base, text);
        }
    }

    @Test
    void 여러_군데를_고친_글_무작위_30번() throws Exception {
        Random r = new Random(3);
        for (int n = 0; n < 30; n++) {
            byte[] base = random(r, 200_000 + r.nextInt(2_000_000));
            byte[] text = base;
            for (int e = r.nextInt(6); e >= 0; e--) {
                int at = r.nextInt(text.length);
                switch (r.nextInt(3)) {
                    case 0 -> text = insert(text, at, random(r, 1 + r.nextInt(30_000)));
                    case 1 -> text = cut(text, at, Math.min(text.length - at, 1 + r.nextInt(30_000)));
                    default -> {
                        text = text.clone();
                        for (int k = 0; k < 40 && at + k < text.length; k++) {
                            text[at + k] ^= 0x55;
                        }
                    }
                }
            }
            roundTrip(base, text);
        }
    }

    @Test
    void 되풀이되는_내용과_작은_글과_빈_글() throws Exception {
        byte[] zeros = new byte[1 << 20];
        byte[] more = new byte[(1 << 20) + 5000];
        roundTrip(zeros, more);
        assertThat(delta(zeros, more).length).isLessThan(5100);
        Random r = new Random(4);
        byte[] period = random(r, 5000);
        byte[] rep = new byte[3_000_000];
        for (int i = 0; i < rep.length; i++) {
            rep[i] = period[i % period.length];
        }
        roundTrip(rep, insert(rep, 1_000_000, random(r, 77)));
        roundTrip(new byte[0], random(r, 10_000));
        roundTrip(random(r, 10_000), new byte[0]);
        roundTrip(random(r, 100), random(r, 100));
        roundTrip(new byte[0], new byte[0]);
        byte[] same = random(r, 500_000);
        assertThat(delta(same, same.clone())).isEmpty();
    }

    @Test
    void 완전히_다른_큰_글은_상한을_넘으면_포기한다() {
        byte[] base = new byte[64 << 20];
        byte[] text = new byte[64 << 20];
        new Random(5).nextBytes(text);
        assertThatThrownBy(() -> delta(base, text)).isInstanceOf(StreamDelta.TooLarge.class);
    }

    @Test
    void 순서가_바뀐_토막은_맞추지_않아도_결과는_옳다() throws Exception {
        Random r = new Random(6);
        byte[] a = random(r, 1 << 20);
        byte[] b = random(r, 1 << 20);
        byte[] base = new byte[a.length + b.length];
        System.arraycopy(a, 0, base, 0, a.length);
        System.arraycopy(b, 0, base, a.length, b.length);
        byte[] text = new byte[base.length];
        System.arraycopy(b, 0, text, 0, b.length);
        System.arraycopy(a, 0, text, b.length, a.length);
        roundTrip(base, text);
        assertThat(Arrays.equals(base, text)).isFalse();
    }
}
