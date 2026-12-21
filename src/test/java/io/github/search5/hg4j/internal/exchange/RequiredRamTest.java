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
package io.github.search5.hg4j.internal.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** S08 R-85d: parsing of {@code REQUIREDRAM} values and the 66% physical-memory boundary (physical memory is injected). */
class RequiredRamTest {
    private static final long GIB = 1073741824L;

    @ParameterizedTest
    @CsvSource({"1073741824,708669603", "2147483648,1417339207", "4096000000,2703360000", "8589934592,5669356830",
        "16384000000,10813440000", "32356655104,21355392368"})
    void theLargestAcceptedByteCountIsSixtySixPercent(long physical, long largest) {
        assertThat(RequiredRam.allows(Long.toString(largest), physical)).isTrue();
        assertThat(RequiredRam.allows(Long.toString(largest + 1), physical)).isFalse();
        assertThat(RequiredRam.allows(largest + "B", physical)).isTrue();
        assertThat(RequiredRam.allows(largest + 1 + "B", physical)).isFalse();
    }

    @Test
    void acceptedShapes() {
        // S08 R-85d: decimal[.decimal] [unit], optionally surrounded by spaces and tabs
        for (String v : new String[] {"20M", "20m", "692060K", "0.66G", "675M", "675 M", "675  M", "675\tM", " 675M ",
            "708669603.9B", "1.5MB", "0", "00012", " 5 "}) {
            assertThat(RequiredRam.allows(v, GIB)).as(v).isTrue();
        }
    }

    @Test
    void droppedBecauseTooLarge() {
        for (String v : new String[] {"676M", "1.5GB", "708669604", "99999999999999999999999999"}) {
            assertThat(RequiredRam.allows(v, GIB)).as(v).isFalse();
        }
    }

    @Test
    void droppedBecauseUnreadable() {
        for (String v : new String[] {"", " ", "M", "B", "675M B", "20KiB", "1TB", "5BB", "infGB", "nan", "lots", "0.5", "1e3", "0x10",
            "_1M", "1_0M", "1_0", "+1", "-1", "-1G", "1E2M", "1e8B", ".5M", "5.M", "\n5M", "5M\u000b", "\u001c5", "\u0664", "1".repeat(5000)}) {
            assertThat(RequiredRam.allows(v, GIB)).as(v).isFalse();
        }
    }

    @Test
    void theLaterOfTwoKeysWinsAndTheNameIsUpperCaseOnly() {
        var e = ClonebundleManifest.parse("u REQUIREDRAM=999G REQUIREDRAM=1M requiredram=999G\n".getBytes()).get(0);
        assertThat(e.attributes().get("REQUIREDRAM")).isEqualTo("1M");
    }

    @Test
    void anAbsentValueOrUnknownMemoryDoesNotFilterReadableValues() {
        assertThat(RequiredRam.allows(null, GIB)).isTrue();
        assertThat(RequiredRam.allows("999G", 0)).isTrue();
        assertThat(RequiredRam.allows("lots", 0)).isFalse();
    }

    @Test
    void thePhysicalMemoryOfThisMachineIsKnown() {
        assertThat(RequiredRam.physicalMemory()).isPositive();
    }
}
