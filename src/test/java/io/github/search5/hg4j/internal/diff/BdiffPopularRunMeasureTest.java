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

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * An input with a long run of popular lines immediately followed by many non-popular candidates. Even if each candidate counts back along its run, every cell of a diagonal is counted only once,
 * so the cost does not exceed "number of rows times the popular limit". The test looks at the longest gap between time and cancellation checks.
 */
@Tag("heavy")
class BdiffPopularRunMeasureTest {
    private static byte[] text(int segments, int run, boolean unique) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (int s = 0; s < segments; s++) {
            for (int i = 0; i < run; i++) {
                o.writeBytes("popular\n".getBytes(StandardCharsets.US_ASCII));
            }
            o.writeBytes("candidate\n".getBytes(StandardCharsets.US_ASCII));
            if (unique) {
                o.writeBytes(("only-here-" + s + "\n").getBytes(StandardCharsets.US_ASCII));
            }
        }
        return o.toByteArray();
    }

    @Test
    void manyCandidatesAfterLongPopularRuns() {
        for (int[] shape : new int[][] {{200, 1000}, {200, 5000}, {1000, 1000}, {2000, 100}}) {
            byte[] a = text(shape[0], shape[1], true);
            byte[] b = text(shape[0], shape[1], false);
            AtomicLong last = new AtomicLong(System.nanoTime());
            AtomicLong gap = new AtomicLong();
            long start = System.nanoTime();
            Bdiff.blocks(a, Bdiff.lineStarts(a), b, Bdiff.lineStarts(b), () -> {
                long now = System.nanoTime();
                gap.accumulateAndGet(now - last.getAndSet(now), Math::max);
                return false;
            });
            long took = (System.nanoTime() - start) / 1_000_000;
            System.out.println("popular run segments=" + shape[0] + " run=" + shape[1] + " took " + took + " ms, max poll gap "
                    + gap.get() / 1_000_000 + " ms");
            assertThat(took).isLessThan(120_000);
            assertThat(gap.get() / 1_000_000).isLessThan(5_000);
        }
    }
}
