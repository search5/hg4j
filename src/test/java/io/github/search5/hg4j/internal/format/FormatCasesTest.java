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
package io.github.search5.hg4j.internal.format;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.Hex;
import vectors.Json;
import vectors.Vectors;

/** S01 sections 7, 8 and 10: text-format cases checked without hg (cases.json: 7 changeset, 2 manifest, 4 filelog, 6 colon and 7 extra cases). */
class FormatCasesTest {
    private static List<Object> cases(String key) throws IOException {
        return Json.list(Json.map(Json.parse(Vectors.readText(Vectors.file("S01", "cases.json")))).get(key));
    }

    private static List<ExtraEntry> extras(Object o) {
        List<ExtraEntry> out = new ArrayList<>();
        for (Object e : Json.list(o)) {
            out.add(new ExtraEntry(Hex.decode(Json.str(Json.list(e).get(0))), Hex.decode(Json.str(Json.list(e).get(1)))));
        }
        return out;
    }

    private static List<byte[]> files(Object o) {
        List<byte[]> out = new ArrayList<>();
        for (Object f : Json.list(o)) {
            out.add(Hex.decode(Json.str(f)));
        }
        return out;
    }

    @Test
    void changeset_글_만들기_7건() throws Exception {
        for (Object o : cases("changeset_text")) {
            Map<String, Object> c = Json.map(o);
            ChangesetData d = new ChangesetData(Json.str(c.get("manifest")), Hex.decode(Json.str(c.get("user"))),
                    Json.num(c.get("time")), (int) Json.num(c.get("tz")), extras(c.get("extra")), files(c.get("files")),
                    Hex.decode(Json.str(c.get("desc"))));
            assertThat(Hex.encode(ChangesetCodec.serialize(d))).as(Json.str(c.get("name"))).isEqualTo(Json.str(c.get("text")));
        }
        assertThat(cases("changeset_text")).hasSize(7);
    }

    @Test
    void manifest_글_만들기_2건() throws Exception {
        for (Object o : cases("manifest_text")) {
            Map<String, Object> c = Json.map(o);
            List<ManifestEntry> es = new ArrayList<>();
            for (Object e : Json.list(c.get("entries"))) {
                List<Object> l = Json.list(e);
                es.add(new ManifestEntry(Hex.decode(Json.str(l.get(0))), Json.str(l.get(1)), Json.str(l.get(2))));
            }
            assertThat(Hex.encode(ManifestCodec.serialize(es))).as(Json.str(c.get("name"))).isEqualTo(Json.str(c.get("text")));
        }
        assertThat(cases("manifest_text")).hasSize(2);
    }

    @Test
    void filelog_저장_글_만들기_4건() throws Exception {
        for (Object o : cases("file_text")) {
            Map<String, Object> c = Json.map(o);
            byte[] text = FilelogText.build(extras(c.get("meta")), Hex.decode(Json.str(c.get("content"))));
            assertThat(Hex.encode(text)).as(Json.str(c.get("name"))).isEqualTo(Json.str(c.get("text")));
        }
        assertThat(cases("file_text")).hasSize(4);
    }

    @Test
    void 첫_콜론_찾기_6건() throws Exception {
        for (Object o : cases("colon")) {
            List<Object> c = Json.list(o);
            assertThat(ExtraCodec.findUnescapedColon(Hex.decode(Json.str(c.get(0))))).as(Json.str(c.get(0)))
                    .isEqualTo((int) Json.num(c.get(1)));
        }
        assertThat(cases("colon")).hasSize(6);
    }

    @Test
    void extra_이스케이프_풀기_7건() throws Exception {
        for (Object o : cases("extra_decode")) {
            List<Object> c = Json.list(o);
            assertThat(Hex.encode(ExtraCodec.decode(Hex.decode(Json.str(c.get(0)))))).as(Json.str(c.get(0)))
                    .isEqualTo(Json.str(c.get(1)));
        }
        assertThat(cases("extra_decode")).hasSize(7);
    }

    // ---- implementation checks derived directly from the spec text (no reference data) ----

    private static ChangesetData cs(String user, long time, int tz) {
        return new ChangesetData("0".repeat(40), user.getBytes(StandardCharsets.UTF_8), time, tz, List.of(), List.of(),
                new byte[0]);
    }

    @Test
    void F48_사용자에_줄바꿈이_있으면_거절한다() {
        RepoFormatException e = org.junit.jupiter.api.Assertions.assertThrows(RepoFormatException.class,
                () -> ChangesetCodec.serialize(cs("a\nb", 0, 0)));
        assertThat(e.kind()).isEqualTo(HgErrorKind.USER);
        assertThat(e.getMessage()).isEqualTo("username 'a\\nb' contains a newline");
    }

