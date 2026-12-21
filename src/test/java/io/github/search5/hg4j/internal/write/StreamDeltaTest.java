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
import java.util.Random;
import org.junit.jupiter.api.Test;

/** Applying the delta that {@link StreamDelta} produces to the base text must give back the new text, including when the new text is shorter and ends first. No {@code hg} binary is needed. */
class StreamDeltaTest {
    private static byte[] apply(byte[] a, byte[] b) throws Exception {
        StreamDelta sd = new StreamDelta(new ByteArrayInputStream(b));
        sd.write(a);
        return DeltaCodec.apply(a, sd.finish());
    }

    /** When the new text ends first, the identical trailing bytes still survive in the delta. */
    @Test
    void 새_글이_먼저_끝날_때_끝의_같은_바이트가_남는다() throws Exception {
        byte[] a = "l\u00008\nl\u00008\nq\u00007\n".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        byte[] b = "M\u00007\n".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        assertThat(apply(a, b)).isEqualTo(b);
    }

    /** Random pairs of texts that shrink or grow round-trip through the delta. */
    @Test
    void 무작위_짧아지고_길어지는_글의_delta_를_적용하면_새_글() throws Exception {
        Random r = new Random(3);
        for (int round = 0; round < 2000; round++) {
            byte[] a = new byte[r.nextInt(200)];
            for (int i = 0; i < a.length; i++) {
                a[i] = (byte) ('a' + r.nextInt(3));
            }
            byte[] b = new byte[r.nextInt(200)];
            for (int i = 0; i < b.length; i++) {
                b[i] = r.nextInt(4) == 0 ? (byte) ('a' + r.nextInt(3)) : i < a.length ? a[i] : (byte) 'z';
            }
            assertThat(apply(a, b)).as("round " + round).isEqualTo(b);
        }
    }
}
