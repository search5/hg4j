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

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.Hex;
import vectors.Json;

/** S16 section 6: the 12 valid and 6 invalid reference chunks, decompression-bomb protection, and the make/unchunk round trip (Z-1 to Z-5). */
class ChunksVectorTest {
    @Test
    void 유효한_조각은_같은_내용으로_풀린다() throws Exception {
        Map<String, Object> chunks = S16Expected.map("chunks");
        List<String> wrong = new ArrayList<>();
        List<Object> valid = Json.list(chunks.get("valid"));
        for (Object o : valid) {
            Map<String, Object> c = Json.map(o);
            byte[] got = Chunks.unchunk(Hex.decode(Json.str(c.get("chunk"))), 1L << 30);
            if (!Hex.encode(got).equals(Json.str(c.get("text")))) {
                wrong.add(Json.str(c.get("id")));
            }
        }
        assertThat(valid).hasSize(12);
        assertThat(wrong).isEmpty();
    }

    @Test
    void 잘림_손상_검사합_오류_모르는_첫_바이트_큰_창은_IOException_이다() throws Exception {
        Map<String, Object> chunks = S16Expected.map("chunks");
        List<Object> invalid = Json.list(chunks.get("invalid"));
        List<String> wrong = new ArrayList<>();
        for (Object o : invalid) {
            Map<String, Object> c = Json.map(o);
            try {
                Chunks.unchunk(Hex.decode(Json.str(c.get("chunk"))), 1L << 30);
                wrong.add(Json.str(c.get("id")));
            } catch (IOException expected) {
                // expected failure
            }
        }
        assertThat(invalid).hasSize(6);
        assertThat(wrong).isEmpty();
    }

    @Test
    void 알려진_기대_길이를_넘는_출력은_바로_중단한다() throws Exception {
        byte[] zeros = new byte[10_000_000];
        for (Chunks.Method m : Chunks.Method.values()) {
            byte[] chunk = Chunks.make(m, zeros, 3);
            assertThat(chunk.length).isLessThan(100_000);
            assertThat(Chunks.unchunk(chunk, zeros.length)).hasSize(zeros.length);
            assertThatThrownBy(() -> Chunks.unchunk(chunk, 1_000_000))
                .isInstanceOfSatisfying(HgInputException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgInputException.Kind.RESOURCE));
        }
    }

    @Test
    void 만든_조각은_풀면_원래_내용이고_압축이_이득이_없으면_글자_그대로_저장한다() throws Exception {
        byte[] text = "line one\nline two\nline one\nline two\n".repeat(50).getBytes();
        for (Chunks.Method m : Chunks.Method.values()) {
            byte[] c = Chunks.make(m, text, 6);
            assertThat(c.length).isLessThan(text.length);
            assertThat(Chunks.unchunk(c, 1 << 20)).isEqualTo(text);
        }
        byte[] tiny = "abc".getBytes();
        assertThat(Chunks.make(Chunks.Method.ZLIB, tiny, 6)).isEqualTo("uabc".getBytes());
        byte[] nul = {0, 'a', 'b'};
        assertThat(Chunks.make(Chunks.Method.ZLIB, nul, 6)).isEqualTo(nul);
        assertThat(Chunks.make(Chunks.Method.ZSTD, new byte[0], 3)).isEmpty();
    }

    @Test
    void 반복해서_만들고_풀어도_자원이_늘지_않는다_오류_경로_포함() throws Exception {
        byte[] text = "x".repeat(10_000).getBytes();
        for (int i = 0; i < 2000; i++) {
            Chunks.unchunk(Chunks.make(Chunks.Method.ZSTD, text, 3), 1 << 20);
            Chunks.unchunk(Chunks.make(Chunks.Method.ZLIB, text, 6), 1 << 20);
            byte[] bad = Chunks.make(Chunks.Method.ZSTD, text, 3);
            bad[bad.length - 3] ^= 0x55;
            try {
                Chunks.unchunk(bad, 1 << 20);
            } catch (IOException expected) {
                // the decompressor must also be released on the error path
            }
        }
    }

    /** Z-1: a libzstd version with a known vulnerability must not be used. The minimum version is libzstd 1.6.0 (CVE-2026-124851 affects 1.5.1 to 1.5.7; D3b). */
    @Test
    void 실행_중인_libzstd_판이_최소_판_이상이다() {
        // The zstd-jni version string "1.6.0-1" is the bundled libzstd version (1.6.0) followed by the JNI binding's revision number.
        String[] p = com.github.luben.zstd.util.ZstdVersion.VERSION.split("[.-]");
        long v = Long.parseLong(p[0]) * 10_000L + Long.parseLong(p[1]) * 100L + Long.parseLong(p[2]);
        assertThat(v).as("zstd-jni %s", com.github.luben.zstd.util.ZstdVersion.VERSION).isGreaterThanOrEqualTo(10600L);
    }
}
