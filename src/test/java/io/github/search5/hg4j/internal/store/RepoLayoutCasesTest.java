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

import io.github.search5.hg4j.internal.error.RepoFormatException;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.errors.HgErrorKind;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S01 section 1: cases where requires is accepted or rejected (the 43 requires cases of cases.json). The expected
 * values are checked without hg.
 */
class RepoLayoutCasesTest {
    /** The replay's verdict word: ok, corrupt (F-3), unsupported (F-6, F-7), or error (anything else). */
    static String classify(RepoFormatException e) {
        return switch (e.kind()) {
            case CORRUPT -> e.getMessage().contains("requires file is corrupt") ? "corrupt" : "error";
            case UNSUPPORTED_REQUIREMENT, NOT_A_REPOSITORY -> "unsupported";
            default -> "error";
        };
    }

    @Test
    void requires_사례_43건의_수락과_거절이_정답과_같다() throws Exception {
        Object all = Json.parse(Vectors.readText(Vectors.file("S01", "cases.json")));
        List<Object> cases = Json.list(Json.map(all).get("requires"));
        int wrong = 0;
        List<String> examples = new ArrayList<>();
        for (Object o : cases) {
            Map<String, Object> c = Json.map(o);
            Path dir = SafeFiles.newTempDir("req-");
            try {
                Files.createDirectories(dir.resolve(".hg/store"));
                write(dir.resolve(".hg/requires"), c.get("main"));
                write(dir.resolve(".hg/store/requires"), c.get("store"));
                write(dir.resolve(".hg/00changelog.i"), c.get("changelog"));
                String expect = Json.str(c.get("expect"));
                String got;
                String msg = "";
                try {
                    RepoLayout.open(dir);
                    got = "ok";
                } catch (RepoFormatException e) {
                    got = classify(e);
                    msg = e.getMessage();
                } catch (RuntimeException e) {
                    got = e.getClass().getSimpleName();
                }
                boolean ok = got.equals(expect);
                if (ok && c.get("names") != null) {
                    ok = msg.contains(String.join(" ", Json.list(c.get("names")).stream().map(Json::str).toList()));
                }
                if (!ok) {
                    wrong++;
                    if (examples.size() < 5) {
                        examples.add(c.get("name") + " 기대 " + expect + " 실제 " + got + " " + msg);
                    }
                }
            } finally {
                SafeFiles.deleteTree(dir);
            }
        }
        assertThat(cases).hasSize(43);
        assertThat(wrong).as("틀린 건수 %d / %d, 앞의 예: %s", wrong, cases.size(), examples).isZero();
    }

    private static void write(Path p, Object text) throws Exception {
        if (text != null) {
            Files.write(p, Json.str(text).getBytes(StandardCharsets.ISO_8859_1));
        }
    }

    @Test
    void 오류_글에_서버_경로를_싣지_않는다() throws Exception {
        Path dir = SafeFiles.newTempDir("req-");
        try {
            Files.createDirectories(dir.resolve(".hg/store"));
            Files.writeString(dir.resolve(".hg/requires"), "store\nzzz-feature\n");
            try {
                RepoLayout.open(dir);
                throw new AssertionError("거절해야 한다");
            } catch (RepoFormatException e) {
                assertThat(e.kind()).isEqualTo(HgErrorKind.UNSUPPORTED_REQUIREMENT);
                assertThat(e.getMessage()).doesNotContain(dir.toString());
                assertThat(e.getMessage()).isEqualTo("repository requires features unknown to this Mercurial: zzz-feature");
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
