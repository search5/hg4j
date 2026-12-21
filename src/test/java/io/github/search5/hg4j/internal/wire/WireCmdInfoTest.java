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
package io.github.search5.hg4j.internal.wire;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.server.WireCommands;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.Vectors;

/** The 38 recorded {@code cmdinfo} cases: the command-name decision (W-1) and the write classification (W-2) are wired to the public {@link WireCommands}. */
class WireCmdInfoTest {
    @Test
    void cmdinfoVectors() throws Exception {
        Map<String, Object> root = Json.map(Vectors.json("S05", "expected.json.xz"));
        List<String> bad = new ArrayList<>();
        List<Object> all = Json.list(root.get("cmdinfo"));
        for (Object o : all) {
            List<Object> row = Json.list(o);
            String name = Json.str(row.get(0));
            boolean known = Json.num(row.get(1)) == 1;
            boolean push = Json.num(row.get(2)) == 1;
            if (WireCommands.isKnownCommand(name) != known || WireCommands.requiresPush(name) != push) {
                bad.add(name);
            }
        }
        System.out.println("S05 cmdinfo: " + (all.size() - bad.size()) + " / " + all.size());
        assertThat(all).hasSize(38);
        assertThat(bad).isEmpty();
    }

    @Test
    void nullIsNotKnown() {
        assertThat(WireCommands.isKnownCommand(null)).isFalse();
    }
}
