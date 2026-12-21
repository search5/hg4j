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
 * S02 C-3 의 시험 없던 부분(2026-12-06 SP-i 정정): 새 판의 mtime 초가 이전 판의 mtime 초 <b>이하</b>이면(같은 초뿐 아니라 앞선 경우도) 새 파일의
 * mtime 을 이전 초 + 1초로 올리고 파일 크기와 무관하다. 새 초가 더 늦으면 그대로 둔다. 바꿀 파일이 없으면 건드리지 않는다.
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
            // 같은 초, 같은 크기
            Path to = file(d, "to1", "aaaa", old);
            Path from = file(d, "from1", "bbbb", old);
            FileOps.move(from, to);
            assertThat(sec(to)).isEqualTo(old + 1);
            assertThat(Files.readString(to)).isEqualTo("bbbb");
            // 새 초가 이전보다 앞섬(과거), 크기 다름
            to = file(d, "to2", "a", old);
            from = file(d, "from2", "much longer text", old - 500);
            FileOps.move(from, to);
            assertThat(sec(to)).isEqualTo(old + 1);
            // 같은 초, 크기 다름
            to = file(d, "to3", "a", old);
            from = file(d, "from3", "bb", old);
            FileOps.move(from, to);
            assertThat(sec(to)).isEqualTo(old + 1);
            // 새 초가 이전보다 늦으면 그대로
            to = file(d, "to4", "a", old);
            from = file(d, "from4", "b", old + 30);
            FileOps.move(from, to);
            assertThat(sec(to)).isEqualTo(old + 30);
            // 바꿀 파일이 없으면 그대로
            from = file(d, "from5", "b", old - 7);
            Path absent = d.resolve("absent");
            FileOps.move(from, absent);
            assertThat(sec(absent)).isEqualTo(old - 7);
            // 연달아 교체해도 매번 1초 이상 늘어난다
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
