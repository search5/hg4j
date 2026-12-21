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
package io.github.search5.hg4j.internal.query;

import io.github.search5.hg4j.internal.revlog.Revlog;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Standalone program (not a test) that runs several ancestor queries concurrently over a one-million-revision changelog index in
 * a separate JVM (S11 M-6; {@code S08R113S11M6ScaleHeavyTest} launches it with a small heap).
 *
 * <p>Usage: {@code workdir revisionCount threadCount queriesPerThread}. It writes the index itself (version 1; only the parent
 * fields are meaningful): the parent of revision i is i-1, and every seventh revision gets a second parent i-3. The last output
 * line is {@code RESULT revs=.. queries=.. wrong=.. ms=.. peakMB=..}.
 */
public final class AncestryScaleWorker {
    private AncestryScaleWorker() {}

    static void writeIndex(Path index, int revs) throws Exception {
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(index), 1 << 20))) {
            byte[] node = new byte[32];
            for (int i = 0; i < revs; i++) {
                int p1 = i - 1;
                int p2 = i % 7 == 6 && i >= 3 ? i - 3 : -1;
                if (i == 0) {
                    out.writeInt(1); // header: version 1, not inline (it overlaps the first 4 bytes of the first entry's offset field)
                } else {
                    out.writeInt(0);
                }
                out.writeInt(0); // remaining offset bits and flags (the offset is 0 when i == 0)
                out.writeInt(0); // stored (compressed) length
                out.writeInt(0); // uncompressed length
                out.writeInt(i); // base
                out.writeInt(i); // link
                out.writeInt(p1);
                out.writeInt(p2);
                node[0] = (byte) (i >>> 24);
                node[1] = (byte) (i >>> 16);
                node[2] = (byte) (i >>> 8);
                node[3] = (byte) i;
                node[4] = 1;
                out.write(node); // 20-byte node plus 12 bytes of padding
            }
        }
    }

    public static void main(String[] a) throws Exception {
        Path dir = Path.of(a[0]);
        int revs = Integer.parseInt(a[1]);
        int threads = Integer.parseInt(a[2]);
        int per = Integer.parseInt(a[3]);
        Path index = dir.resolve("00changelog.i");
        writeIndex(index, revs);
        Revlog cl = Revlog.open(index, dir.resolve("00changelog.d"));
        if (cl.count() != revs) {
            throw new IllegalStateException("count " + cl.count());
        }
        // Expected result: the history is effectively linear, so the ancestors of revision r are all of 0..r (the second parent is already inside that range)
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        List<Future<Long>> fs = new ArrayList<>();
        long t0 = System.nanoTime();
        for (int t = 0; t < threads; t++) {
            int seed = t;
            fs.add(ex.submit(() -> {
                long wrong = 0;
                for (int k = 0; k < per; k++) {
                    int rev = revs - 1 - ((seed * 7919 + k * 104729) % (revs / 2));
                    BitSet anc = Query.ancestors(cl, rev);
                    if (anc.cardinality() != rev + 1 || !anc.get(0) || !anc.get(rev) || anc.length() != rev + 1) {
                        wrong++;
                    }
                }
                return wrong;
            }));
        }
        long wrong = 0;
        for (Future<Long> f : fs) {
            wrong += f.get();
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        ex.shutdown();
        long peak = 0;
        for (MemoryPoolMXBean p : ManagementFactory.getMemoryPoolMXBeans()) {
            if (p.getType() == MemoryType.HEAP) {
                peak += p.getPeakUsage().getUsed();
            }
        }
        System.out.println("RESULT revs=" + revs + " queries=" + (long) threads * per + " wrong=" + wrong + " ms=" + ms + " peakMB=" + (peak >> 20));
    }
}
