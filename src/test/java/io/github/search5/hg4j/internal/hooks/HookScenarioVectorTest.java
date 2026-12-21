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
package io.github.search5.hg4j.internal.hooks;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.Vectors;

/**
 * Feeds the hook-definition scenes of the reference recording hooks.jsonl.xz (multi-priority, multi-stop-at-first-failure, multi-post-all-run, env-plain, shell-features, exit-127 and continuation-hook) directly to the hook runner
 * and checks that the hook output lines sent to the client (excluding the notice lines hg itself adds) are identical.
 * The remaining scenes that go through the wire server are replayed against the same reference by the server-level tests (S05 to S07).
 */
class HookScenarioVectorTest {
    private static final List<String> HG_LINES = List.of("adding changesets", "adding manifests", "adding file changes");

    private static List<String> remoteHookLines(Map<String, Object> scenario) {
        Map<String, Object> step = Json.map(Json.list(Json.map(scenario.get("expect")).get("steps")).get(0));
        List<String> out = new ArrayList<>();
        for (String line : ((String) step.get("out")).split("\n", -1)) {
            if (line.startsWith("remote: ") && !HG_LINES.contains(line.substring(8)) && !line.startsWith("remote: added ")
                    && !line.contains("abort") && !line.contains("transaction") && !line.contains("rollback")
                    && !line.contains("hook is invalid") && !line.contains("run with --traceback")) {
                out.add(line.substring(8));
            }
        }
        return out;
    }

    @Test
    void 훅_정의_장면의_훅_출력이_정답과_같다() throws Exception {
        List<String> checked = new ArrayList<>();
        for (Map<String, Object> sc : Vectors.jsonl("S03", "hooks.jsonl.xz")) {
            String id = (String) sc.get("id");
            if (!List.of("multi-priority", "multi-stop-at-first-failure", "multi-post-all-run", "env-plain", "shell-features",
                    "exit-127", "continuation-hook").contains(id)) {
                continue;
            }
            String hgrc = (String) sc.get("hgrc");
            try (HookFixture f = new HookFixture()) {
                f.hgExecutable = f.dir.resolve("hg");
                String type = hgrc.contains("pretxnchangegroup") ? "pretxnchangegroup"
                        : hgrc.contains("prechangegroup") ? "prechangegroup" : "changegroup";
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                HookResult res = f.runner(hgrc).run(type, Map.of("HG_SOURCE", "serve"), null, out);
                List<String> got = new ArrayList<>(List.of(out.toString(StandardCharsets.UTF_8).split("\n")));
                if (out.size() == 0) {
                    got.clear();
                }
                List<String> want = remoteHookLines(sc);
                if (id.equals("exit-127")) {
                    want.removeIf(l -> l.contains("hook exited with status"));
                    got.removeIf(l -> !l.contains("s03-no-such-program"));
                    want.removeIf(l -> !l.contains("s03-no-such-program"));
                } else if (id.equals("multi-stop-at-first-failure")) {
                    want.removeIf(l -> l.contains("hook exited with status"));
                    assertThat(res.message()).isEqualTo("prechangegroup.a hook exited with status 2");
                } else if (id.equals("multi-post-all-run")) {
                    assertThat(res.warnings()).containsExactly("warning: changegroup.a hook exited with status 2");
                }
                assertThat(got).as(id).isEqualTo(want);
                checked.add(id);
            }
        }
        assertThat(checked).hasSize(7);
    }
}
