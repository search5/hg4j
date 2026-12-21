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
 * Read-rule candidate R3-06 (S01 F-2 to F-4): compares how the shape of {@code .hg/requires} (a name twice, a leading BOM, an empty
 * line, CRLF, NUL, a very long line, a directory, no trailing line feed) is read by real hg 7.2, judged by whether the repository opens and {@code hg log} succeeds.
 */
class RequiresShapesHgTest {
    private static final Map<String, String> DIFFERENT = Map.of("empty-file", "요구 줄이 없는 저장소는 옛 배치(store 없음)로 열리고 hg 도 열지만 개정이 보이지 않아 이 시험의 성공 기준(개정 0 이 보임)이 다르다");

    @Test
    void requiresShapesAreReadLikeRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("reqshape-");
        try {
            Path repo = dir.resolve("r");
            assertThat(TestHg.run(dir, "init", repo.toString(), "--config", "format.use-share-safe=false").rc()).isZero();
            Files.writeString(repo.resolve("a"), "a\n");
            assertThat(TestHg.run(repo, "-R", repo.toString(), "ci", "-qAm", "c", "-d", "1 0").rc()).isZero();
            Path req = repo.resolve(".hg/requires");
            String orig = Files.readString(req);
            assertThat(orig).contains("revlogv1").endsWith("\n");
            Map<String, byte[]> shapes = new LinkedHashMap<>();
            shapes.put("orig", orig.getBytes(StandardCharsets.UTF_8));
            shapes.put("duplicate", (orig + "revlogv1\n").getBytes(StandardCharsets.UTF_8));
            shapes.put("bom", ("﻿" + orig).getBytes(StandardCharsets.UTF_8));
            shapes.put("no-final-newline", orig.substring(0, orig.length() - 1).getBytes(StandardCharsets.UTF_8));
            shapes.put("blank-line", (orig + "\n").getBytes(StandardCharsets.UTF_8));
            shapes.put("crlf", orig.replace("\n", "\r\n").getBytes(StandardCharsets.UTF_8));
            shapes.put("nul", (orig + "x\0y\n").getBytes(StandardCharsets.UTF_8));
            shapes.put("long-line", (orig + "a".repeat(100_000) + "\n").getBytes(StandardCharsets.UTF_8));
            shapes.put("unknown", (orig + "exp-foo\n").getBytes(StandardCharsets.UTF_8));
            shapes.put("uppercase", (orig + "REVLOGV1\n").getBytes(StandardCharsets.UTF_8));
            shapes.put("space-inside", (orig + "a b\n").getBytes(StandardCharsets.UTF_8));
            shapes.put("leading-space", (orig + " store\n").getBytes(StandardCharsets.UTF_8));
            shapes.put("trailing-space", orig.replace("revlogv1\n", "revlogv1 \n").getBytes(StandardCharsets.UTF_8));
            shapes.put("empty-file", new byte[0]);
            shapes.put("non-utf8", (orig + "ÿ").getBytes(StandardCharsets.ISO_8859_1));
            StringBuilder diffs = new StringBuilder();
            for (Map.Entry<String, byte[]> e : shapes.entrySet()) {
                Files.write(req, e.getValue());
                TestHg.Out h = TestHg.run(dir, "-R", repo.toString(), "log", "-T", "{rev}");
                boolean hgOk = h.rc() == 0 && h.out().equals("0");
                boolean oursOk;
                try {
                    RepoLayout.open(repo);
                    oursOk = true;
                } catch (java.io.IOException | RuntimeException ex) {
                    oursOk = false;
                }
                if (hgOk != oursOk && !DIFFERENT.containsKey(e.getKey())) {
                    diffs.append(e.getKey()).append(" hg=").append(hgOk).append(" ours=").append(oursOk).append('\n');
                }
            }
            assertThat(diffs.toString()).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
