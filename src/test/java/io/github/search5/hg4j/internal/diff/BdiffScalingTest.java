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
package io.github.search5.hg4j.internal.diff;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** On long runs of matching lines the amount of work must be nearly linear in the number of lines (a performance unit: this fixed a quadratic cost per window of the window length). */
class BdiffScalingTest {
    private static byte[] text(int lines, int variantLine) {
        StringBuilder sb = new StringBuilder(lines * 14);
        for (int i = 0; i < lines; i++) {
            sb.append(i == variantLine ? "changed" : "line" + i).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    @Test
    void 사십만_줄에서_첫_줄만_바뀐_두_글은_2초_안() {
        byte[] a = text(400_000, -1);
        byte[] b = text(400_000, 0);
        long t0 = System.nanoTime();
        var blocks = Bdiff.blocks(a, b);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertThat(blocks.get(0)).containsExactly(1, 40000, 1, 40000);
        assertThat(ms).as("40만 줄 Bdiff 벽시계 ms").isLessThan(2000);
    }
}
