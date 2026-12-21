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
package io.github.search5.hg4j.internal.push;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.push.S07Replay.Got;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * Runs the four S07 reference steps marked {@code expect: record} (steps the replayer only records instead of judging) against
 * our server. Of the inputs that crashed hg with an internal error, fmt-empty-bundle and lfs-server-without-extension must be
 * rejected with the repository unchanged, and fmt-tagsfnodes-unknown is accepted with its entries ignored, as spec C-2 allows.
 * lfile-server-without-extension is accepted as hg does. Needs a real hg executable ({@code S07Replay.HG}); skipped without it.
 */
@Tag("slow")
@Order(6)
class S07RecordStepsTest {
    @Test
    void recordOnlyStepsRun() throws Exception {
        assumeTrue(Files.isExecutable(Path.of(S07Replay.HG)), "hg 가 없다");
        Map<String, Object> root = Json.map(Vectors.json("S07", "expected.json.xz"));
        RepoBundle repos = Vectors.bundle("S07", "repos.tar.xz");
        List<String> lines = new ArrayList<>();
        int seen = 0;
        for (Object o : Json.list(root.get("scenarios"))) {
            Map<String, Object> sc = Json.map(o);
            List<Object> steps = Json.list(sc.get("steps"));
            for (int i = 0; i < steps.size(); i++) {
                Map<String, Object> step = Json.map(steps.get(i));
                if (!Json.str(step.get("expect")).equals("record")) {
                    continue;
                }
                Path work = SafeFiles.newTempDir("s07rec-");
                try {
                    Path repo = S07VectorTest.prepare(sc, repos, work);
                    Map<String, Object> before = S07Replay.state(repo);
                    Got got = S07Replay.call(new PushReceiver(S07Replay.open(repo), new PushPolicy()), step);
                    Map<String, Object> after = S07Replay.state(repo);
                    String name = Json.str(sc.get("name"));
                    // An input whose reference kind is fail (hg died with an internal error) is either rejected with the repository unchanged, or accepted as the spec allows (C-2)
                    boolean changed = !before.equals(after);
                    boolean accepted = !got.rejected();
                    if (accepted != changed) {
                        lines.add(name + ": 수용과 상태 변화가 어긋남");
                    }
                    boolean wantAccepted = name.equals("lfile-server-without-extension") || name.equals("fmt-tagsfnodes-unknown");
                    if (accepted != wantAccepted) {
                        lines.add(name + ": 수용 " + accepted + ", 기대 " + wantAccepted);
                    }
                    seen++;
                } finally {
                    SafeFiles.deleteTree(work);
                }
            }
        }
        org.assertj.core.api.Assertions.assertThat(seen).isEqualTo(4);
        org.assertj.core.api.Assertions.assertThat(lines).isEmpty();
    }
}
