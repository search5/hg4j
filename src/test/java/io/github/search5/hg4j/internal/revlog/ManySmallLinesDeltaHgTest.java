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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** A delta made by real hg with many fragments (many small lines erased and changed) does not hit the decompression limit. */
class ManySmallLinesDeltaHgTest {
    @Test
    void 작은_줄이_많이_지워지는_개정들을_모두_읽는다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("msl");
        try {
            assertThat(TestHg.run(work, "init", "r").rc()).isZero();
            Path repo = work.resolve("r");
            String[] versions = new String[7];
            Random rnd = new Random(7);
            StringBuilder big = new StringBuilder();
            for (int i = 0; i < 200_000; i++) {
                big.append((char) ('a' + rnd.nextInt(26))).append('\n');
            }
            versions[0] = big.toString();
            versions[1] = everyOtherLine(versions[0]); // erase every other line
            versions[2] = everyOtherLine(versions[1]);
            versions[3] = versions[2].replace("a\n", "\n"); // change many places by one byte each
            versions[4] = "x\n"; // erase almost everything
            versions[5] = versions[0];
            versions[6] = ""; // empty text
            for (int i = 0; i < versions.length; i++) {
                Files.writeString(repo.resolve("f"), versions[i]);
                assertThat(TestHg.run(repo, "commit", "-A", "-q", "-m", "c" + i).rc()).isZero();
            }
            Path data = repo.resolve(".hg/store/data");
            Revlog r = Revlog.open(data.resolve("f.i"), data.resolve("f.d"));
            assertThat(r.count()).isEqualTo(versions.length);
            int deltas = 0;
            Revlog.TextCache cache = new Revlog.TextCache(1 << 24, 1 << 22);
            for (int i = 0; i < r.count(); i++) {
                assertThat(new String(r.rawText(i))).isEqualTo(versions[i]);
                assertThat(new String(r.rawTextCached(i, cache))).isEqualTo(versions[i]);
                assertThat(new String(r.rawPrefix(i, 1000))).isEqualTo(versions[i].substring(0, Math.min(1000, versions[i].length())));
                deltas += r.storedDelta(i) == null ? 0 : 1;
            }
            assertThat(deltas).as("delta 로 저장된 개정").isPositive();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static String everyOtherLine(String text) {
        StringBuilder out = new StringBuilder();
        String[] lines = text.split("\n");
        for (int i = 0; i < lines.length; i += 2) {
            out.append(lines[i]).append('\n');
        }
        return out.toString();
    }
}
