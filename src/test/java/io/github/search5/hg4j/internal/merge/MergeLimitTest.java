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

import io.github.search5.hg4j.HgLimits;
import org.junit.jupiter.api.Test;

/** S13 M-5: the guaranteed size of one line-merge input is 128 MiB, equal to the default of the public limit. */
class MergeLimitTest {
    @Test
    void 보장_크기는_128MiB_이다() {
        assertThat(Files.MAX_TEXT).isEqualTo(128L << 20).isEqualTo(134_217_728L);
    }

    @Test
    void 공개_한도의_기본값과_같다() {
        assertThat(HgLimits.builder().build().mergeFileMaxBytes()).isEqualTo(Files.MAX_TEXT);
    }
}
