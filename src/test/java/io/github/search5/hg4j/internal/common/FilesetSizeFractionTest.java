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
package io.github.search5.hg4j.internal.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/**
 * S16 M-6c: a single decimal value with a unit selects the range up to just before the value with its last written digit incremented
 * by one, and a decimal without a unit is an error in any position. Expected values were observed from {@code hg files "set:size(...)"}
 * of hg 7.2.
 */
class FilesetSizeFractionTest {
    @Test
    void aSingleDecimalValueWithAUnitSelectsUpToTheNextLastDigit() {
        assertThat(Filesets.sizeRange(".5k")).containsExactly(512, 613);
        assertThat(Filesets.sizeRange("1.5k")).containsExactly(1536, 1637);
        assertThat(Filesets.sizeRange("1.50k")).containsExactly(1536, 1545);
        assertThat(Filesets.sizeRange("1.9k")).containsExactly(1945, 2047);
        assertThat(Filesets.sizeRange("1k")).containsExactly(1024, 2047);
        assertThat(Filesets.sizeRange("1000")).containsExactly(1000, 1000);
        assertThat(Filesets.sizeRange("1k - 1.5k")).containsExactly(1024, 1536);
        long[] bytes = Filesets.sizeRange("1.5b");
        assertThat(bytes[0]).isGreaterThan(bytes[1]);
    }

    @Test
    void aDecimalWithoutAUnitIsRefusedInEveryPosition() {
        for (String bad : new String[] {"1.0", "1.5", "> 1.5", "<= 2.5", "1.5 - 2", "1 - 2.5"}) {
            assertThatThrownBy(() -> Filesets.sizeRange(bad)).as(bad).isInstanceOf(HgInputException.class)
                    .hasMessageContaining("couldn't parse size");
        }
    }

    @Test
    void aHugeValueStaysHugeInsteadOfWrappingAround() {
        assertThat(Filesets.sizeRange("> 99999999999999999999g")[0]).isGreaterThan(1L << 62);
        assertThat(Filesets.sizeRange("99999999999999999999g")[0]).isGreaterThan(1L << 62);
    }
}
