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

import io.github.search5.hg4j.internal.config.EffectiveConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Configuration overrides keep the order in which they were supplied (S03 2026-12-09 addendum). With an unordered map, 40 names could not come out in the supplied order by chance. */
class ConfigOverrideOrderTest {

    @Test
    void overridesKeepTheOrderTheyWereGiven() {
        HgEnvironment.Builder b = HgEnvironment.builder();
        List<String> given = new ArrayList<>();
        for (int i = 40; i > 0; i--) {
            given.add("pretxnclose.n" + i);
            b.configOverride("hooks", "pretxnclose.n" + i, "x");
        }
        Map<String, Map<String, String>> all = ((EffectiveConfig.OverrideSource) b.build()).configOverrides();
        assertThat(all.get("hooks").keySet()).containsExactlyElementsOf(given);
    }
}
