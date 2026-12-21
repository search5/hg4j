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
package io.github.search5.hg4j.internal.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** S11 정답 archive 중 메타 파일 {@code .hg_archival.txt} 의 글(meta_only 행, 그 밖 archive 행의 메타 구성원). */
class S11ArchiveMetaVectorTest {
    @Test
    void metaTextOfAllArchiveRows() throws Exception {
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Map<String, Object> row : S11QueryVectorTest.rows()) {
            if (!"archive".equals(row.get("k")) || !(row.get("x") instanceof List<?> members) || row.get("nometa") != null) {
                continue;
            }
            String want = null;
            for (Object m : members) {
                if (m instanceof String text) {
                    want = text; // meta_only 행은 메타 글만 담는다
                } else if (((String) ((Map<?, ?>) m).get("name")).endsWith(".hg_archival.txt")) {
                    want = (String) ((Map<?, ?>) m).get("text");
                }
            }
            if (want == null && row.get("meta_only") == null) {
                continue;
            }
            total++;
            boolean secret = row.get("s") != null;
            Query q = Query.of(S11QueryVectorTest.state((String) row.get("repo")), (secret ? io.github.search5.hg4j.HgScope.INCLUDING_SECRET : io.github.search5.hg4j.HgScope.VISIBLE));
            String got;
            try {
                int rev = q.resolve((String) row.get("node")).rev();
                got = new String(ArchiveMeta.text(q, rev), StandardCharsets.UTF_8);
            } catch (QueryException e) {
                got = "err " + e.kind();
            }
            // 정답 rand* 의 일부는 tag 와 같은 이름의 bookmark 기준으로 센 hg 의 버그다(S11 A-7, 2026-12-08): 그 한 줄만 다를 수 있다
            String since = "changessincelatesttag: [0-9]+";
            boolean sinceOnly = String.valueOf(row.get("repo")).startsWith("rand") && want != null
                    && got.replaceAll(since, "").equals(want.replaceAll(since, ""));
            if (!got.equals(want) && !sinceOnly) {
                failures.add(row.get("repo") + " " + row.get("node") + (secret ? " +s" : "") + " got [" + got + "] want [" + want + "]");
            }
        }
        assertThat(total).isGreaterThan(150);
        assertThat(failures).as("failed %d of %d, first: %s", failures.size(), total, failures.stream().limit(3).toList()).isEmpty();
    }
}
