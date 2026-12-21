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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.NodeId;
import java.io.InputStream;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.Vectors;

/** S11 M-1: {@code cat().openStream()} 이 파일 전체를 모으지 않고 흘려 준다. 384 MiB 파일을 {@code -Xmx256m} 에서 읽는다. */
@Tag("heavy")
class S11CatStreamHeavyTest {
    private static final NodeId BIG = NodeId.fromHex("70632a66cf1557da9d985a44f144a8f3d8297c0c");

    @Test
    void openStreamOf384MiBFileDoesNotCollectTheContent() throws Exception {
        Path repo = Vectors.bundle("S11", "repos.tar.xz").master().resolve("big");
        try (Hg h = Hg.open(repo)) {
            MessageDigest sha = MessageDigest.getInstance("SHA-1");
            long n = 0;
            try (InputStream in = h.cat().setRevision(BIG).setPath("huge.txt").openStream()) {
                byte[] buf = new byte[1 << 16];
                int r;
                while ((r = in.read(buf)) > 0) {
                    sha.update(buf, 0, r);
                    n += r;
                }
            }
            assertThat(n).isEqualTo(402653184L);
            assertThat(HexFormat.of().formatHex(sha.digest())).isEqualTo("81f877341fab33cdcff51867a4a67326f49bbe69");
        }
    }

    @Test
    void closingTheStreamEarlyStopsTheWorkerAndLeavesNoThread() throws Exception {
        Path repo = Vectors.bundle("S11", "repos.tar.xz").master().resolve("big");
        try (Hg h = Hg.open(repo)) {
            long before = workers();
            try (InputStream in = h.cat().setRevision(BIG).setPath("huge.txt").openStream()) {
                assertThat(in.readNBytes(1000)).hasSize(1000);
            }
            assertThat(workers()).isEqualTo(before);
        }
    }

    /** 닫지 않고 버린 스트림의 일꾼 스레드도 가비지 수집 뒤 끝난다(대기열이 찬 채 깨어 있지 않는다). */
    @Test
    void anAbandonedStreamLetsItsWorkerEndAfterGarbageCollection() throws Exception {
        Path repo = Vectors.bundle("S11", "repos.tar.xz").master().resolve("big");
        try (Hg h = Hg.open(repo)) {
            long before = workers();
            abandon(h);
            long deadline = System.nanoTime() + 60_000_000_000L;
            while (workers() > before && System.nanoTime() < deadline) {
                System.gc();
                Thread.sleep(100);
            }
            assertThat(workers()).isEqualTo(before);
        }
    }

    private static void abandon(Hg h) throws Exception {
        InputStream in = h.cat().setRevision(BIG).setPath("huge.txt").openStream();
        assertThat(in.readNBytes(1000)).hasSize(1000);
        assertThat(workers()).isPositive();
    }

    @Test
    void realHeapExhaustionInCatCallBecomesAResourceErrorNotAnOutOfMemoryError() throws Exception {
        // 메모리 상한(catInMemoryMaxBytes)을 384 MiB 이상으로 올려 byte[] 한 벌이 -Xmx256m 을 실제로 넘기게 한다(DF-33 의 조회 쪽)
        Path repo = Vectors.bundle("S11", "repos.tar.xz").master().resolve("big");
        io.github.search5.hg4j.HgEnvironment env = io.github.search5.hg4j.HgEnvironment.builder()
                .limits(io.github.search5.hg4j.HgLimits.builder().catInMemoryMaxBytes(1L << 30).build()).build();
        try (Hg h = Hg.open(repo, io.github.search5.hg4j.OpenOptions.defaults().environment(env))) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> h.cat().setRevision(BIG).setPath("huge.txt").call())
                    .isInstanceOfSatisfying(io.github.search5.hg4j.errors.HgLimitException.class,
                            e -> assertThat(e.kind()).isEqualTo(io.github.search5.hg4j.errors.HgErrorKind.RESOURCE));
            assertThat(new byte[16 << 20]).as("힙이 다시 쓸 수 있다").hasSize(16 << 20);
        }
    }

    private static long workers() {
        return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().equals("hg4j-cat-stream") && t.isAlive()).count();
    }
}
