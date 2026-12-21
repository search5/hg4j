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
package io.github.search5.hg4j.internal.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** Reading rules for quoted string literals in filesets. Expected values were observed from {@code hg debugfileset --show-stage parsed} in the standard hg 7.2 and in the Rust 7.2.4 build, which agree. */
class FilesetStringLiteralTest {
    private static String v(String lit) {
        boolean raw = lit.startsWith("r");
        FilesetStringLiteral.Result r = FilesetStringLiteral.read(lit, raw ? 1 : 0, raw);
        assertThat(r.end()).as(lit).isEqualTo(lit.length());
        return r.value();
    }

    @Test
    void escapesLikeTheRealHg() {
        assertThat(v("\"\\x70\"")).isEqualTo("p");
        assertThat(v("\"\\160\"")).isEqualTo("p");
        assertThat(v("\"\\0\"")).isEqualTo("\0");
        assertThat(v("\"\\00\"")).isEqualTo("\0");
        assertThat(v("\"\\1\"")).isEqualTo("\u0001");
        assertThat(v("\"\\18\"")).isEqualTo("\u00018");
        assertThat(v("\"\\777\"")).isEqualTo("\u00ff");
        assertThat(v("\"\\n\\t\\r\\a\\b\\f\\v\"")).isEqualTo("\n\t\r\u0007\b\f\u000b");
        assertThat(v("\"\\\\\"")).isEqualTo("\\");
        assertThat(v("'\\''")).isEqualTo("'");
        assertThat(v("\"\\\"\"")).isEqualTo("\"");
        assertThat(v("'\\\"'")).isEqualTo("\"");
        assertThat(v("\"a\\\nb\"")).isEqualTo("ab");
    }

    @Test
    void unknownEscapesKeepTheBackslash() {
        for (String e : new String[] {"X70", "u0070", "U00000070", "N{LATIN SMALL LETTER P}", "z", "/", "?", "8", " ", ".*"}) {
            assertThat(v("\"\\" + e + "\"")).as(e).isEqualTo("\\" + e);
        }
    }

    @Test
    void rawKeepsBackslashAndLetter() {
        assertThat(v("r\"\\x70\"")).isEqualTo("\\x70");
        assertThat(v("r\"\\\"\"")).isEqualTo("\\\"");
        assertThat(v("r'\\x70'")).isEqualTo("\\x70");
    }

    @Test
    void badHexEscapeIsAnErrorAndUnterminatedHasNoEnd() {
        assertThatThrownBy(() -> FilesetStringLiteral.read("\"\\x7\"", 0, false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FilesetStringLiteral.read("\"\\xZZ\"", 0, false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FilesetStringLiteral.read("\"\\x7g\"", 0, false)).isInstanceOf(IllegalArgumentException.class);
        assertThat(FilesetStringLiteral.read("\"abc", 0, false).end()).isEqualTo(-1);
        assertThat(FilesetStringLiteral.read("\"abc\\\"", 0, false).end()).isEqualTo(-1);
    }
}
