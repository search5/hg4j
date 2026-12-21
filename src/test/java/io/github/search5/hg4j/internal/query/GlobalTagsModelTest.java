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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Compares tag merging (S14 6.2 T-4, T-5) with a slow reference model that transcribes the spec's decision table and keeps the
 * history of previous values as a real list. The implementation compresses that history into a {@code value -> count} map, so for the
 * same input the value and the length and composition of the history must agree. This is an independent check on randomly
 * generated input.
 */
class GlobalTagsModelTest {
    /** Model of one tag name: its value (the last line) and the ordered history of previous values, duplicates included. */
    private record Model(String value, List<String> history) {}

    private static final String[] NODES = {"aa", "bb", "cc", "dd", "00", "ee", "ff"};
    private static final String[] NAMES = {"v1", "v2", "v3"};

    /** T-4: for each name the last line is the value and the earlier lines form the history of previous values. */
    private static Map<String, Model> readModel(List<String[]> lines) {
        Map<String, Model> out = new LinkedHashMap<>();
        for (String[] l : lines) {
            Model old = out.get(l[1]);
            List<String> hist = new ArrayList<>();
            if (old != null) {
                hist.addAll(old.history());
                hist.add(old.value());
            }
            out.put(l[1], new Model(l[0], hist));
        }
        return out;
    }

    /**
     * Line-by-line transcription of the four-row decision table of T-5. Equal values give that value. Otherwise: if the new value
     * is not "already known" (it does not appear among the history lines so far), the new value wins; if it is known but the
     * current value is not "known in reverse" (it does not appear among the new file's history lines), the current value wins;
     * if both hold, the side with more history lines wins, and the new value wins a tie. The merged history is all of the new
     * file's history lines followed by those of the history so far that the new file does not have, in their original order.
     */
    private static Map<String, Model> combineModel(Map<String, Model> acc, Map<String, Model> next) {
        Map<String, Model> out = new LinkedHashMap<>(acc);
        for (Map.Entry<String, Model> e : next.entrySet()) {
            Model fresh = e.getValue();
            Model now = acc.get(e.getKey());
            if (now == null) {
                out.put(e.getKey(), fresh);
                continue;
            }
            String value;
            if (now.value().equals(fresh.value())) {
                value = fresh.value();
            } else if (!now.history().contains(fresh.value())) {
                value = fresh.value();
            } else if (!fresh.history().contains(now.value())) {
                value = now.value();
            } else {
                value = now.history().size() > fresh.history().size() ? now.value() : fresh.value();
            }
            List<String> lines = new ArrayList<>(fresh.history());
            for (String old : now.history()) {
                if (!fresh.history().contains(old)) {
                    lines.add(old);
                }
            }
            out.put(e.getKey(), new Model(value, lines));
        }
        return out;
    }

    private static byte[] file(List<String[]> lines, Random r) {
        StringBuilder sb = new StringBuilder();
        for (String[] l : lines) {
            sb.append(l[0]).append(' ').append(l[1]);
            // line endings are a random mix of \n, \r\n and \r
            sb.append(switch (r.nextInt(3)) {
                case 0 -> "\n";
                case 1 -> "\r\n";
                default -> "\r";
            });
        }
        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    @Test
    void 무작위_파일_여러_개의_합치기가_명세_모형과_같다() throws IOException {
        Random r = new Random(20261204);
        for (int round = 0; round < 4000; round++) {
            int files = 1 + r.nextInt(4);
            Map<GlobalTags.Key, GlobalTags.Entry> acc = new LinkedHashMap<>();
            Map<String, Model> model = new LinkedHashMap<>();
            for (int f = 0; f < files; f++) {
                List<String[]> lines = new ArrayList<>();
                int n = r.nextInt(8);
                for (int i = 0; i < n; i++) {
                    lines.add(new String[] {NODES[r.nextInt(NODES.length)], NAMES[r.nextInt(NAMES.length)]});
                }
                byte[] bytes = file(lines, r);
                Map<GlobalTags.Key, GlobalTags.Entry> parsed = GlobalTags.readFile(o -> o.write(bytes), 1 << 20,
                        StandardCharsets.ISO_8859_1, () -> false, () -> new IOException("c"));
                acc = GlobalTags.combine(acc, parsed);
                model = combineModel(model, readModel(lines));
            }
            assertThat(acc).as("round " + round).hasSameSizeAs(model);
            for (Map.Entry<String, Model> e : model.entrySet()) {
                GlobalTags.Entry got = acc.get(new GlobalTags.Key(e.getKey().getBytes(StandardCharsets.ISO_8859_1)));
                assertThat(got).as("round " + round + " name " + e.getKey()).isNotNull();
                assertThat(hex(got.value())).as("round " + round + " name " + e.getKey()).isEqualTo(e.getValue().value());
                assertThat(got.historyLength()).isEqualTo(e.getValue().history().size());
                Map<String, Integer> counts = new HashMap<>();
                e.getValue().history().forEach(h -> counts.merge(h, 1, Integer::sum));
                Map<String, Integer> gotCounts = new HashMap<>();
                got.history().forEach((k, v) -> gotCounts.put(hex(k.getBytes(StandardCharsets.ISO_8859_1)), v));
                assertThat(gotCounts).as("round " + round + " name " + e.getKey()).isEqualTo(counts);
            }
        }
    }

    private static String hex(byte[] b) {
        return java.util.HexFormat.of().formatHex(b);
    }
}
