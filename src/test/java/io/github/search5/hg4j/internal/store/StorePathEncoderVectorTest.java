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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.Hex;
import vectors.Json;
import vectors.Vectors;

/**
 * S01 section 2: 981 reference name encodings (the k=path lines of vectors/S01/expected.jsonl.xz).
 * name is the hex of the repository path and idx is the hex of the store-relative path of the filelog index file hg created.
 * Whether the repository requires dotencode is found on the k=repo line of the same file.
 */
class StorePathEncoderVectorTest {
    @Test
    void 정답_981건과_같은_store_경로를_만든다() throws Exception {
        List<Map<String, Object>> rows = Vectors.jsonl("S01", "expected.jsonl.xz");
        Map<String, Boolean> dotencode = new HashMap<>();
        for (Map<String, Object> r : rows) {
            if ("repo".equals(r.get("k"))) {
                dotencode.put(Json.str(r.get("repo")), Json.list(r.get("requires")).contains("dotencode"));
            }
        }
        int total = 0;
        int wrong = 0;
        List<String> examples = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            if (!"path".equals(r.get("k"))) {
                continue;
            }
            total++;
            String repo = Json.str(r.get("repo"));
            byte[] name = Hex.decode(Json.str(r.get("name")));
            String expected = Json.str(r.get("idx"));
            String got;
            try {
                got = Hex.encode(StorePathEncoder.filelogIndexPath(name, dotencode.get(repo)));
            } catch (RuntimeException e) {
                got = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            if (!got.equals(expected)) {
                wrong++;
                if (examples.size() < 3) {
                    examples.add(repo + " " + Hex.encode(name) + " 기대 " + expected + " 실제 " + got);
                }
            }
        }
        assertThat(total).isEqualTo(981);
        assertThat(wrong).as("틀린 건수 %d / %d, 앞의 예: %s", wrong, total, examples).isZero();
    }
}
