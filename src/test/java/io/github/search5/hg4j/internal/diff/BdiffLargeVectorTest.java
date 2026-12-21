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
package io.github.search5.hg4j.internal.diff;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.Vectors;

/** The ten {@code large/} reference cases of section 8 of the Bdiff spec (both sides of the 30000-line window, both sides of the popular-line limit, and a 33000-line random case): the block lists must match element by element. */
class BdiffLargeVectorTest {
    @Test
    void largeCases() throws Exception {
        Path dir = Vectors.dir().resolve("Bdiff").resolve("large");
        List<String> failures = new ArrayList<>();
        int total = 0;
        try (Stream<Path> s = Files.list(dir)) {
            for (Path j : (Iterable<Path>) s.filter(p -> p.toString().endsWith(".json")).sorted()::iterator) {
                String name = j.getFileName().toString().replace(".json", "");
                byte[] a = Files.readAllBytes(dir.resolve(name + ".a"));
                byte[] b = Files.readAllBytes(dir.resolve(name + ".b"));
                var obj = vectors.Json.map(vectors.Json.parse(Files.readString(j)));
                List<int[]> want = new ArrayList<>();
                for (Object o : (List<?>) obj.get("blocks")) {
                    List<?> t = (List<?>) o;
                    want.add(new int[] {((Number) t.get(0)).intValue(), ((Number) t.get(1)).intValue(), ((Number) t.get(2)).intValue(),
                        ((Number) t.get(3)).intValue()});
                }
                List<int[]> got = Bdiff.blocks(a, b);
                total++;
                boolean same = got.size() == want.size();
                for (int i = 0; same && i < got.size(); i++) {
                    same = java.util.Arrays.equals(got.get(i), want.get(i));
                }
                if (!same) {
                    failures.add(name);
                }
            }
        }
        assertThat(total).isEqualTo(10);
        assertThat(failures).isEmpty();
    }
}
