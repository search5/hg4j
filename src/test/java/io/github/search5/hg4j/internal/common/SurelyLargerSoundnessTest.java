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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * If {@code surelyLarger} is true, the real whole piece is really larger than the limit. If it is false when the limit equals the real piece size, it is
 * false for every larger limit too, so that single value is the strongest check. The inputs mix texts whose compression ratio changes sharply midway (random first, repeated later, and so on).
 */
class SurelyLargerSoundnessTest {
    private static byte[] part(Random r, int len) {
        byte[] b = new byte[len];
        switch (r.nextInt(5)) {
            case 0 -> r.nextBytes(b);
            case 1 -> java.util.Arrays.fill(b, (byte) 'a');
            case 2 -> {
                byte[] words = "hg manifest path 0123456789abcdef\n".getBytes(StandardCharsets.US_ASCII);
                for (int i = 0; i < len; i++) {
                    b[i] = words[r.nextInt(words.length)];
                }
            }
            case 3 -> {
                byte[] unit = new byte[1 + r.nextInt(3000)];
                r.nextBytes(unit);
                for (int i = 0; i < len; i++) {
                    b[i] = unit[i % unit.length];
                }
            }
            default -> {
                for (int i = 0; i < len; i++) {
                    b[i] = (byte) r.nextInt(1 + r.nextInt(4));
                }
            }
        }
        return b;
    }

    @Test
    void neverClaimsLargerThanTheRealChunk() {
        Random r = new Random(20261209);
        List<String> wrong = new ArrayList<>();
        for (int i = 0; i < 600; i++) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            for (int p = 1 + r.nextInt(4); p > 0; p--) {
                o.writeBytes(part(r, 1 + r.nextInt(1 << (9 + r.nextInt(9)))));
            }
            byte[] text = o.toByteArray();
            for (Chunks.Method m : Chunks.Method.values()) {
                int level = m == Chunks.Method.ZLIB ? r.nextInt(10) : 1 + r.nextInt(19);
                int real = Chunks.make(m, text, level).length;
                if (Chunks.surelyLarger(m, text, real, null, m == Chunks.Method.ZLIB ? level : 6, m == Chunks.Method.ZLIB ? 3 : level)) {
                    wrong.add(m + " level " + level + " length " + text.length + " real " + real + " case " + i);
                }
            }
        }
        assertThat(wrong).isEmpty();
    }
}
