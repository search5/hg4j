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

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Boundaries of S16 M-6f ({@code set:} inside a quoted string) and the T-3 supplement (a 12-hour time without a colon is rejected). Expected values come from hg 7.2 observations and the spec text. */
class S16AuditRulesTest {
    private static final Map<String, byte[]> FILES = Map.of("bin", new byte[] {'a', 0}, "t.txt", new byte[] {'t', '\n'});

    private static final Filesets.Revision REVISION = new Filesets.Revision() {
        @Override
        public List<byte[]> paths() {
            return FILES.keySet().stream().sorted().map(p -> p.getBytes(StandardCharsets.US_ASCII)).toList();
        }

        @Override
        public String flag(byte[] path) {
            return "";
        }

        @Override
        public long size(byte[] path) {
            return FILES.get(new String(path, StandardCharsets.US_ASCII)).length;
        }

        @Override
        public InputStream open(byte[] path) {
            return new ByteArrayInputStream(FILES.get(new String(path, StandardCharsets.US_ASCII)));
        }

        @Override
        public String contentId(byte[] path) {
            return new String(path, StandardCharsets.US_ASCII);
        }

        @Override
        public byte[] copySource(byte[] path) {
            return null;
        }

        @Override
        public Filesets.Revision parent() {
            return this;
        }

        @Override
        public Filesets.Revision resolve(String name) {
            return this;
        }
    };

    private static List<String> match(String expression) {
        FileMatcher m = Filesets.matcher(expression, REVISION, null);
        return FILES.keySet().stream().sorted().filter(p -> m.matches(p.getBytes(StandardCharsets.US_ASCII))).toList();
    }

    @Test
    void aQuotedSetPatternIsEvaluatedAgain() {
        assertThat(match("'set:binary()'")).containsExactly("bin");
        assertThat(match("'set:not binary()' and t.txt")).containsExactly("t.txt");
        assertThat(match("revs(., 'set:binary()')")).containsExactly("bin");
        assertThatThrownBy(() -> match("'set:set:binary()'")).hasMessageContaining("pattern must be a string");
        assertThatThrownBy(() -> match("'set:zz()'")).hasMessageContaining("unknown identifier");
    }

    /** A 12-hour time without a colon is rejected as in hg 7.2; a 12-hour time with a colon and a 24-hour time without a colon are accepted. */
    @Test
    void aClockWithoutColonsDoesNotTakeTheTwelveHourForm() {
        for (String text : new String[] {"2006-12-06 0118pm", "2006-12-06T011829am", "2006-12-06 118pm"}) {
            assertThatThrownBy(() -> HgDates.parse(text, ZoneOffset.UTC, Instant.EPOCH)).as(text).isInstanceOf(HgInputException.class);
        }
        assertThat(HgDates.parse("2006-12-06 1:18pm", ZoneOffset.UTC, Instant.EPOCH))
                .isEqualTo(HgDates.parse("2006-12-06 13:18", ZoneOffset.UTC, Instant.EPOCH));
        assertThat(HgDates.parse("2006-12-06 131829", ZoneOffset.UTC, Instant.EPOCH))
                .isEqualTo(HgDates.parse("2006-12-06 13:18:29", ZoneOffset.UTC, Instant.EPOCH));
    }
}
