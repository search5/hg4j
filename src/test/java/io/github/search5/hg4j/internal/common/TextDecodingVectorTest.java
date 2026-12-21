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

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.Hex;
import vectors.Json;

/** S16 2.2: the 120 reference decode cases, the 5 rawtext cases and the implementation tests for E-5 (U-S16-3 A). */
class TextDecodingVectorTest {
    private static Charset defaultFallback() {
        return TextDecoding.fallbackCharset(null, w -> {
            throw new AssertionError("경고가 나오면 안 됨: " + w);
        });
    }

    @Test
    void 정답_decode_120건() throws Exception {
        List<String> wrong = new ArrayList<>();
        List<Object> rows = S16Expected.list("decode");
        for (Object o : rows) {
            Map<String, Object> c = Json.map(o);
            String got = TextDecoding.decode(Hex.decode(Json.str(c.get("in"))), defaultFallback());
            String gotHex = Hex.encode(got.getBytes(StandardCharsets.UTF_8));
            if (!gotHex.equals(Json.str(c.get("utf8")))) {
                wrong.add(Json.str(c.get("in")) + " 기대 " + c.get("utf8") + " 실제 " + gotHex);
            }
        }
        assertThat(rows).hasSize(120);
        assertThat(wrong).isEmpty();
    }

    @Test
    void 정답_rawtext_UTF8_아닌_changeset_의_사용자_branch_설명() throws Exception {
        Map<String, Object> raw = S16Expected.map("rawtext");
        List<Object> rows = Json.list(raw.get("changesets"));
        for (Object o : rows) {
            Map<String, Object> c = Json.map(o);
            Map<String, Object> stored = Json.map(c.get("stored"));
            Map<String, Object> shown = Json.map(c.get("shown_utf8"));
            for (String k : new String[] {"author", "branch", "desc"}) {
                String got = Hex.encode(TextDecoding.decode(Hex.decode(Json.str(stored.get(k))), defaultFallback())
                    .getBytes(StandardCharsets.UTF_8));
                assertThat(got).as("rev %s %s", c.get("rev"), k).isEqualTo(Json.str(shown.get(k)));
            }
        }
        assertThat(rows).hasSize(5);
    }

    @Test
    void 푼_수_없는_문자_집합이면_값_전체를_ISO_8859_1_로_풀고_U_FFFD_가_없다() {
        List<String> warnings = new ArrayList<>();
        byte[] b1 = {'x', (byte) 0xb1, 'y'};
        for (String name : new String[] {"utf-8", "us-ascii", "ascii", "UTF8"}) {
            Charset cs = TextDecoding.fallbackCharset(name, warnings::add);
            String s = TextDecoding.decode(b1, cs);
            assertThat(s).as(name).isEqualTo("x±y");
            assertThat(s).doesNotContain("�");
        }
        assertThat(warnings).isEmpty();
        // two different bytes that cannot be mapped decode to different strings
        Charset ascii = TextDecoding.fallbackCharset("ascii", warnings::add);
        assertThat(TextDecoding.decode(new byte[] {(byte) 0xb1}, ascii))
            .isNotEqualTo(TextDecoding.decode(new byte[] {(byte) 0xb2}, ascii));
    }

    @Test
    void 설정을_따르는_문자_집합은_값_전체에_적용한다() {
        List<String> warnings = new ArrayList<>();
        assertThat(TextDecoding.decode(new byte[] {'b', 'r', (byte) 0xb1}, TextDecoding.fallbackCharset("iso-8859-2", warnings::add)))
            .isEqualTo("brą");
        assertThat(TextDecoding.decode(new byte[] {'b', 'r', (byte) 0xb1}, TextDecoding.fallbackCharset("cp1252", warnings::add)))
            .isEqualTo("br±");
        assertThat(TextDecoding.decode(new byte[] {(byte) 0xb1}, TextDecoding.fallbackCharset("shift_jis", warnings::add)))
            .isEqualTo("ｱ");
        assertThat(TextDecoding.decode(new byte[] {'a', (byte) 0xc3, (byte) 0xa9}, TextDecoding.fallbackCharset("iso-8859-2", warnings::add)))
            .isEqualTo("aé");
        assertThat(warnings).isEmpty();
    }

    @Test
    void 모르는_이름의_설정은_기본값과_경고_한_줄이다() {
        List<String> warnings = new ArrayList<>();
        Charset cs = TextDecoding.fallbackCharset("no-such-charset", warnings::add);
        assertThat(cs).isEqualTo(StandardCharsets.ISO_8859_1);
        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0)).doesNotContain("\n");
    }

    @Test
    void 짝_없는_surrogate_와_overlong_과_U110000_이상은_UTF8_이_아니다() {
        Charset cs = defaultFallback();
        assertThat(TextDecoding.decode(new byte[] {(byte) 0xed, (byte) 0xa0, (byte) 0x80}, cs)).isEqualTo("í \u0080");
        assertThat(TextDecoding.decode(new byte[] {(byte) 0xc0, (byte) 0xaf}, cs)).isEqualTo("À¯");
        assertThat(TextDecoding.decode(new byte[] {(byte) 0xf4, (byte) 0x90, (byte) 0x80, (byte) 0x80}, cs))
            .isEqualTo("ô\u0090\u0080\u0080");
        assertThat(TextDecoding.decode(new byte[] {(byte) 0xef, (byte) 0xbb, (byte) 0xbf, 'a'}, cs)).isEqualTo("﻿a");
    }
}
