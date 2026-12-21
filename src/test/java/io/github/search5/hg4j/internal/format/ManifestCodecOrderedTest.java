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
package io.github.search5.hg4j.internal.format;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** S13 M-8: a manifest can be scanned ({@code forEachLine}) and written ({@code serializeOrdered}) without building a list of entry objects, with the same results as the existing {@code parse} and {@code serialize}. */
class ManifestCodecOrderedTest {
    private static String hex(Random r) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            sb.append("0123456789abcdef".charAt(r.nextInt(16)));
        }
        return sb.toString();
    }

    private static TreeMap<String, String[]> random(int n, long seed) {
        Random r = new Random(seed);
        TreeMap<String, String[]> m = new TreeMap<>();
        String[] flags = {"", "", "x", "l"};
        for (int i = 0; i < n; i++) {
            StringBuilder p = new StringBuilder();
            int parts = 1 + r.nextInt(3);
            for (int k = 0; k < parts; k++) {
                int len = 1 + r.nextInt(6);
                for (int c = 0; c < len; c++) {
                    // also mix in characters at or above 0x80 (byte order must equal character order)
                    p.append((char) (r.nextInt(5) == 0 ? 0x80 + r.nextInt(0x70) : 'a' + r.nextInt(26)));
                }
                if (k < parts - 1) {
                    p.append('/');
                }
            }
            m.put(p.toString(), new String[] {hex(r), flags[r.nextInt(flags.length)]});
        }
        return m;
    }

    @Test
    void 정렬된_항목에서_쓴_글은_serialize_와_같고_forEachLine_은_parse_와_같다() throws Exception {
        for (long seed = 1; seed <= 20; seed++) {
            TreeMap<String, String[]> m = random(200, seed);
            List<ManifestEntry> entries = new ArrayList<>();
            m.forEach((p, v) -> entries.add(new ManifestEntry(p.getBytes(StandardCharsets.ISO_8859_1), v[0], v[1])));
            byte[] expected = ManifestCodec.serialize(entries);
            byte[] ordered = ManifestCodec.serializeOrdered(m.size(), sink -> m.forEach((p, v) -> sink.line(p, v[0], v[1])));
            assertThat(ordered).isEqualTo(expected);
            List<ManifestEntry> parsed = ManifestCodec.parse(expected);
            List<String> seen = new ArrayList<>();
            ManifestCodec.forEachLine(expected, (t, ps, pe, ns, fe) -> seen.add(new String(t, ps, pe - ps, StandardCharsets.ISO_8859_1) + "\0"
                    + new String(t, ns, 40, StandardCharsets.ISO_8859_1) + new String(t, ns + 40, fe - ns - 40, StandardCharsets.ISO_8859_1)));
            assertThat(seen).hasSize(parsed.size());
            for (int i = 0; i < seen.size(); i++) {
                ManifestEntry e = parsed.get(i);
                assertThat(seen.get(i)).isEqualTo(new String(e.path(), StandardCharsets.ISO_8859_1) + "\0" + e.node() + e.flag());
            }
        }
    }

    @Test
    void 순서가_어긋난_항목이나_같은_경로는_거절한다() {
        String n = "0".repeat(40);
        assertThatThrownBy(() -> ManifestCodec.serializeOrdered(2, sink -> {
            sink.line("b", n, "");
            sink.line("a", n, "");
        })).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ManifestCodec.serializeOrdered(2, sink -> {
            sink.line("a", n, "");
            sink.line("a", n, "");
        })).isInstanceOf(IllegalStateException.class);
    }
}
