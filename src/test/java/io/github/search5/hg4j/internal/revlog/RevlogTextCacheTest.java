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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * {@link Revlog#rawTextCached} returns the same text as {@link Revlog#rawText(int)} whether revisions are read in order or in any order, and whether the cache is
 * generous or holds only one or two texts; {@link Revlog#storedDeltaCached} equals {@link Revlog#storedDelta} (V23, the basis of the faster verify).
 */
class RevlogTextCacheTest {
    private void check(List<String> initConfig) throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("rtc");
        try {
            java.util.ArrayList<String> init = new java.util.ArrayList<>(List.of("init"));
            for (String c : initConfig) {
                init.add("--config");
                init.add(c);
            }
            init.add("r");
            assertThat(TestHg.run(work, init.toArray(String[]::new)).rc()).isZero();
            Path r = work.resolve("r");
            assertThat(TestHg.run(r, "debugbuilddag", "-n", "-m", "-o", "+250 :a +40 @x :b *a +40 /b +40").rc()).isZero();
            Path store = r.resolve(initConfig.contains("format.usestore=no") ? ".hg" : ".hg/store");
            for (String name : new String[] {"00manifest", "00changelog"}) {
                Revlog rl = Revlog.open(store.resolve(name + ".i"), store.resolve(name + ".d"));
                int n = rl.count();
                assertThat(n).isGreaterThan(300);
                for (long budget : new long[] {1L << 20, 3000, 0}) {
                    try (Revlog.TextCache cache = new Revlog.TextCache(budget, 1 << 20)) {
                        for (int i = 0; i < n; i++) {
                            assertThat(rl.rawTextCached(i, cache)).as("%s 순서대로 %d 예산 %d", name, i, budget).isEqualTo(rl.rawText(i));
                            assertThat(rl.storedDeltaCached(i, cache)).isEqualTo(rl.storedDelta(i));
                        }
                    }
                    // reading a delta directly from a fresh cache, without reading the text first, still equals the stored delta (P2: it reads through the cache channel)
                    try (Revlog.TextCache cache = new Revlog.TextCache(budget, 1 << 20)) {
                        for (int i = n - 1; i >= 0; i -= 3) {
                            assertThat(rl.storedDeltaCached(i, cache)).as("%s 곧바로 delta %d", name, i).isEqualTo(rl.storedDelta(i));
                        }
                    }
                    try (Revlog.TextCache cache = new Revlog.TextCache(budget, 1 << 20)) {
                        Random rnd = new Random(7);
                        for (int k = 0; k < 400; k++) {
                            int i = rnd.nextInt(n);
                            assertThat(rl.rawTextCached(i, cache)).as("%s 임의 순서 %d 예산 %d", name, i, budget).isEqualTo(rl.rawText(i));
                        }
                    }
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void generaldelta_저장소() throws Exception {
        check(List.of());
    }

    @Test
    void generaldelta_없는_zlib_저장소() throws Exception {
        check(List.of("format.usegeneraldelta=no", "format.revlog-compression=zlib"));
    }

    /**
     * Revision 1 is stored with a delta that yields a text other than the one its node was made from. Reading revision 2
     * through the cache fails the node check of revision 2; the damaged text of revision 1 that the call cached on the way
     * must not stay in the cache, so reading revision 1 afterwards with the same cache fails too.
     */
    @Test
    void aFailedReadDoesNotLeaveUnverifiedIntermediateTextsInTheCache() throws Exception {
        Path work = SafeFiles.newTempDir("rtc-bad");
        try {
            TestRevlogWriter w = new TestRevlogWriter(false, false);
            byte[] t0 = "AAAA\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            byte[] t1 = "BBBB\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            byte[] t2 = "BBBB\nCC\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            w.addFull(t0, -1, -1, 0, TestRevlogWriter.Chunk.ZLIB);
            byte[] wrong = TestRevlogWriter.delta(0, 5, "XXXX\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            w.addDelta(t1, 0, -1, 0, TestRevlogWriter.chunk(wrong, TestRevlogWriter.Chunk.ZLIB));
            byte[] d2 = TestRevlogWriter.delta(5, 5, "CC\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            w.addDelta(t2, 1, -1, 0, TestRevlogWriter.chunk(d2, TestRevlogWriter.Chunk.ZLIB));
            Path index = work.resolve("x.i");
            Path data = work.resolve("x.d");
            w.write(index, data);
            Revlog rl = Revlog.open(index, data);
            assertThat(rl.count()).isEqualTo(3);
            try (Revlog.TextCache cache = new Revlog.TextCache(1 << 20, 1 << 20)) {
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> rl.rawTextCached(2, cache))
                        .isInstanceOf(io.github.search5.hg4j.internal.error.RepoFormatException.class).hasMessageContaining("integrity");
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> rl.rawTextCached(1, cache))
                        .as("revision 1 is checked again instead of coming from the cache")
                        .isInstanceOf(io.github.search5.hg4j.internal.error.RepoFormatException.class).hasMessageContaining("integrity");
                assertThat(rl.rawTextCached(0, cache)).isEqualTo(t0);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void closingTheCacheForgetsTheRememberedDelta() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("rtc-close");
        try {
            assertThat(TestHg.run(work, "init", "r").rc()).isZero();
            Path r = work.resolve("r");
            assertThat(TestHg.run(r, "debugbuilddag", "-n", "-m", "-o", "+20").rc()).isZero();
            Path store = r.resolve(".hg/store");
            Revlog rl = Revlog.open(store.resolve("00manifest.i"), store.resolve("00manifest.d"));
            Revlog.TextCache cache = new Revlog.TextCache(1 << 20, 1 << 20);
            rl.rawTextCached(5, cache);
            assertThat(rl.storedDeltaCached(5, cache)).isEqualTo(rl.storedDelta(5));
            cache.close();
            assertThat(cache.rememberedDeltaRev()).isEqualTo(-1);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
