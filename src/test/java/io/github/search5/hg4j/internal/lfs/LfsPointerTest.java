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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import vectors.Hex;
import vectors.Vectors;

/** S09 section 4.1 pointer text (L-7 to L-10, L-8a): the 31 {@code pointers} cases of the reference {@code local.json.xz} plus rule tests. */
class LfsPointerTest {
    private static final String A64 = "a".repeat(64);
    private static final String HEAD = "version https://git-lfs.github.com/spec/v1\n";

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> vectors() throws Exception {
        return (List<Map<String, Object>>) ((Map<String, Object>) Vectors.json("S09", "local.json.xz")).get("pointers");
    }

    @Test
    void parseAndWriteMatchVectors() throws Exception {
        List<String> fails = new ArrayList<>();
        int n = 0;
        for (Map<String, Object> p : vectors()) {
            n++;
            byte[] text = Hex.decode((String) p.get("text"));
            if (Boolean.TRUE.equals(p.get("error"))) {
                try {
                    LfsPointer.parse(text);
                    fails.add("#" + n + " 오류여야 하는데 받아들임");
                } catch (PointerFormatException e) {
                    // expected rejection
                }
                continue;
            }
            try {
                LfsPointer ptr = LfsPointer.parse(text);
                @SuppressWarnings("unchecked")
                Map<String, String> wantExtra = (Map<String, String>) p.get("extra");
                Map<String, String> gotExtra = new TreeMap<>();
                ptr.extra().forEach((k, v) -> gotExtra.put(k, Hex.encode(v)));
                if (!ptr.oid().equals(p.get("oid")) || ptr.size() != ((Number) p.get("size")).longValue()
                        || !gotExtra.equals(new TreeMap<>(wantExtra))) {
                    fails.add("#" + n + " 해석 oid=" + ptr.oid() + " size=" + ptr.size() + " extra=" + gotExtra);
                }
                String canonical = (String) p.get("canonical");
                if (!Hex.encode(ptr.toBytes()).equals(canonical)) {
                    fails.add("#" + n + " 쓰기 " + new String(ptr.toBytes(), StandardCharsets.ISO_8859_1));
                }
            } catch (PointerFormatException e) {
                fails.add("#" + n + " 받아들여야 하는데 거절: " + e.getMessage());
            }
        }
        assertThat(n).isEqualTo(31);
        assertThat(fails).as("포인터 정답 실패 %d/%d", fails.size(), n).isEmpty();
    }

    /**
     * Real hg 7.2 and Rust 7.2.4 read a pointer without a version line normally ({@code files "set:lfs()"}, {@code cat} and
     * {@code verify} alike; observation V196). When the line is present its value must be the fixed address, otherwise the
     * pointer is unreadable. Writing always puts version on the first line.
     */
    @Test
    void aPointerWithoutAVersionLineIsReadLikeRealHgButAWrongVersionIsNot() throws Exception {
        LfsPointer p = LfsPointer.parse(b("oid sha256:" + A64 + "\nsize 5\n"));
        assertThat(p.oid()).isEqualTo(A64);
        assertThat(p.size()).isEqualTo(5);
        assertThat(new String(p.toBytes(), StandardCharsets.ISO_8859_1)).isEqualTo(HEAD + "oid sha256:" + A64 + "\nsize 5\n");
        assertThatThrownBy(() -> LfsPointer.parse(b("version http://example.org/v1\noid sha256:" + A64 + "\nsize 5\n")))
                .isInstanceOf(PointerFormatException.class);
    }

    @Test
    void writeOrdersVersionFirstThenKeysByBytes() {
        TreeMap<String, byte[]> extra = new TreeMap<>();
        extra.put("x-is-binary", b("0"));
        extra.put("a.b-c", b("d e f"));
        LfsPointer p = LfsPointer.of(A64, 7, extra);
        assertThat(new String(p.toBytes(), StandardCharsets.ISO_8859_1))
                .isEqualTo(HEAD + "a.b-c d e f\noid sha256:" + A64 + "\nsize 7\nx-is-binary 0\n");
    }

