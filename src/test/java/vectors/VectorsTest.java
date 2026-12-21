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
package vectors;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Tests of {@link Vectors}: row counts and keys of reference files, a missing file, and the presence of all unit folders. */
class VectorsTest {
    @Test
    void S01_jsonl_의_종류별_줄_수() throws Exception {
        List<Map<String, Object>> rows = Vectors.jsonl("S01", "expected.jsonl.xz");
        assertThat(rows).hasSize(2304);
        assertThat(rows.stream().filter(r -> "path".equals(r.get("k"))).count()).isEqualTo(981);
        assertThat(rows.stream().filter(r -> "repo".equals(r.get("k"))).count()).isEqualTo(10);
    }

    @Test
    void S16_json_의_묶음_이름() throws Exception {
        Map<String, Object> d = Json.map(Vectors.json("S16", "expected.json.xz"));
        assertThat(d.keySet()).contains("paths", "delta", "dates", "decode", "filesets", "chunks");
        assertThat(Json.list(d.get("paths"))).hasSize(90);
    }

    @Test
    void 없는_파일은_오류() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> Vectors.file("S01", "none.xz"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 정답_폴더에는_16개_단위가_모두_있다() {
        for (int i = 1; i <= 16; i++) {
            assertThat(Vectors.dir().resolve(String.format("S%02d", i))).isDirectory();
        }
    }
}
