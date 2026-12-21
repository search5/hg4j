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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Tests of the minimal {@link Json} parser: value kinds, escapes and surrogate pairs, large integers, JSON Lines and rejection of malformed input. */
class JsonTest {
    @Test
    void 값의_종류를_읽는다() {
        Object v = Json.parse("{\"a\": [1, -2, 3.5, true, false, null, \"x\"], \"b\": {}, \"c\": []}");
        Map<String, Object> m = Json.map(v);
        assertThat(m.keySet()).containsExactly("a", "b", "c");
        List<Object> a = Json.list(m.get("a"));
        assertThat(a).containsExactly(1L, -2L, 3.5, true, false, null, "x");
        assertThat(Json.map(m.get("b"))).isEmpty();
        assertThat(Json.list(m.get("c"))).isEmpty();
    }

    @Test
    void 이스케이프와_짝_문자를_읽는다() {
        assertThat(Json.parse("\"a\\n\\t\\\"\\\\\\/\\u00e9\\ud83d\\ude00\"")).isEqualTo("a\n\t\"\\/\u00e9\uD83D\uDE00");
    }

    @Test
    void 큰_정수는_Long_으로_읽는다() {
        assertThat(Json.parse("9007199254740993")).isEqualTo(9007199254740993L);
    }

    @Test
    void 줄마다_읽는다() {
        assertThat(Json.parseLines("{\"k\":1}\n\n{\"k\":2}\n")).hasSize(2);
    }

    @Test
    void 잘못된_입력은_거절한다() {
        for (String bad : List.of("", "{", "[1,", "{\"a\" 1}", "[1 2]", "\"abc", "tru", "{\"a\":1} x", "\"\\q\"")) {
            assertThatThrownBy(() -> Json.parse(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
