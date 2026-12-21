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
package io.github.search5.hg4j.internal.diff;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * S11 DF-32 (라15402): 결과 크기 상한을 넘는 hunk 는 힙에 모으지 않고 상한을 넘는 순간 멈춘다. 상한 안이면 상한이 없을 때와 같은
 * 결과이고, 바이트 상한과 줄 수 상한 중 먼저 넘는 쪽을 알린다.
 */
class UnifiedDiffResultCapTest {
    private static byte[] lines(String prefix, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append(prefix).append(i).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    @Test
    void withinTheCapTheResultEqualsTheUncappedOne() {
        byte[] a = lines("a", 100);
        byte[] b = lines("b", 100);
        var o = UnifiedDiff.Options.plain(3);
        var plain = UnifiedDiff.diff(a, b, o);
        var capped = UnifiedDiff.diff(a, b, o, 1L << 30, 1L << 30);
        assertThat(capped.added()).isEqualTo(plain.added());
        assertThat(capped.removed()).isEqualTo(plain.removed());
        assertThat(capped.hunks()).hasSameSizeAs(plain.hunks());
    }

    @Test
    void stopsWhenTheByteCapIsPassed() {
        byte[] a = lines("a", 1000);
        byte[] b = lines("b", 1000);
        assertThatThrownBy(() -> UnifiedDiff.diff(a, b, UnifiedDiff.Options.plain(3), 500, Long.MAX_VALUE))
                .isInstanceOfSatisfying(UnifiedDiff.ResultCapExceeded.class, e -> assertThat(e.bytes()).isTrue());
    }

    @Test
    void stopsWhenTheLineCapIsPassedAndTheByteCapIsNot() {
        byte[] a = lines("a", 1000);
        byte[] b = lines("b", 1000);
        assertThatThrownBy(() -> UnifiedDiff.diff(a, b, UnifiedDiff.Options.plain(3), Long.MAX_VALUE, 10))
                .isInstanceOfSatisfying(UnifiedDiff.ResultCapExceeded.class, e -> assertThat(e.bytes()).isFalse());
    }

    @Test
    void theCapCountsExactlyTheLinesAndBytesOfTheResult() {
        byte[] a = "x\ny\n".getBytes(StandardCharsets.ISO_8859_1);
        byte[] b = "x\nz\n".getBytes(StandardCharsets.ISO_8859_1);
        var r = UnifiedDiff.diff(a, b, UnifiedDiff.Options.plain(1));
        long n = r.hunks().stream().mapToLong(h -> h.lines().size()).sum();
        long by = r.hunks().stream().flatMap(h -> h.lines().stream()).mapToLong(l -> l.content().length).sum();
        UnifiedDiff.diff(a, b, UnifiedDiff.Options.plain(1), by, n); // 딱 맞으면 통과
        assertThatThrownBy(() -> UnifiedDiff.diff(a, b, UnifiedDiff.Options.plain(1), by - 1, n))
                .isInstanceOf(UnifiedDiff.ResultCapExceeded.class);
        assertThatThrownBy(() -> UnifiedDiff.diff(a, b, UnifiedDiff.Options.plain(1), by, n - 1))
                .isInstanceOf(UnifiedDiff.ResultCapExceeded.class);
    }
}
