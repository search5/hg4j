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
package io.github.search5.hg4j.internal.store;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestHg;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 읽기 규칙 후보 R3-04(S01 F-85~F-90, S03 C-4a): {@code .hg/sharedpath} 의 모양(빈 파일, 공백, 여러 줄, 줄 끝 공백이나 탭, CR, NUL,
 * 존재하지 않는 곳)을 실제 hg 7.2 가 읽는지 거절하는지와 견준다. share 저장소의 {@code sharedpath} 글만 바꾸고 {@code hg log} 의
 * 성패와 {@link RepoLayout#open} 의 성패와 연 저장소 위치를 비교한다. 우리가 hg 보다 엄격한 곳은 {@link #STRICTER}.
 */
class SharedpathShapesHgTest {
    private static final Map<String, String> STRICTER = Map.of();

    @Test
    void sharedpathShapesAreReadLikeRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("spshape-");
        try {
            Path src = dir.resolve("src");
            assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
            Files.writeString(src.resolve("a"), "a\n");
            assertThat(TestHg.run(src, "-R", src.toString(), "ci", "-qAm", "c", "-d", "1 0").rc()).isZero();
            Path share = dir.resolve("share");
            assertThat(TestHg.run(dir, "--config", "extensions.share=", "share", src.toString(), share.toString()).rc()).isZero();
            String abs = src.resolve(".hg").toString();
            Path sp = share.resolve(".hg/sharedpath");
            Map<String, byte[]> shapes = new LinkedHashMap<>();
            shapes.put("plain", abs.getBytes(StandardCharsets.UTF_8));
            shapes.put("newline", (abs + "\n").getBytes(StandardCharsets.UTF_8));
            shapes.put("two-newlines", (abs + "\n\n").getBytes(StandardCharsets.UTF_8));
            shapes.put("crlf", (abs + "\r\n").getBytes(StandardCharsets.UTF_8));
            shapes.put("trailing-space", (abs + " ").getBytes(StandardCharsets.UTF_8));
            shapes.put("trailing-space-newline", (abs + " \n").getBytes(StandardCharsets.UTF_8));
            shapes.put("trailing-tab", (abs + "\t").getBytes(StandardCharsets.UTF_8));
            shapes.put("leading-space", (" " + abs).getBytes(StandardCharsets.UTF_8));
            shapes.put("second-line", (abs + "\nextra\n").getBytes(StandardCharsets.UTF_8));
            shapes.put("empty", new byte[0]);
            shapes.put("only-newline", "\n".getBytes(StandardCharsets.UTF_8));
            shapes.put("only-space", " \n".getBytes(StandardCharsets.UTF_8));
            shapes.put("nul-inside", (abs + "\0x").getBytes(StandardCharsets.UTF_8));
            shapes.put("nul-only", new byte[] {0});
            shapes.put("not-hg-dir", dir.toString().getBytes(StandardCharsets.UTF_8));
            shapes.put("a-file", src.resolve(".hg/requires").toString().getBytes(StandardCharsets.UTF_8));
            shapes.put("relative", "../src/.hg".getBytes(StandardCharsets.UTF_8));
            shapes.put("dot-segments", (src + "/../src/.hg").getBytes(StandardCharsets.UTF_8));
            shapes.put("trailing-slash", (abs + "/").getBytes(StandardCharsets.UTF_8));
            shapes.put("source-is-share", share.resolve(".hg").toString().getBytes(StandardCharsets.UTF_8));
            shapes.put("non-utf8", new byte[] {(byte) 0xff, (byte) 0xfe, '/', 'x'});
            StringBuilder diffs = new StringBuilder();
            for (Map.Entry<String, byte[]> e : shapes.entrySet()) {
                Files.write(sp, e.getValue());
                TestHg.Out h = TestHg.run(dir, "-R", share.toString(), "log", "-T", "{rev}");
                boolean hgOk = h.rc() == 0 && h.out().equals("0");
                boolean oursOk;
                try {
                    RepoLayout l = RepoLayout.open(share);
                    oursOk = l.storeDir().normalize().equals(src.resolve(".hg/store").normalize());
                } catch (java.io.IOException | RuntimeException ex) {
                    oursOk = false;
                }
                if (hgOk != oursOk && !STRICTER.containsKey(e.getKey())) {
                    diffs.append(e.getKey()).append(" hg=").append(hgOk).append(" ours=").append(oursOk).append('\n');
                }
            }
            assertThat(diffs.toString()).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
