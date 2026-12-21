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

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** Physical-memory fallback used on operating systems without {@code /proc}. */
class RequiredRamFallbackTest {
    @Test
    void withoutMeminfoTheJdkAnswers() {
        assertThat(RequiredRam.physicalMemory(Path.of("/nonexistent/meminfo"))).isPositive()
                .isLessThanOrEqualTo(RequiredRam.physicalMemory(Path.of("/proc/meminfo")));
    }
}
