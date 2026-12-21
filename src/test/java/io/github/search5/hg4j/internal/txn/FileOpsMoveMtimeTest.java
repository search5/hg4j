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
package io.github.search5.hg4j.internal.txn;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S02 C-3, the previously untested part: when the mtime second of the new version is <b>less than or equal to</b> that of the old version (not only the same second but also an earlier one),
 * the new file's mtime is raised to the old second + 1, independent of file size. A later new second is left alone, and nothing is touched when there is no file to change.
 */
class FileOpsMoveMtimeTest {
    private static long sec(Path p) throws Exception {
        return Files.getLastModifiedTime(p).to(TimeUnit.SECONDS);
    }

    private static Path file(Path dir, String name, String text, long epochSecond) throws Exception {
        Path p = Files.writeString(dir.resolve(name), text);
        Files.setLastModifiedTime(p, FileTime.from(epochSecond, TimeUnit.SECONDS));
        return p;
    }

    @Test
    void S02_C_3_새_초가_같거나_앞서면_이전_초_더하기_1초_크기가_달라도_같다() throws Exception {
        Path d = SafeFiles.newTempDir("s02c3");
        try {
            long old = 1_700_000_000L;
            // same second, same size
            Path to = file(d, "to1", "aaaa", old);
            Path from = file(d, "from1", "bbbb", old);
            FileOps.move(from, to);
            assertThat(sec(to)).isEqualTo(old + 1);
            assertThat(Files.readString(to)).isEqualTo("bbbb");
            // new second is earlier than the old one (the past), different size
            to = file(d, "to2", "a", old);
            from = file(d, "from2", "much longer text", old - 500);
            FileOps.move(from, to);
            assertThat(sec(to)).isEqualTo(old + 1);
            // same second, different size
            to = file(d, "to3", "a", old);
            from = file(d, "from3", "bb", old);
            FileOps.move(from, to);
            assertThat(sec(to)).isEqualTo(old + 1);
            // a later new second is left as is
            to = file(d, "to4", "a", old);
            from = file(d, "from4", "b", old + 30);
            FileOps.move(from, to);
            assertThat(sec(to)).isEqualTo(old + 30);
            // nothing is changed when there is no file to replace
            from = file(d, "from5", "b", old - 7);
            Path absent = d.resolve("absent");
            FileOps.move(from, absent);
            assertThat(sec(absent)).isEqualTo(old - 7);
            // even with back-to-back replacements the mtime advances by at least one second each time
            Path t = file(d, "t", "0", old);
            long prev = sec(t);
            for (int i = 0; i < 5; i++) {
                Path f = file(d, "f" + i, "x".repeat(i + 1), old - i * 10L);
                FileOps.move(f, t);
                assertThat(sec(t)).isGreaterThanOrEqualTo(prev + 1);
                prev = sec(t);
            }
        } finally {
            SafeFiles.deleteTree(d);
        }
    }
}
