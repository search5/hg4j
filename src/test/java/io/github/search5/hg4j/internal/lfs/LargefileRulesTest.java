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
package io.github.search5.hg4j.internal.lfs;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/** S09 G-13: whether a file newly added to a largefiles repository becomes a largefile, using values observed from both hg builds. */
class LargefileRulesTest {
    private static final long MIB = 1L << 20;

    private static boolean large(LargefileRules r, String path, long size) {
        return r.isLarge(path.getBytes(StandardCharsets.UTF_8), size);
    }

    @Test
    void minSizeBoundaryIsInclusiveAndInMiB() {
        LargefileRules r = LargefileRules.of(List.of(), 10);
        assertThat(large(r, "f", 10 * MIB)).isTrue();
        assertThat(large(r, "f", 10 * MIB - 1)).isFalse();
        assertThat(large(r, "f", 11 * MIB)).isTrue();
        assertThat(large(LargefileRules.of(List.of(), 1), "f", MIB)).isTrue();
    }

    @Test
    void globWithoutKindIsAnchoredAtRoot() {
        LargefileRules r = LargefileRules.of(List.of("*.jpg", "library.zip", "content/audio/*", "glob:*.gif"), 10);
        assertThat(large(r, "a.jpg", 1)).isTrue();
        assertThat(large(r, "sub/b.jpg", 1)).isFalse();
        assertThat(large(r, "library.zip", 1)).isTrue();
        assertThat(large(r, "sub/library.zip", 1)).isFalse();
        assertThat(large(r, "content/audio/x", 1)).isTrue();
        assertThat(large(r, "content/audio/deep/y", 1)).isFalse();
        assertThat(large(r, "a.gif", 1)).isTrue();
        assertThat(large(r, "sub/a.gif", 1)).isFalse();
    }

    @Test
    void regexMatchesAtAnyDepth() {
        LargefileRules r = LargefileRules.of(List.of("re:.*\\.(png|bmp)$"), 10);
        assertThat(large(r, "a.png", 1)).isTrue();
        assertThat(large(r, "x/y/z.bmp", 1)).isTrue();
        assertThat(large(r, "x/y/z.bmp.txt", 1)).isFalse();
    }

    @Test
    void patternOrSizeEitherOneMakesItLarge() {
        LargefileRules r = LargefileRules.of(List.of("*.jpg"), 10);
        assertThat(large(r, "plain.txt", 1)).isFalse();
        assertThat(large(r, "plain.txt", 10 * MIB)).isTrue();
        assertThat(large(r, "tiny.jpg", 0)).isTrue();
    }
}
