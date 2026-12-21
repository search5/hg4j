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

import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** P3: computing only a prefix ({@code baseNeeded}, {@code applyPrefix}) gives the same bytes as building the whole text and truncating it. Verified with random edits. */
class DeltaCodecPrefixTest {
    private static byte[] randomText(Random r, int lines) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < lines; i++) {
            b.append("row ").append(r.nextInt(50)).append(" text\n");
        }
        return b.toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    @Test
    void prefixOfAppliedDeltaEqualsPrefixOfFullText() throws Exception {
        Random r = new Random(7);
        for (int round = 0; round < 400; round++) {
            byte[] base = randomText(r, r.nextInt(60));
            byte[] text = randomText(r, r.nextInt(60));
            if (r.nextBoolean() && base.length > 10) { // text with only a small change
                text = Arrays.copyOf(base, base.length);
                int at = r.nextInt(text.length);
                text[at] = (byte) 'Z';
                text = concat(Arrays.copyOf(text, at + 1), randomText(r, 2), Arrays.copyOfRange(text, at + 1, text.length));
            }
            byte[] delta = DeltaCodec.make(base, text, true);
            for (int limit : new int[] {0, 1, 2, 5, 17, 100, 1000, 100000}) {
                long need = DeltaCodec.baseNeeded(delta, limit);
                int take = (int) Math.min(need, base.length);
                byte[] got = DeltaCodec.applyPrefix(Arrays.copyOf(base, take), delta, limit);
                byte[] want = Arrays.copyOf(text, Math.min(limit, text.length));
                assertThat(got).as("round %d limit %d", round, limit).isEqualTo(want);
            }
        }
    }

    private static byte[] concat(byte[]... parts) {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        for (byte[] p : parts) {
            o.writeBytes(p);
        }
        return o.toByteArray();
    }
}
