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
package io.github.search5.hg4j.internal.merge;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** 정답이 없는 줄 병합 규칙(구현 시험 항목): union 의 줄바꿈 넣기(H-5), 같은 줄 두 번(H-3), 표시 줄 끝과 라벨(T-6, T-7). */
class LineMergeRulesTest {
    private static String merge(String base, String ours, String theirs, boolean union, String la, String lb) {
        LineMerge.Result r = LineMerge.merge(base.getBytes(StandardCharsets.ISO_8859_1), ours.getBytes(StandardCharsets.ISO_8859_1),
                theirs.getBytes(StandardCharsets.ISO_8859_1), la.getBytes(StandardCharsets.UTF_8), lb.getBytes(StandardCharsets.UTF_8), union);
        return new String(r.text(), StandardCharsets.ISO_8859_1);
    }

    @Test
    void union_은_줄바꿈_없는_덩어리_사이에_줄바꿈을_넣는다() {
        assertThat(merge("one\n", "one\ntwo", "one\nthree\n", true, "Yours", "Theirs")).isEqualTo("one\ntwo\nthree\n");
    }

    @Test
    void union_은_같은_줄을_지우지_않고_양쪽_덩어리_전부를_이쪽_다음에_쓴다() {
        assertThat(merge("one\n", "one\nx\n", "one\nx\ny\n", true, "Yours", "Theirs")).isEqualTo("one\nx\nx\ny\n");
    }

    @Test
    void 충돌_표시의_줄_끝은_이쪽_첫_줄의_끝을_따르고_라벨이_비면_뒤따르는_공백도_없다() {
        assertThat(merge("a\r\n", "x\r\n", "y\r\n", false, "", "")).isEqualTo("<<<<<<<\r\nx\r\n=======\r\ny\r\n>>>>>>>\r\n");
        assertThat(merge("a\n", "x\n", "y\n", false, "A", "B")).isEqualTo("<<<<<<< A\nx\n=======\ny\n>>>>>>> B\n");
    }

    @Test
    void 줄_끝이_없는_마지막_줄에는_줄바꿈을_덧붙이지_않는다() {
        assertThat(merge("a\n", "x", "y", false, "A", "B")).isEqualTo("<<<<<<< A\nx=======\ny>>>>>>> B\n");
    }

    @Test
    void 맞닿은_두_변경은_충돌이고_한줄_떨어지면_깨끗하다() {
        assertThat(merge("1\n2\n3\n", "a\n2\n3\n", "1\nb\n3\n", false, "A", "B")).contains("<<<<<<<");
        assertThat(merge("1\n2\n3\n4\n", "a\n2\n3\n4\n", "1\n2\n3\nb\n", false, "A", "B")).isEqualTo("a\n2\n3\nb\n");
    }
}
