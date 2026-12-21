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

import io.github.search5.hg4j.internal.compress.ZstdCodec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S16 Z-4, L-1: stored chunks that compress small but inflate to hundreds of MiB end in a corruption error even when 12 threads read them (-Xmx256m). */
@Tag("heavy")
class CompressionBombHeavyTest {
    private static final int BOMB = 300 << 20;
    private static final int THREADS = 12;
    private Path dir;

    @BeforeEach
    void setUp() throws IOException {
        dir = SafeFiles.newTempDir("bomb-");
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(dir);
    }

    private static byte[] bomb(boolean zstd) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (OutputStream z = zstd ? ZstdCodec.DEFAULT.compressStream(out, 3) : new DeflaterOutputStream(out)) {
            byte[] block = new byte[1 << 16];
            for (int i = 0; i < BOMB / block.length; i++) {
                z.write(block);
            }
        }
        return out.toByteArray();
    }

    @Test
    void 전체_글_조각의_폭탄() throws Exception {
        for (boolean zstd : new boolean[] {false, true}) {
            TestRevlogWriter w = new TestRevlogWriter(false, true);
            w.add("hello\n".getBytes(), -1, -1, 0, 0, bomb(zstd));
            Revlog r = write(w, "full" + zstd);
            all(() -> r.rawText(0));
            all(() -> r.rawText(0, OutputStream.nullOutputStream()));
            all(() -> r.rawTextCached(0, new Revlog.TextCache(1 << 20, 1 << 20)));
        }
    }

    @Test
    void delta_조각의_폭탄() throws Exception {
        for (boolean zstd : new boolean[] {false, true}) {
            for (int declared : new int[] {6, 64 << 20}) {
                TestRevlogWriter w = new TestRevlogWriter(false, true);
                w.addFull("hello\n".getBytes(), -1, -1, 0, TestRevlogWriter.Chunk.UNCOMPRESSED_U);
                w.add(new byte[declared], 0, -1, 0, 0, bomb(zstd));
                Revlog r = write(w, "delta" + zstd + declared);
                all(() -> r.rawText(1));
                all(() -> r.storedDelta(1));
                all(() -> r.rawPrefix(1, 100));
                all(() -> r.rawTextCached(1, new Revlog.TextCache(1 << 20, 1 << 20)));
            }
        }
    }

    private Revlog write(TestRevlogWriter w, String name) throws IOException {
        Path i = dir.resolve(name + ".i");
        Path d = dir.resolve(name + ".d");
        w.write(i, d);
        return Revlog.open(i, d);
    }

    private static void all(Callable<?> task) throws Exception {
        var pool = Executors.newFixedThreadPool(THREADS);
        try {
            CyclicBarrier start = new CyclicBarrier(THREADS);
            List<Future<String>> fs = new ArrayList<>();
            for (int t = 0; t < THREADS; t++) {
                fs.add(pool.submit(() -> {
                    start.await();
                    try {
                        task.call();
                        return "ok";
                    } catch (IOException e) {
                        return "IOException";
                    } catch (Throwable e) {
                        return e.getClass().getSimpleName();
                    }
                }));
            }
            for (Future<String> f : fs) {
                assertThat(f.get()).isEqualTo("IOException");
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
