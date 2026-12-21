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

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Scanning an obsstore that pushes can grow large, together with its raw bytes, never loads the whole file into the heap (-Xmx256m, twelve 100 MiB stores scanned concurrently). */
@Tag("heavy")
class ObsStoreStreamHeavyTest {
    @Test
    void 큰_obsstore_를_동시에_훑는다() throws Exception {
        Path dir = SafeFiles.newTempDir("obs-");
        try {
            Path f = dir.resolve("obsstore");
            int markers = 830;
            int pairs = 255;
            try (DataOutputStream o = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(f)))) {
                o.write(1);
                for (int i = 0; i < markers; i++) {
                    int size = 4 + 8 + 2 + 2 + 3 + 20 + pairs * 2 + pairs * 510;
                    o.writeInt(size);
                    o.writeDouble(0);
                    o.writeShort(0);
                    o.writeShort(0);
                    o.write(0); // no successors
                    o.write(3); // flags 3: no parents recorded
                    o.write(pairs);
                    o.write(new byte[20]);
                    for (int k = 0; k < pairs; k++) {
                        o.write(255);
                        o.write(255);
                    }
                    o.write(new byte[pairs * 510]);
                }
            }
            long size = Files.size(f);
            assertThat(size).isGreaterThan(100L << 20);
            var pool = Executors.newFixedThreadPool(12);
            try {
                List<Future<Long>> fs = new ArrayList<>();
                for (int t = 0; t < 12; t++) {
                    fs.add(pool.submit(() -> {
                        long[] total = {1};
                        try {
                            ObsStore.scanRaw(f, (m, raw) -> total[0] += raw.length);
                        } catch (IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                        return total[0];
                    }));
                }
                for (Future<Long> x : fs) {
                    assertThat(x.get()).isEqualTo(size);
                }
            } finally {
                pool.shutdownNow();
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
