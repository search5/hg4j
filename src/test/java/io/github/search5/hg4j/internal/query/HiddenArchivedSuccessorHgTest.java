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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * The 12-character short node of a replacement revision that is archived (phase 32) or internal (phase 96): hg does not list such
 * a hidden revision among the replacements (it treats it like a node that is not in the repository) and lists it only when a
 * bookmark points at it and makes it visible. The default revision range always excludes archived and internal revisions, just
 * as it excludes secret ones (B-64). Compared against a real hg, so it needs hg and is tagged {@code slow}.
 */
@Tag("slow")
class HiddenArchivedSuccessorHgTest {
    private record Scene(String name, List<List<Integer>> markers, Set<Integer> special, int bookmark) {}

    private static Scene scene(String name, Set<Integer> special, int bookmark, int[]... markers) {
        return new Scene(name, Arrays.stream(markers).map(m -> Arrays.stream(m).boxed().toList()).toList(), special, bookmark);
    }

    private static final List<Scene> SCENES = List.of(
            scene("rewritten", Set.of(2), 0, new int[] {1, 2}),
            scene("split-last", Set.of(3), 0, new int[] {1, 2, 3}),
            scene("split-first", Set.of(2), 0, new int[] {1, 2, 3}),
            scene("split-two", Set.of(2, 3), 0, new int[] {1, 2, 3, 4}),
            scene("split-more", Set.of(2), 0, new int[] {1, 2, 3, 4, 5}),
            scene("diverged-one", Set.of(3), 0, new int[] {1, 2}, new int[] {1, 3}),
            scene("diverged-both", Set.of(2, 3), 0, new int[] {1, 2}, new int[] {1, 3}),
            scene("diverged-left", Set.of(2), 0, new int[] {1, 2}, new int[] {1, 3}, new int[] {1, 4}),
            scene("chain-through", Set.of(2), 0, new int[] {1, 2}, new int[] {2, 3}),
            scene("chain-end", Set.of(3), 0, new int[] {1, 2}, new int[] {2, 3}),
            scene("bookmarked", Set.of(2), 2, new int[] {1, 2}),
            scene("bookmarked-diverged", Set.of(2), 2, new int[] {1, 2}, new int[] {1, 3}));

    @Test
    void archived_와_internal_대체는_hg_처럼_적지_않는다() throws Exception {
        assumeTrue(TestHg.available());
        var work = SafeFiles.newTempDir("hidarch");
        try {
            HiddenReplacementFixture f = new HiddenReplacementFixture(work.resolve("r"), 5);
            Path hg = f.repo.resolve(".hg");
            List<String> wrong = new ArrayList<>();
            for (int phase : new int[] {32, 96}) {
                if (phase == 96) {
                    Files.writeString(hg.resolve("requires"), Files.readString(hg.resolve("requires")) + "internal-phase-2\n");
                }
                for (Scene s : SCENES) {
                    f.clearMarkers();
                    for (List<Integer> m : s.markers()) {
                        f.marker(f.nodes[m.get(0)], m.stream().skip(1).map(r -> f.nodes[r]).toList());
                    }
                    if (s.bookmark() > 0) {
                        Files.write(hg.resolve("bookmarks"), (f.nodes[s.bookmark()] + " m\n").getBytes(StandardCharsets.US_ASCII));
                    } else {
                        Files.deleteIfExists(hg.resolve("bookmarks"));
                    }
                    RepoState st = f.state(Set.of(), s.special().stream().collect(Collectors.toMap(r -> r, r -> phase)));
                    TestHg.Out o = TestHg.run(f.repo, "log", "-r", "1");
                    assertThat(o.rc()).as(o.out()).isEqualTo(255);
                    String want = o.out().lines().filter(l -> !l.startsWith("\"obsolete\"")).collect(Collectors.joining("\n"))
                            .replace("abort: ", "");
                    String got = HiddenText.message(st, 1, "1", true);
                    if (!want.equals(got)) {
                        wrong.add(s.name() + " " + phase + ": " + got + " / " + want);
                    }
                    String served = HiddenText.message(st, 1, "1", false);
                    for (int r : s.special()) {
                        if (served.contains(f.nodes[r].substring(0, 12))) {
                            wrong.add(s.name() + " " + phase + " 기본 범위가 " + r + " 를 적음: " + served);
                        }
                    }
                }
            }
            assertThat(wrong).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