    @Test
    void forContentAddsBinaryFlagOnlyWithoutNul() {
        assertThat(new String(LfsPointer.forContent(A64, 3, false, null, null).toBytes(), StandardCharsets.ISO_8859_1))
                .endsWith("size 3\nx-is-binary 0\n");
        assertThat(new String(LfsPointer.forContent(A64, 3, true, null, null).toBytes(), StandardCharsets.ISO_8859_1))
                .endsWith("size 3\n").doesNotContain("x-is-binary");
    }

    @Test
    void missingBinaryKeyMeansBinary() throws Exception {
        assertThat(LfsPointer.parse(b(HEAD + "oid sha256:" + A64 + "\nsize 1\n")).isBinary()).isTrue();
        assertThat(LfsPointer.parse(b(HEAD + "oid sha256:" + A64 + "\nsize 1\nx-is-binary 0\n")).isBinary()).isFalse();
        assertThat(LfsPointer.parse(b(HEAD + "oid sha256:" + A64 + "\nsize 1\nx-is-binary 1\n")).isBinary()).isTrue();
    }

    @Test
    void copyInfoRoundTrips() throws Exception {
        String rev = "b".repeat(40);
        LfsPointer p = LfsPointer.forContent(A64, 5, false, b("dir/a name"), rev);
        LfsPointer q = LfsPointer.parse(p.toBytes());
        assertThat(q.copyPath()).isEqualTo(b("dir/a name"));
        assertThat(q.copyRev()).isEqualTo(rev);
        assertThat(LfsPointer.parse(b(HEAD + "oid sha256:" + A64 + "\nsize 1\n")).copyPath()).isNull();
    }

    @Test
    void lastNewlineIsOptionalAndCrLfIsAccepted() throws Exception {
        assertThat(LfsPointer.parse(b(HEAD + "oid sha256:" + A64 + "\nsize 9")).size()).isEqualTo(9);
        assertThat(LfsPointer.parse(b(HEAD.replace("\n", "\r\n") + "oid sha256:" + A64 + "\r\nsize 9\r\n")).size()).isEqualTo(9);
    }

    @Test
    void sizeLimitIs63BitSigned() throws Exception {
        assertThat(LfsPointer.parse(b(HEAD + "oid sha256:" + A64 + "\nsize 9223372036854775807\n")).size())
                .isEqualTo(Long.MAX_VALUE);
        assertThatThrownBy(() -> LfsPointer.parse(b(HEAD + "oid sha256:" + A64 + "\nsize 9223372036854775808\n")))
                .isInstanceOf(PointerFormatException.class);
        assertThatThrownBy(() -> LfsPointer.parse(b(HEAD + "oid sha256:" + A64 + "\nsize 99999999999999999999999\n")))
                .isInstanceOf(PointerFormatException.class);
    }

    @Test
    void textLongerThanOneMiBIsUnreadableWithoutParsing() throws Exception {
        String base = HEAD + "oid sha256:" + A64 + "\nsize 1\nx-pad ";
        String pad = "p".repeat(LfsPointer.MAX_TEXT_BYTES - base.length() - 1);
        byte[] exactly = b(base + pad + "\n");
        assertThat(exactly.length).isEqualTo(LfsPointer.MAX_TEXT_BYTES);
        assertThat(LfsPointer.parse(exactly).size()).isEqualTo(1);
        byte[] over = b(base + pad + "p\n");
        assertThatThrownBy(() -> LfsPointer.parse(over)).isInstanceOf(PointerFormatException.class);
    }

    @Test
    void errorMessageDoesNotEchoPointerText() {
        assertThatThrownBy(() -> LfsPointer.parse(b("secret-looking-garbage")))
                .isInstanceOf(PointerFormatException.class)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("secret-looking"));
    }

    @Test
    void ofRejectsMalformedOidAndNegativeSize() {
        assertThatThrownBy(() -> LfsPointer.of("A".repeat(64), 1, new TreeMap<>()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LfsPointer.of(A64, -1, new TreeMap<>())).isInstanceOf(IllegalArgumentException.class);
        TreeMap<String, byte[]> bad = new TreeMap<>();
        bad.put("Upper", b("x"));
        assertThatThrownBy(() -> LfsPointer.of(A64, 1, bad)).isInstanceOf(IllegalArgumentException.class);
    }
}
