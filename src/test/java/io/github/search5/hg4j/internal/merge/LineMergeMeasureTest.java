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
package io.github.search5.hg4j.internal.merge;

import io.github.search5.hg4j.internal.diff.Bdiff;
import java.lang.management.ManagementFactory;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * For measurement (tag measure): times only Bdiff and the line merge directly on text byte arrays (repository commit time is excluded).
 * Environment variables: MEASURE_MIB (size of one text, default 16) and MEASURE_LINE (line length, default 64).
 */
class LineMergeMeasureTest {
    static byte[] text(long size, int lineLen, int variant) {
        byte[] t = new byte[(int) size];
        for (int p = 0; p < t.length; p++) {
            long col = p % lineLen;
            long line = p / lineLen;
            byte c = col == lineLen - 1 ? (byte) '\n'
                    : col < 8 ? (byte) "0123456789abcdef".charAt((int) ((line >> (4 * (7 - col))) & 15))
                    : (byte) ('a' + (int) ((line + col / 4096) % 26));
            if (col == 0 && ((variant == 1 && line == 0) || (variant == 2 && p == size - lineLen))) {
                c = (byte) 'Z';
            }
            t[p] = c;
        }
        return t;
    }

    static long cpuMs() {
        return ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime() / 1_000_000;
    }

    @Test
    @Tag("measure")
    void 직접_재기() {
        String m = System.getenv("MEASURE_MIB");
        String l = System.getenv("MEASURE_LINE");
        int mib = m == null ? 16 : Integer.parseInt(m);
        int line = l == null ? 64 : Integer.parseInt(l);
        byte[] base = text((long) mib << 20, line, 0);
        byte[] ours = text((long) mib << 20, line, 1);
        byte[] theirs = text((long) mib << 20, line, 2);
        long w0 = System.nanoTime();
        long c0 = cpuMs();
        List<int[]> bo = Bdiff.blocks(base, ours);
        long w1 = System.nanoTime();
        long c1 = cpuMs();
        LineMerge.Result r = LineMerge.merge(base, ours, theirs, new byte[0], new byte[0], false);
        long w2 = System.nanoTime();
        long c2 = cpuMs();
        Runtime rt = Runtime.getRuntime();
        System.out.println("MEASURE2 mib=" + mib + " line=" + line + " bdiff-wall-ms=" + (w1 - w0) / 1_000_000 + " bdiff-cpu-ms=" + (c1 - c0)
                + " merge-wall-ms=" + (w2 - w1) / 1_000_000 + " merge-cpu-ms=" + (c2 - c1) + " blocks=" + bo.size()
                + " out=" + r.text().length + " conflict=" + r.conflict() + " heap-total-mb=" + rt.totalMemory() / 1048576);
        Assumptions.assumeTrue(true);
    }

    /** Environment variables MEASURE_MIB and MEASURE_LINE: times the unified diff (S11) of two texts made from the same text (only the first and last lines differ). */
    @Test
    @Tag("measure")
    void diff_재기() {
        String m = System.getenv("MEASURE_MIB");
        String l = System.getenv("MEASURE_LINE");
        int mib = m == null ? 16 : Integer.parseInt(m);
        int line = l == null ? 64 : Integer.parseInt(l);
        byte[] a = text((long) mib << 20, line, 1);
        byte[] b = text((long) mib << 20, line, 2);
        long w0 = System.nanoTime();
        long c0 = cpuMs();
        var r = io.github.search5.hg4j.internal.diff.UnifiedDiff.diff(a, b, new io.github.search5.hg4j.internal.diff.UnifiedDiff.Options(3, false, false, false, false));
        System.out.println("MEASURE2 diff mib=" + mib + " line=" + line + " wall-ms=" + (System.nanoTime() - w0) / 1_000_000 + " cpu-ms=" + (cpuMs() - c0)
                + " hunks=" + r.hunks().size() + " added=" + r.added() + " removed=" + r.removed());
    }
}
