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
package io.github.search5.hg4j.internal.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Checks the boundary inputs of S03 C-19a (a table taken from the reference answers) and the kinds of separators (tab, vertical tab, form feed) directly. */
class ConfigListBoundaryTest {
    private static List<String> parse(String raw) {
        return ConfigValues.parseList(raw);
    }

    @Test
    void leadingTabGivesOneEmptyWordAndOtherLeadingSeparatorsVanish() {
        assertThat(parse("\t")).containsExactly("");
        assertThat(parse(", \t")).containsExactly("");
        assertThat(parse("\t,,a,é")).containsExactly("", "a", "é");
        assertThat(parse(" \t\t\né")).containsExactly("", "é");
        assertThat(parse("\t\n\"*")).containsExactly("", "\"*");
        assertThat(parse(" ,a,, ")).containsExactly("a");
        assertThat(parse("")).isEmpty();
        assertThat(parse(",")).isEmpty();
    }

    @Test
    void verticalTabAndFormFeedSeparateWordsLikeTab() {
        assertThat(parse("a\u000bb")).containsExactly("a", "b");
        assertThat(parse("a\fb\tc")).containsExactly("a", "b", "c");
        assertThat(parse("ab\u000b\f")).containsExactly("ab");
        assertThat(parse("\u000ba")).containsExactly("", "a");
    }

    @Test
    void quotedWordsKeepSeparatorsAndUnescape() {
        assertThat(parse("\"John Doe, PhD\", brian, betty")).containsExactly("John Doe, PhD", "brian", "betty");
        assertThat(parse("\" b\t\"")).containsExactly(" b\t");
        assertThat(parse("\"a\\\"b\"")).containsExactly("a\"b");
        assertThat(parse("\"a\\\"\\\"b\"")).containsExactly("a\"\"b");
        assertThat(parse("foo\"bar baz\"")).containsExactly("foo\"bar", "baz\"");
        assertThat(parse("\\\"a b\\\"")).containsExactly("\"a", "b\"");
        assertThat(parse("\\")).containsExactly("\\");
    }

    @Test
    void unclosedQuoteBecomesLiteralAndRestIsSplitAgain() {
        assertThat(parse("\"a")).containsExactly("\"a");
        assertThat(parse("\"")).containsExactly("\"");
        assertThat(parse("\"\n")).containsExactly("\"");
        assertThat(parse("\"bb\n,\n")).containsExactly("\"bb");
        assertThat(parse("\" *\\\"")).containsExactly("\"", "*\"");
        assertThat(parse("\"a b")).containsExactly("\"a", "b");
    }

    @Test
    void textAfterClosingQuoteStartsNewWord() {
        assertThat(parse("\"a\" \"b\"c")).containsExactly("a", "b", "c");
        assertThat(parse("\"é\"*\\b\" b\t\\ ")).containsExactly("é", "*\\b\"", "b", "\\");
        assertThat(parse("\"*a\"*,a")).containsExactly("*a", "*", "a");
        assertThat(parse("\"a\" \"")).containsExactly("a\"");
        assertThat(parse("\"a\"\tb")).containsExactly("a", "", "b");
    }

    @Test
    void emptyQuotePairMakesOneEmptyWordAndSwallowsFollowingSeparators() {
        assertThat(parse("\"\",a")).containsExactly("", "a");
        assertThat(parse("\"\"\t a")).containsExactly("", "a");
    }
}
