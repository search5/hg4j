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
package io.github.search5.hg4j.internal.compress;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** S16 Z-5, L-6: repeated compression and decompression on short-lived threads does not make native memory grow with the number of threads. */
@Tag("heavy")
class ZstdThreadChurnHeavyTest {
    private static long residentKiB() throws Exception {
        for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
            if (line.startsWith("VmRSS:")) {
                return Long.parseLong(line.replaceAll("[^0-9]", ""));
            }
        }
        throw new IllegalStateException("no VmRSS");
    }

    private static void round(byte[] content) throws InterruptedException {
        Thread t = new Thread(() -> {
            byte[] packed = ZstdCodec.DEFAULT.compress(content, 3);
            assertThat(ZstdCodec.DEFAULT.decompressSmall(packed, content.length)).isEqualTo(content);
        });
        t.start();
        t.join();
    }

    @Test
    void contextsDoNotAccumulateWithThreads() throws Exception {
        Assumptions.assumeTrue(Files.exists(Path.of("/proc/self/status")));
        byte[] content = new byte[512 * 1024];
        new Random(1).nextBytes(content);
        for (int i = 0; i < 50; i++) {
            round(content);
        }
        long before = residentKiB();
        for (int i = 0; i < 600; i++) {
            round(content);
        }
        assertThat(residentKiB() - before).isLessThan(200 * 1024);
    }
}
