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
package io.github.search5.hg4j;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

/** {@code HgCursor.empty()}, {@code HgCursor.of(List)} 와 {@code HgProgressMonitor.NONE}. */
class HgCursorAdaptersTest {
    @Test
    void emptyCursorFollowsTheCursorContract() {
        HgCursor<String> c = HgCursor.empty();
        assertThat(c.iterator().hasNext()).isFalse();
        assertThatThrownBy(c::iterator).isInstanceOf(IllegalStateException.class);
        c.close();
        c.close();
        assertThat(HgCursor.<String>empty().toBoundedList(5)).isEmpty();
    }

    @Test
    void ofCursorYieldsTheItemsOnceAndStopsAfterClose() {
        List<String> src = new java.util.ArrayList<>(List.of("a", "b", "c"));
        HgCursor<String> c = HgCursor.of(src);
        src.clear();
        assertThat(c.toBoundedList(2)).containsExactly("a", "b");
        c.close();
        assertThat(HgCursor.of(List.of(1, 2, 3)).toBoundedList(10)).containsExactly(1, 2, 3);
        HgCursor<Integer> closed = HgCursor.of(List.of(1));
        closed.close();
        assertThat(closed.iterator().hasNext()).isFalse();
    }

    @Test
    void noneMonitorNeverCancelsAndIgnoresProgress() {
        HgProgressMonitor m = HgProgressMonitor.NONE;
        m.beginTask("t", 10);
        m.update(3);
        m.endTask();
        assertThat(m.isCancelled()).isFalse();
    }

    /** BundleSpec 은 값이다: 같은 글은 같고 해시와 글이 안정적이다(결과 record 의 equals 와 로그가 쓴다). */
    @Test
    void bundleSpecIsAValue() throws Exception {
        var a = io.github.search5.hg4j.transport.BundleSpec.of(io.github.search5.hg4j.transport.BundleCompression.GZIP, 2);
        var b = io.github.search5.hg4j.transport.BundleSpec.parse("gzip-v2");
        assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
        assertThat(a.toString()).isEqualTo("gzip-v2");
        assertThat(a).isNotEqualTo(io.github.search5.hg4j.transport.BundleSpec.parse("none-v2"));
    }
}
