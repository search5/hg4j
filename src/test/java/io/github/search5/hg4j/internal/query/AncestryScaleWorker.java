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
 * 개정 100만 changelog 색인 위에서 조상 질의 여럿을 동시에 하는 별도 JVM 용 실행 파일(시험이 아님; S11 M-6, {@code S08R113S11M6ScaleHeavyTest} 가
 * 작은 힙으로 띄운다). 사용: {@code 작업폴더 개정수 스레드수 스레드당질의수}. 색인(v1, 부모만 의미 있음)을 직접 써서 만든다: 개정 i 의 부모는
 * i-1 이고 7번째마다 둘째 부모 i-3 을 더한다. 마지막 줄에 {@code RESULT revs=.. queries=.. wrong=.. ms=.. peakMB=..} 를 찍는다.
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
                    out.writeInt(1); // 머리: 버전 1, inline 아님(첫 항목의 오프셋 칸 앞 4바이트와 겹침)
                } else {
                    out.writeInt(0);
                }
                out.writeInt(0); // 오프셋 하위와 flags(i == 0 이면 오프셋 0)
                out.writeInt(0); // 저장 길이
                out.writeInt(0); // 원문 길이
                out.writeInt(i); // base
                out.writeInt(i); // link
                out.writeInt(p1);
                out.writeInt(p2);
                node[0] = (byte) (i >>> 24);
                node[1] = (byte) (i >>> 16);
                node[2] = (byte) (i >>> 8);
                node[3] = (byte) i;
                node[4] = 1;
                out.write(node); // node 20 + 채움 12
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
        // 정답: 직선 이력이라 개정 r 의 조상은 0..r 전부(둘째 부모는 이미 그 안에 있다)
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
