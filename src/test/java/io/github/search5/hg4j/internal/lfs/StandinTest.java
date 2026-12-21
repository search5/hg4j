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

/** S09 G-2, G-2a: standin 의 내용은 남이 만든 데이터이므로 앞뒤 ASCII 공백을 뗀 값이 정확히 {@code [0-9a-f]{40}} 일 때만 이름으로 쓴다. */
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
     * 실제 hg 7.2 의 {@code hg cat} 관찰(R3b1-34, R3b2-22): 앞뒤 공백으로 스페이스, 탭, CR, LF, VT, FF 를 떼고(NBSP 는 아님),
     * 줄바꿈이 없어도 받으며, 두 줄, NUL, 대문자, BOM 이 든 글은 객체 이름으로 쓰지 않는다. hg 는 40자 뒤 공백 10만 개도 받지만 이
     * 라이브러리는 읽는 앞부분을 256바이트로 한정한다(남이 만든 큰 standin 을 통째로 읽지 않으려는 안전 한도, 명세는 개수 제한 없음이라
     * 적어 정정 후보).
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
