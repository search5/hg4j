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

import java.util.Random;
import org.junit.jupiter.api.Test;

/** S16 L-1: whether the declared length is right or wrong, the collected content is exactly what was written. */
class DeclaredBufferTest {
    @Test
    void 적힌_길이와_무관하게_쓴_내용을_돌려준다() {
        byte[] data = new byte[3 << 20];
        new Random(7).nextBytes(data);
        for (long declared : new long[] {-1, 0, 1, 1000, data.length - 1, data.length, data.length + 1, 40L << 20, Long.MAX_VALUE}) {
            DeclaredBuffer b = new DeclaredBuffer(declared);
            b.write(data[0]);
            for (int at = 1; at < data.length; at += 70_001) {
                b.write(data, at, Math.min(70_001, data.length - at));
            }
            assertThat(b.toByteArray()).as("%d", declared).isEqualTo(data);
        }
    }
}
