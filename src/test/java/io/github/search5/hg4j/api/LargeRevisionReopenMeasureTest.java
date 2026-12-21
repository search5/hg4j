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

import io.github.search5.hg4j.internal.TestHg;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Measurement: a transaction with many large revisions (over 4 MiB) that are not kept in memory reopens the index it has just written for every revision. This measures
 * how the receive time grows with the number of revisions (no pass criterion; the values are printed).
 */
@Tag("measure")
class LargeRevisionReopenMeasureTest {
    @Test
    void unbundleManyLargeRevisions() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("reopen-");
        try {
            Path src = dir.resolve("src");
            assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
            StringBuilder text = new StringBuilder();
            for (int i = 0; text.length() < 5 << 20; i++) {
                text.append("line ").append(i).append(" 0123456789012345678901234567890123456789\n");
            }
            byte[] b = text.toString().getBytes(StandardCharsets.US_ASCII);
            int made = 0;
            for (int count : new int[] {100, 200, 400}) {
                for (; made < count; made++) {
                    b[(made * 53 * 101) % (b.length - 1)] = (byte) ('A' + made % 26);
                    Files.write(src.resolve("big"), b);
                    assertThat(TestHg.run(src, "ci", "-qAm", "c" + made, "-d", made + " 0").rc()).isZero();
                }
                Path bundle = dir.resolve(count + ".hg");
                assertThat(TestHg.run(src, "bundle", "-q", "--all", bundle.toString()).rc()).isZero();
                Path dest = dir.resolve("d" + count);
                assertThat(TestHg.run(dir, "init", dest.toString()).rc()).isZero();
                long start = System.nanoTime();
                try (Hg hg = Hg.open(dest)) {
                    hg.unbundle().setSource(bundle).call();
                }
                long ms = (System.nanoTime() - start) / 1_000_000;
                start = System.nanoTime();
                Path other = dir.resolve("h" + count);
                assertThat(TestHg.run(dir, "init", other.toString()).rc()).isZero();
                assertThat(TestHg.run(other, "unbundle", "-q", bundle.toString()).rc()).isZero();
                System.out.println("MEASURE165 revisions=" + count + " ours=" + ms + "ms hg=" + (System.nanoTime() - start) / 1_000_000
                        + "ms bundle=" + Files.size(bundle));
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
