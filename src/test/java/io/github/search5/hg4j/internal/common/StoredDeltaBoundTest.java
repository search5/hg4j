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
import java.io.InputStream;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

/** Decompression bound for stored deltas (S16 Z-4): the longest delta the format allows is accepted, and one whose length does not match is not inflated further. */
class StoredDeltaBoundTest {
    private static void fragment(ByteArrayOutputStream o, int start, int end, byte[] data) {
        o.writeBytes(ByteBuffer.allocate(12).putInt(start).putInt(end).putInt(data.length).array());
        o.writeBytes(data);
    }

    private static byte[] read(byte[] delta, long base, long result) throws IOException {
        return DeltaCodec.readStored(new ByteArrayInputStream(delta), base, result);
    }

    @Test
    void 바탕을_한_바이트씩_지우고_한_바이트씩_넣는_가장_긴_delta_는_받는다() throws Exception {
        int base = 3000;
        int result = 2000;
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (int i = 0; i < result; i++) {
            fragment(o, 0, 0, new byte[] {'a'});
        }
        for (int i = 0; i < base; i++) {
            fragment(o, i, i + 1, new byte[0]);
        }
        byte[] d = o.toByteArray();
        assertThat((long) d.length).isEqualTo(12L * (base + result) + result);
        assertThat(read(d, base, result)).isEqualTo(d);
        assertThat(DeltaCodec.apply(new byte[base], d)).hasSize(result);
    }

    @Test
    void 빈_조각은_정해진_개수까지만_받는다() throws Exception {
        int result = 480;
        int allowed = 1 << 16;
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (int i = 0; i < allowed; i++) {
            fragment(o, 0, 0, new byte[0]);
        }
        assertThat(read(o.toByteArray(), 0, result)).hasSize(12 * allowed);
        fragment(o, 0, 0, new byte[0]);
        assertThatThrownBy(() -> read(o.toByteArray(), 0, result)).isInstanceOf(DeltaCodec.OversizedDelta.class);
    }

    @Test
    void 끝없는_0_은_곧_거절한다() {
        long[] asked = {0};
        InputStream zeros = new InputStream() {
            @Override
            public int read() {
                asked[0]++;
                return 0;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                java.util.Arrays.fill(b, off, off + len, (byte) 0);
                asked[0] += len;
                return len;
            }
        };
        assertThatThrownBy(() -> DeltaCodec.readStored(zeros, 100, 100)).isInstanceOf(IOException.class);
        assertThat(asked[0]).isLessThan(2L << 20);
    }

    @Test
    void 바탕_밖_결과_길이_초과_잘린_조각은_오류() {
        ByteArrayOutputStream outside = new ByteArrayOutputStream();
        fragment(outside, 0, 11, new byte[0]);
        assertThatThrownBy(() -> read(outside.toByteArray(), 10, 10)).isInstanceOf(IOException.class);
        ByteArrayOutputStream longer = new ByteArrayOutputStream();
        fragment(longer, 0, 0, new byte[11]);
        assertThatThrownBy(() -> read(longer.toByteArray(), 0, 10)).isInstanceOf(IOException.class);
        ByteArrayOutputStream cut = new ByteArrayOutputStream();
        fragment(cut, 0, 0, new byte[5]);
        byte[] b = java.util.Arrays.copyOf(cut.toByteArray(), 15);
        assertThatThrownBy(() -> read(b, 0, 10)).isInstanceOf(IOException.class);
    }

    @Test
    void 길이를_모르면_상한이_없다() throws Exception {
        assertThat(read(new byte[100], -1, -1)).hasSize(100);
    }
}
