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
package io.github.search5.hg4j.internal.push;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestHg;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import vectors.SafeFiles;

/** S17 RT-9: 200,000 markers (about 9.2 MB) are received under {@code -Xmx256m}, even into a store that already holds a million markers. */
@Tag("serial")
class ObsHeapTest {
    private static String run(long existing, long fresh) throws Exception {
        Path root = SafeFiles.newTempDir("obsheap");
        try {
            Path repo = root.resolve("r");
            assertThat(TestHg.run(root, "init", repo.toString()).rc()).isZero();
            Files.writeString(repo.resolve("a"), "a\n");
            assertThat(TestHg.run(repo, "-R", repo.toString(), "ci", "-qAm", "a", "-d", "1 0").rc()).isZero();
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            Process p = new ProcessBuilder(java, "-Xmx256m", "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp", System.getProperty("java.class.path"),
                    "io.github.search5.hg4j.internal.push.ObsHeapMain", repo.toString(), Long.toString(existing), Long.toString(fresh))
                    .redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(p.waitFor(280, TimeUnit.SECONDS)).isTrue();
            assertThat(p.exitValue()).as(out).isZero();
            return out;
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    @Timeout(300)
    void twoHundredThousandMarkersFitInASmallHeap() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        assertThat(run(0, 200_000)).contains("OK 200000");
    }

    @Test
    @Timeout(300)
    void aMillionExistingMarkersDoNotBlowTheHeap() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        assertThat(run(1_000_000, 200_000)).contains("OK 200000");
    }
}
