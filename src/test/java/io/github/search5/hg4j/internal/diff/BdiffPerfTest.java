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

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The performance conditions of section 10 of the Bdiff spec. The 1.5 times time ratio against real hg would require measuring hg's line-matching function directly, so it is not checked here
 * and only absolute times are: the first call on 200,000 lines within 2 seconds, 100,000 identical lines within 1 second, and at most 200 MB allocated by a call on two texts of one million lines.
 * Tagged measure (excluded from the default test run; run {@code gradlew measureTest --tests '*BdiffPerfTest'}); the table goes to standard output.
 */
class BdiffPerfTest {
    private static byte[] lines(int n, int changeEvery, long seed, boolean unrelated) {
        Random r = new Random(seed);
        StringBuilder sb = new StringBuilder(n * 24);
        for (int i = 0; i < n; i++) {
            boolean changed = unrelated || changeEvery > 0 && i % changeEvery == 0;
            sb.append(changed ? "changed line " + r.nextInt(1_000_000_000) : "same line number " + i).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static long allocated() {
        return ((com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean()).getThreadAllocatedBytes(Thread.currentThread().threadId());
    }

    private static long run(String name, byte[] a, byte[] b) {
        long m0 = allocated();
        long t0 = System.nanoTime();
        List<int[]> blocks = Bdiff.blocks(a, b);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        System.out.println("BDIFF-PERF " + name + " first-call-ms=" + ms + " alloc-MB=" + (allocated() - m0) / 1048576 + " blocks=" + blocks.size());
        return ms;
    }

    @Test
    @Tag("measure")
    void 명세_10절_성능_조건() {
        byte[] base = lines(200_000, 0, 1, false);
        long first = run("200k every-20th-changed(첫 호출)", base, lines(200_000, 20, 1, false));
        assertThat(first).as("20만 줄 첫 호출").isLessThan(2000);
        run("200k every-line-changed", base, lines(200_000, 1, 2, false));
        run("200k unrelated", base, lines(200_000, 0, 3, true));
        byte[] same = "x\n".repeat(100_000).getBytes(StandardCharsets.ISO_8859_1);
        assertThat(run("100k identical lines", same, same.clone())).as("같은 줄 10만 개").isLessThan(1000);
        byte[] a = lines(1_000_000, 0, 4, false);
        byte[] b = lines(1_000_000, 50, 4, false);
        long m0 = allocated();
        Bdiff.blocks(a, b);
        long mb = (allocated() - m0) / 1048576;
        System.out.println("BDIFF-PERF 1M-lines alloc-MB=" + mb);
        assertThat(mb).as("100만 줄 두 글 호출의 할당(MB)").isLessThanOrEqualTo(200);
    }
}
