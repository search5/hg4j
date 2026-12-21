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

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 측정용(태그 measure, 기본 test 와 heavyTest 에서 빠짐; {@code gradlew measureTest}, 힙 상한 -Xmx2g): 양쪽이 서로 다른 줄을 바꾼
 * 128 MiB 글 셋(M-5 의 보장 크기, 2026-12-03 에 256 MiB 에서 낮춤)의 병합이 상한 안에서 되는지. 줄 길이만 달리한 두 장면(64바이트 줄 약 200만 줄, 1 MiB 줄 128줄).
 * 최대 힙은 {@code -Pmeasure.gclog=<파일>} 로 켜는 {@code -Xlog:gc} 기록으로 잰다(build.gradle.kts).
 */
class MergeMeasureTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final long SIZE = (System.getenv("MEASURE_MIB") == null ? 128L : Long.parseLong(System.getenv("MEASURE_MIB"))) << 20;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .limits(io.github.search5.hg4j.HgLimits.builder().mergeFileMaxBytes(SIZE)
                        .mergeFileMaxLines(System.getenv("MEASURE_MAX_LINES") == null ? 8L << 20 : Long.parseLong(System.getenv("MEASURE_MAX_LINES")))
                        .build()).build());
    }

    /** 줄마다 앞 8자리가 줄 번호라 모든 줄이 서로 다르다. variant 1 은 첫 줄의 첫 글자를, variant 2 는 마지막 줄의 첫 글자를 바꾼다(서로 겹치지 않아 깨끗한 병합). */
    private static FileContent generated(long lineLen, int variant) {
        return () -> new InputStream() {
            long done;

            @Override
            public int read() {
                byte[] b = new byte[1];
                return read(b, 0, 1) < 0 ? -1 : b[0] & 0xff;
            }

            @Override
            public int read(byte[] buf, int off, int len) {
                if (done >= SIZE) {
                    return -1;
                }
                int n = (int) Math.min(len, SIZE - done);
                for (int i = 0; i < n; i++) {
                    long p = done + i;
                    long col = p % lineLen;
                    long line = p / lineLen;
                    byte c = col == lineLen - 1 ? (byte) '\n'
                            : col < 8 ? (byte) "0123456789abcdef".charAt((int) ((line >> (4 * (7 - col))) & 15))
                            : (byte) ('a' + (int) ((line + col / 4096) % 26));
                    if (col == 0 && ((variant == 1 && line == 0) || (variant == 2 && p == SIZE - lineLen))) {
                        c = (byte) 'Z';
                    }
                    buf[off + i] = c;
                }
                done += n;
                return n;
            }
        };
    }

    private static String commit(Hg hg, ParentSpec parent, String msg, FileChange change) throws Exception {
        return hg.commit().setParent(parent).setUser(USER).setMessage(msg).setDate(WHEN).addChange(change).call().node().toHex();
    }

    private static void run(long lineLen) throws Exception {
        Path work = SafeFiles.newTempDir("mm");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            String base = commit(hg, new ParentSpec.Root(), "base", new FileChange.Put("big.txt", generated(lineLen, 0), null));
            String ours = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "ours", new FileChange.Put("big.txt", generated(lineLen, 1), null));
            String theirs = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "theirs", new FileChange.Put("big.txt", generated(lineLen, 2), null));
            long t0 = System.nanoTime();
            MergeOutcome dry = hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m")
                    .setDate(WHEN).setDryRun(true).call();
            MergeOutcome run = hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m")
                    .setDate(WHEN).call();
            System.out.println("MEASURE lineLen=" + lineLen + " merge-seconds=" + (System.nanoTime() - t0) / 1_000_000_000L
                    + " dry=" + dry.getClass().getSimpleName() + " run=" + run.getClass().getSimpleName());
            long stored = 0;
            try (java.util.stream.Stream<Path> w = java.nio.file.Files.walk(work.resolve("r/.hg/store/data"))) {
                for (Path p : (Iterable<Path>) w::iterator) {
                    if (java.nio.file.Files.isRegularFile(p) && !p.getFileName().toString().startsWith("undo")) {
                        stored += java.nio.file.Files.size(p);
                    }
                }
            }
            io.github.search5.hg4j.internal.TestHg.Out v = io.github.search5.hg4j.internal.TestHg.run(work.resolve("r"), "verify");
            long peak = 0;
            for (java.lang.management.MemoryPoolMXBean pool : java.lang.management.ManagementFactory.getMemoryPoolMXBeans()) {
                if (pool.getType() == java.lang.management.MemoryType.HEAP) {
                    peak += pool.getPeakUsage().getUsed();
                }
            }
            System.out.println("MEASURE heap-pool-peak-sum-MiB=" + (peak >> 20) + " max-heap-MiB=" + (Runtime.getRuntime().maxMemory() >> 20));
            System.out.println("MEASURE stored-bytes=" + stored + " (세 글 합 " + 3 * SIZE + ") hg-verify-rc=" + v.rc());
            assertThat(run).isInstanceOf(MergeOutcome.Created.class);
            assertThat(((MergeOutcome.Created) run).node()).isEqualTo(((MergeOutcome.Created) dry).node());
        }
        SafeFiles.deleteTree(work);
    }

    @Test
    @Tag("measure")
    void 양쪽이_바꾼_128MiB_글_줄이_많은_경우() throws Exception {
        run(64);
    }

    @Test
    @Tag("measure")
    void 양쪽이_바꾼_128MiB_글_줄이_적은_경우() throws Exception {
        run(1L << 20);
    }

    /** 환경 변수 MEASURE_LINE(바이트)이 있을 때만: 임의 줄 길이로 한 번 잰다(줄 수 한도는 기본 8 Mi 줄, MEASURE_MAX_LINES 로 바꿈). */
    @Test
    @Tag("measure")
    void 줄_길이를_환경_변수로_받는_경우() throws Exception {
        String v = System.getenv("MEASURE_LINE");
        org.junit.jupiter.api.Assumptions.assumeTrue(v != null);
        run(Long.parseLong(v));
    }

    /** M-9: 보장 크기 글의 병합(미리 보기)을 되풀이해도 끝난 뒤의 힙과 열린 파일이 늘지 않는다. */
    @Test
    @Tag("measure")
    void 큰_글_병합을_되풀이해도_힙이_늘지_않는_경우() throws Exception {
        Path work = SafeFiles.newTempDir("mm");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            String base = commit(hg, new ParentSpec.Root(), "base", new FileChange.Put("big.txt", generated(64, 0), null));
            String ours = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "ours", new FileChange.Put("big.txt", generated(64, 1), null));
            String theirs = commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "theirs", new FileChange.Put("big.txt", generated(64, 2), null));
            long first = 0;
            int fds0 = 0;
            for (int i = 0; i < 8; i++) {
                MergeOutcome o = hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m")
                        .setDate(WHEN).setDryRun(true).call();
                assertThat(o).isInstanceOf(MergeOutcome.Created.class);
                for (int g = 0; g < 3; g++) {
                    System.gc();
                }
                long used = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
                String[] fd = new java.io.File("/proc/self/fd").list();
                int fds = fd == null ? 0 : fd.length;
                System.out.println("MEASURE repeat=" + i + " used-after-gc-MiB=" + (used >> 20) + " fds=" + fds);
                if (i == 1) {
                    first = used;
                    fds0 = fds;
                }
                if (i == 7) {
                    assertThat(used - first).isLessThan(32L << 20);
                    assertThat(fds).isLessThanOrEqualTo(fds0 + 2);
                }
            }
        }
        SafeFiles.deleteTree(work);
    }
}
