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
package io.github.search5.hg4j.internal.lfs;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** S09 G-2, G-2a: a standin's content is data made by someone else, so it is used as a name only when the value, with leading and trailing ASCII whitespace stripped, is exactly {@code [0-9a-f]{40}}. */
class StandinTest {
    private static final String H = "7a250537ea5d6e60ef4ee358a60f6232381b9063";

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    @Test
    void acceptsTheNormalFormWithOrWithoutSurroundingAsciiWhitespace() {
        assertThat(Standin.hashOf(b(H + "\n"))).isEqualTo(H);
        assertThat(Standin.hashOf(b(H))).isEqualTo(H);
        assertThat(Standin.hashOf(b("  " + H + " \t\r\n"))).isEqualTo(H);
        assertThat(Standin.hashOf(b("\n" + H + "\n\n"))).isEqualTo(H);
    }

    @Test
    void rejectsEverythingElse() {
        assertThat(Standin.hashOf(b(""))).isNull();
        assertThat(Standin.hashOf(b("\n"))).isNull();
        assertThat(Standin.hashOf(b(H.toUpperCase() + "\n"))).isNull();
        assertThat(Standin.hashOf(b(H.substring(1) + "\n"))).isNull();
        assertThat(Standin.hashOf(b(H + "0\n"))).isNull();
        assertThat(Standin.hashOf(b("../../../outside/key\n"))).isNull();
        assertThat(Standin.hashOf(b("/etc/passwd\n"))).isNull();
        assertThat(Standin.hashOf(b("../requires\n"))).isNull();
        assertThat(Standin.hashOf(b(H.substring(0, 20) + " " + H.substring(20) + "\n"))).isNull();
        assertThat(Standin.hashOf(b(H + "\nsecond line\n"))).isNull();
        assertThat(Standin.hashOf(b(H.substring(0, 39) + "g"))).isNull();
        assertThat(Standin.hashOf(b("\0" + H))).isNull();
        assertThat(Standin.hashOf(b(" " + H))).isNull();
    }

    /**
     * Observed with {@code hg cat} on real hg 7.2 (R3b1-34, R3b2-22): space, tab, CR, LF, VT and FF are stripped on both sides
     * (NBSP is not); a missing trailing newline is accepted; text with two lines, a NUL, upper case or a BOM is not used as an
     * object name. hg even accepts 100,000 spaces after the 40 characters, but this library limits the part it reads to 256 bytes
     * as a safety bound against reading a huge foreign standin whole (the specification states no count limit).
     */
    @Test
    void shapesMatchTheObservedHgExceptTheReadLimit() {
        assertThat(Standin.hashOf(b(H))).isEqualTo(H);
        assertThat(Standin.hashOf(b("\t" + H + "\t\n"))).isEqualTo(H);
        assertThat(Standin.hashOf(b("\u000b" + H + "\u000c\n"))).isEqualTo(H);
        assertThat(Standin.hashOf(b(H + "\r\n"))).isEqualTo(H);
        assertThat(Standin.hashOf(b("\u00a0" + H + "\n"))).isNull();
        assertThat(Standin.hashOf(b(H + "\n" + H + "\n"))).isNull();
        assertThat(Standin.hashOf(b(H + "\0\n"))).isNull();
        assertThat(Standin.hashOf(b("\u00ef\u00bb\u00bf" + H + "\n"))).isNull();
        assertThat(Standin.hashOf(b(H + " ".repeat(216)))).as("40 + 216 = 256 바이트까지").isEqualTo(H);
        assertThat(Standin.hashOf(b(H + " ".repeat(217)))).as("257 바이트부터는 틀린 것").isNull();
    }

    @Test
    void pathHelpers() {
        assertThat(Standin.standinPath(b("a/b"))).isEqualTo(b(".hglf/a/b"));
        assertThat(Standin.isStandinPath(b(".hglf/a/b"))).isTrue();
        assertThat(Standin.isStandinPath(b(".hglf"))).isFalse();
        assertThat(Standin.isStandinPath(b("x/.hglf/a"))).isFalse();
        assertThat(Standin.largePath(b(".hglf/a/b"))).isEqualTo(b("a/b"));
    }
}
