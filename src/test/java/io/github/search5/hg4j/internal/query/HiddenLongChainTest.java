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
package io.github.search5.hg4j.internal.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.SafeFiles;
import vectors.Vectors;

/** S10 B-67h: a chain of 10,000 replacements is answered with the same message as hg, without a stack overflow and under -Xmx256m ({@code vectors/S10/hidden-chain.json}). */
@Tag("heavy")
class HiddenLongChainTest {
    private static final int LENGTH = 10000;
    private static final String HINT = "\n(use --hidden to access hidden revisions)";

    @Test
    void 긴_연쇄와_순환() throws Exception {
        assumeTrue(TestHg.available());
        var work = SafeFiles.newTempDir("hidchain");
        try {
            HiddenReplacementFixture f = new HiddenReplacementFixture(work.resolve("r"), LENGTH + 1);
            Map<String, Object> golden = Json.map(Vectors.json("S10", "hidden-chain.json"));
            for (int n : new int[] {1000, LENGTH}) {
                for (String kind : List.of("real", "real-reversed-order", "unknown-middle", "cycle")) {
                    f.clearMarkers();
                    List<String> path = new ArrayList<>();
                    for (int i = 1; i <= n + 1; i++) {
                        path.add(f.nodes[i]);
                    }
                    if (kind.equals("unknown-middle")) {
                        path = new ArrayList<>(List.of(f.nodes[1]));
                        for (int i = 1; i <= n; i++) {
                            path.add("ee" + String.format("%038x", i));
                        }
                        path.add(f.nodes[n + 1]);
                    }
                    for (int i = 0; i + 1 < path.size(); i++) {
                        int at = kind.equals("real-reversed-order") ? path.size() - 2 - i : i;
                        f.marker(path.get(at), List.of(path.get(at + 1)));
                    }
                    if (kind.equals("cycle")) {
                        f.marker(f.nodes[n + 1], List.of(f.nodes[1]));
                    }
                    RepoState st = f.state(Set.of(), Map.of());
                    String text = (String) Json.map(Json.list(golden.get(kind + "-" + n)).get(0)).get("text");
                    String want = text.replace("abort: ", "").replace("<last>", f.nodes[n + 1].substring(0, 12)) + HINT;
                    assertThat(HiddenText.message(st, 1, "1", false)).as(kind + "-" + n).isEqualTo(want);
                }
            }
            // A splitting chain, where each step adds one more replacement, is also answered within the same heap
            f.clearMarkers();
            for (int i = 1; i <= 3000; i++) {
                f.marker(f.nodes[i], List.of(f.nodes[LENGTH + 1 - i], f.nodes[i + 1]));
            }
            RepoState st = f.state(Set.of(), Map.of());
            assertThat(HiddenText.message(st, 1, "1", false)).isEqualTo("hidden revision '1' was split as: "
                    + f.nodes[LENGTH].substring(0, 12) + ", " + f.nodes[LENGTH - 1].substring(0, 12) + " and 2999 more" + HINT);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
