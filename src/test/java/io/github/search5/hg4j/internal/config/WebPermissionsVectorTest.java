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
package io.github.search5.hg4j.internal.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.config.WebPermissions.Denial;
import io.github.search5.hg4j.internal.config.WebPermissions.Kind;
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

/** The reference perms.jsonl.xz of S03 section 6: 408 settings times 3 requests each (C-9, C-25 to C-31). */
class WebPermissionsVectorTest {
    @Test
    void 권한_정답_408경우_1224요청의_상태와_거절_본문이_같다() throws Exception {
        List<Map<String, Object>> cases = Vectors.jsonl("S03", "perms.jsonl.xz");
        assertThat(cases).hasSize(408);
        List<String> wrong = new ArrayList<>();
        int requests = 0;
        Path d = SafeFiles.newTempDir("perm");
        try {
            for (Map<String, Object> c : cases) {
                Path hgrc = d.resolve("hgrc");
                Files.write(hgrc, ((String) c.get("hgrc")).getBytes(StandardCharsets.UTF_8));
                ConfigSet cfg = ConfigLoader.load(Map.of("HGRCPATH", hgrc.toString()), null).config();
                List<Object> reqs = Json.list(c.get("requests"));
                List<Object> exps = Json.list(c.get("expect"));
                for (int i = 0; i < reqs.size(); i++) {
                    requests++;
                    Map<String, Object> q = Json.map(reqs.get(i));
                    Map<String, Object> want = Json.map(exps.get(i));
                    String cmd = (String) q.get("cmd");
                    String method = q.get("method") == null ? "GET" : (String) q.get("method");
                    String user = (String) q.get("user");
                    boolean tls = Boolean.TRUE.equals(q.get("https"));
                    Denial got = WebPermissions.check(cfg, method, WebPermissions.kindOf(cmd, null), user, tls);
                    long wantStatus = Json.num(want.get("status"));
                    String id = c.get("id") + "#" + i;
                    if (wantStatus == 200) {
                        if (got != null) {
                            wrong.add(id + " 허용이어야 함, 실제 " + got);
                        }
                    } else if (got == null || got.status() != wantStatus || !got.body().equals(want.get("body"))) {
                        wrong.add(id + " 기대 " + wantStatus + " " + want.get("body") + " 실제 " + got);
                    }
                }
            }
        } finally {
            SafeFiles.deleteTree(d);
        }
        assertThat(requests).isEqualTo(1224);
        assertThat(wrong).as("틀린 %d건", wrong.size()).isEmpty();
    }
}
