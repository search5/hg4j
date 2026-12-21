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

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** S16 M-3, M-6e: the supported regex syntax, the error list and byte-level matching (implementation tests derived from the spec text). */
class PyRegexTest {
    private static String b(String s) {
        return new String(s.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
    }

    private static boolean find(String re, String text) {
        Pattern p = PyRegex.compile(b(re));
        return PyRegex.matches(p, new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1), false,
            PyRegex.DEFAULT_STEP_LIMIT);
    }

    private static boolean findLatin(String re, String latin1Text) {
        return PyRegex.matches(PyRegex.compile(re), latin1Text, false, PyRegex.DEFAULT_STEP_LIMIT);
    }

    @Test
    void 오류여야_하는_입력은_모두_모양_오류다() {
        String[] bad = {"(", "[", "*", "a**", "a(?i)b", "(?u)a", "\\u00e9", "\\U00000041", "\\N{DIGIT ONE}", "(?P=zz)", "\\1",
            "(?<=a*)b", "x{2,1}", "\\", "\\q", "(?P<n>", "x{1,2}{3}", "[a-", "a)", "(?<=a|bc)d", "+a", "a|*", "(?(1)a|b)",
            "[z-a]", "\\xz", "(?P<1a>x)", "(?P<n>a)(?P<n>b)", "(a\\1)"};
        for (String p : bad) {
            assertThatThrownBy(() -> PyRegex.compile(b(p))).as(p).isInstanceOf(HgInputException.class);
        }
    }

    @Test
    void 받아야_하는_입력은_컴파일된다() {
        String[] ok = {"a*+", "(?P<n>a)(?P=n)?", "[[:alpha:]]", "(?>one)", "(?#c)x", "a{", "a{1", "{", "x{,2}", "x{2,}", "x{}",
            "(?i)a", "(?s)a", "(?m)a", "(?x) a", "(?a)a", "(?L)a", "(?i:a)", "(?-i:a)", "(?is)a(?i:b)", "(?<=ab)c", "(?<!a|b)c",
            "(?=a)", "(?!a)", "\\0", "\\012", "\\x41", "\\a\\f\\n\\r\\t\\v", "\\.", "[\\d\\w\\s]", "[]a]", "[^]a]", "[a-]", "\\Aa\\Z",
            "(a)\\1", "", "a++", "a?+", "a{2}+", "a*?"};
        for (String p : ok) {
            assertThat(PyRegex.compile(b(p))).as(p).isNotNull();
        }
    }

    @Test
    void POSIX_클래스는_없고_빈_패턴은_모든_것에_맞는다() {
        assertThat(find("[[:alpha:]]", "a]")).isTrue();
        assertThat(find("[[:alpha:]]", "b")).isFalse();
        assertThat(find("", "anything")).isTrue();
    }

    @Test
    void 줄_끝은_개행_하나이고_점은_개행_외_모든_바이트에_맞는다() {
        assertThat(findLatin("^q.$", "q\u0085")).isTrue();
        assertThat(findLatin("^q$", "q\u0085")).isFalse();
        assertThat(findLatin("q$", "q\u0085")).isFalse();
        assertThat(findLatin("a.b", "a\u000cb")).isTrue();
        assertThat(findLatin("a.b", "a\nb")).isFalse();
        assertThat(find("(?s)a.b", "a\nb")).isTrue();
        assertThat(find("one$", "one\ntwo\n")).isFalse();
        assertThat(find("two$", "one\ntwo\n")).isTrue();
        assertThat(find("two\n", "one\ntwo\n")).isTrue();
        assertThat(find("(?m)^two$", "one\ntwo\n")).isTrue();
        assertThat(find("(?m)^one$", "one\ntwo\n")).isTrue();
        assertThat(find("two\\Z", "one\ntwo\n")).isFalse();
        assertThat(find("two\\n\\Z", "one\ntwo\n")).isTrue();
        assertThat(find("\\Aone", "one\ntwo\n")).isTrue();
        assertThat(find("\\Atwo", "one\ntwo\n")).isFalse();
        assertThat(find("^two", "one\ntwo\n")).isFalse();
    }

    @Test
    void 낱말과_공백과_대소문자는_ASCII_만이다() {
        assertThat(findLatin("^a\\wb$", "aéb")).isFalse();
        assertThat(findLatin("^a\\Wb$", "aÉb")).isTrue();
        assertThat(findLatin("^a\\sb$", "a\u000bb")).isTrue();
        assertThat(findLatin("^a\\sb$", "a\u001cb")).isFalse();
        assertThat(findLatin("^a\\Sb$", "a\u001cb")).isTrue();
        assertThat(findLatin("(?i)é", "É")).isFalse();
        assertThat(find("(?i)HELLO", "hello")).isTrue();
        assertThat(find("(?i)(?-i:ONE)", "one")).isFalse();
        assertThat(find("(?i:ONE)", "one")).isTrue();
        assertThat(findLatin("\\bb\\b", "éyé")).isFalse();
        assertThat(findLatin("\\bb\\b", "ébé")).isTrue();
        assertThat(findLatin("\\Bb", "éb")).isFalse();
        assertThat(find("\\d", "x1")).isTrue();
    }

    @Test
    void 패턴_글은_UTF8_바이트로_대조한다() {
        assertThat(find("café", "café")).isTrue();
        assertThat(findLatin(b("café"), "café")).isFalse(); // does not match if the file holds the Latin-1 byte e9
        assertThat(findLatin("caf\\xe9", "café")).isTrue();
        assertThat(findLatin("caf\\xc3\\xa9", "cafÃ©")).isTrue();
    }

    @Test
    void 이름_있는_묶음과_뒤_보기와_원자_묶음() {
        assertThat(find("(?P<d>o)(?P=d)", "foo")).isTrue();
        assertThat(find("(?P<x_1>o)(?P=x_1)", "foo")).isTrue();
        assertThat(find("(o)\\1", "foo")).isTrue();
        assertThat(find("(?<=x)ne", "one")).isFalse();
        assertThat(find("(?<=o)ne", "one")).isTrue();
        assertThat(find("(?<=o)n", "one")).isTrue();
        assertThat(find("o(?=ne)", "one")).isTrue();
        assertThat(find("(?>one)", "one")).isTrue();
        assertThat(find("(?x) o n e", "one")).isTrue();
        assertThat(find("x{,2}y", "xxy")).isTrue();
        assertThat(find("l{2}", "hello")).isTrue();
        assertThat(find("a{", "a{")).isTrue();
        assertThat(find("0123456789{5}", "012345678999999")).isTrue();
    }

    @Test
    void 지나친_역추적은_자원_한도_오류로_끝난다() {
        Pattern p = PyRegex.compile("a*b");
        String text = "a".repeat(100_000);
        assertThatThrownBy(() -> PyRegex.matches(p, text, false, 1_000_000L))
            .isInstanceOfSatisfying(HgInputException.class, e -> assertThat(e.kind()).isEqualTo(HgInputException.Kind.RESOURCE));
    }
}