    @Test
    void F49_시각과_시간대_범위를_검사한다() throws Exception {
        for (long t : new long[] {-2147483649L, 2147483648L}) {
            RepoFormatException e = org.junit.jupiter.api.Assertions.assertThrows(RepoFormatException.class,
                    () -> ChangesetCodec.serialize(cs("u", t, 0)));
            assertThat(e.getMessage()).isEqualTo("date exceeds 32 bits: " + t);
        }
        for (int tz : new int[] {-50401, 43201}) {
            RepoFormatException e = org.junit.jupiter.api.Assertions.assertThrows(RepoFormatException.class,
                    () -> ChangesetCodec.serialize(cs("u", 0, tz)));
            assertThat(e.getMessage()).isEqualTo("impossible time zone offset: " + tz);
        }
        // boundary values are accepted
        for (long t : new long[] {-2147483648L, 2147483647L}) {
            assertThat(ChangesetCodec.serialize(cs("u", t, -50400))).isNotEmpty();
        }
        assertThat(ChangesetCodec.serialize(cs("u", 0, 43200))).isNotEmpty();
    }

    @Test
    void F49_읽을_때_옛_저장소의_소수_시각은_정수로_보고_nan_inf_는_거절한다() throws Exception {
        String head = "0".repeat(40) + "\nu\n";
        ChangesetData d = ChangesetCodec.parse((head + "12.0 -3600\n\nd").getBytes(StandardCharsets.UTF_8));
        assertThat(d.time()).isEqualTo(12);
        assertThat(d.tz()).isEqualTo(-3600);
        for (String bad : new String[] {"nan", "inf", "infinity", "-inf", "NaN", "+Infinity"}) {
            String text = head + bad + " 0\n\nd";
            org.junit.jupiter.api.Assertions.assertThrows(RepoFormatException.class,
                    () -> ChangesetCodec.parse(text.getBytes(StandardCharsets.UTF_8)), bad);
        }
    }

    @Test
    void F47_파일이_없으면_날짜_줄_바로_뒤가_빈_줄이다() throws Exception {
        byte[] text = ("0".repeat(40) + "\nu\n5 0\n\nmsg").getBytes(StandardCharsets.UTF_8);
        ChangesetData d = ChangesetCodec.parse(text);
        assertThat(d.files()).isEmpty();
        assertThat(new String(d.description(), StandardCharsets.UTF_8)).isEqualTo("msg");
        assertThat(ChangesetCodec.serialize(d)).isEqualTo(text);
    }

    @Test
    void F51_읽을_때_설명은_저장된_바이트_그대로이고_extra_는_저장된_것만_돌려준다() throws Exception {
        byte[] text = ("0".repeat(40) + "\nu\n5 0 branch:b\u0000k:v\nf\n\n  desc \r\n\n").getBytes(StandardCharsets.UTF_8);
        ChangesetData d = ChangesetCodec.parse(text);
        assertThat(new String(d.description(), StandardCharsets.UTF_8)).isEqualTo("  desc \r\n\n");
        assertThat(d.extra()).hasSize(2);
        assertThat(new String(d.extra().get(0).key(), StandardCharsets.UTF_8)).isEqualTo("branch");
        assertThat(new String(d.extra().get(1).value(), StandardCharsets.UTF_8)).isEqualTo("v");
    }

    @Test
    void F54_UTF8이_아닌_바이트도_읽기는_실패하지_않는다() throws Exception {
        byte[] user = {(byte) 0xff, (byte) 0xfe};
        ByteArrayBuilder b = new ByteArrayBuilder().add("0".repeat(40) + "\n").add(user).add("\n7 0\n\n").add(new byte[] {(byte) 0x80});
        ChangesetData d = ChangesetCodec.parse(b.build());
        assertThat(d.user()).isEqualTo(user);
        assertThat(d.description()).isEqualTo(new byte[] {(byte) 0x80});
    }

    /** Small byte-array concatenation helper for the tests. */
    private static final class ByteArrayBuilder {
        private final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();

        ByteArrayBuilder add(String s) {
            out.writeBytes(s.getBytes(StandardCharsets.UTF_8));
            return this;
        }

        ByteArrayBuilder add(byte[] b) {
            out.writeBytes(b);
            return this;
        }

        byte[] build() {
            return out.toByteArray();
        }
    }
}
