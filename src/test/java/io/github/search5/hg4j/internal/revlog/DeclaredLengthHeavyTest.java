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
package io.github.search5.hg4j.internal.revlog;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.query.ObsStore;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S16 L-1: even if the length fields in a repository are false, concurrent readers do not reserve memory by the declared size, so the heap does not run out (-Xmx256m). */
@Tag("heavy")
class DeclaredLengthHeavyTest {
    private static final int LIE = 150 << 20;
    private static final int THREADS = 12;
    private Path dir;

    @BeforeEach
    void setUp() throws IOException {
        dir = SafeFiles.newTempDir("lie-");
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(dir);
    }

    @Test
    void 색인의_거짓_길이_칸을_동시에_읽어도_힙이_모자라지_않는다() throws Exception {
        TestRevlogWriter w = new TestRevlogWriter(false, true);
        w.addFull("hello\n".getBytes(), -1, -1, 0, TestRevlogWriter.Chunk.UNCOMPRESSED_U);
        Path i = dir.resolve("f.i");
        Path d = dir.resolve("f.d");
        w.write(i, d);
        byte[] idx = Files.readAllBytes(i);
        ByteBuffer.wrap(idx).putInt(12, LIE);
        Files.write(i, idx);
        assertThat(concurrently(() -> Filelog.of(Revlog.open(i, d), false).content(0))).containsOnly("IOException");
        assertThat(concurrently(() -> Revlog.open(i, d).rawText(0))).containsOnly("IOException");
    }

    @Test
    void obsstore_의_거짓_기록_길이를_동시에_읽어도_힙이_모자라지_않는다() throws Exception {
        Path f = dir.resolve("obsstore");
        Files.write(f, ByteBuffer.allocate(64).put((byte) 1).putInt(200 << 20).array());
        assertThat(concurrently(() -> ObsStore.scanRaw(f, (m, raw) -> { }))).containsOnly("IOException");
    }

    /** Runs concurrently and returns the kind of each result: {@code ok}, {@code IOException}, or the class name of anything else thrown. */
    private static List<String> concurrently(Callable<?> task) throws Exception {
        var pool = Executors.newFixedThreadPool(THREADS);
        try {
            CyclicBarrier start = new CyclicBarrier(THREADS);
            List<Future<String>> fs = new ArrayList<>();
            for (int t = 0; t < THREADS; t++) {
                fs.add(pool.submit(() -> {
                    start.await();
                    String r = "ok";
                    for (int k = 0; k < 20; k++) {
                        try {
                            task.call();
                            return "ok";
                        } catch (IOException e) {
                            r = "IOException";
                        } catch (Throwable e) {
                            return e.getClass().getSimpleName();
                        }
                    }
                    return r;
                }));
            }
            List<String> out = new ArrayList<>();
            for (Future<String> f : fs) {
                out.add(f.get());
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }
}
