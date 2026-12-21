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
package io.github.search5.hg4j.internal.wire;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.SafeFiles;
import vectors.Vectors;

/** S05 W-38 empty items ({@code vectors/S05/batch-empty.json}): an empty item in the arguments is skipped, while an empty item in the command list fails. */
class BatchEmptyItemVectorTest {
    @Test
    void w38EmptyItems() throws Exception {
        assumeTrue(TestHg.available());
        var work = SafeFiles.newTempDir("batchempty");
        try {
            var repo = work.resolve("r");
            Files.createDirectories(repo);
            assertThat(TestHg.run(repo, "init", ".").rc()).isZero();
            assertThat(TestHg.run(repo, "debugbuilddag", "+2").rc()).isZero();
            Files.writeString(repo.resolve(".hg/hgrc"), "[web]\nallow-push = *\npush_ssl = false\n");
            WireServer server = new WireServer(WireReplay.open(repo), new WireOptions());
            List<String> wrong = new ArrayList<>();
            for (Object o : Json.list(Vectors.json("S05", "batch-empty.json"))) {
                Map<String, Object> c = Json.map(o);
                String cmds = (String) c.get("cmds");
                WireRequest r = WireRequest.of("batch", WireRequest.Transport.HTTP);
                r.arg("cmds", cmds.getBytes(StandardCharsets.ISO_8859_1));
                try (WireResponse resp = server.execute(r)) {
                    ByteArrayOutputStream b = new ByteArrayOutputStream();
                    resp.writeTo(b);
                    boolean failed = resp.kind().name().equalsIgnoreCase("fail");
                    boolean wantFail = ((Number) c.get("status")).intValue() != 200;
                    if (failed != wantFail || !wantFail && !b.toString(StandardCharsets.ISO_8859_1).equals(c.get("body"))) {
                        wrong.add("'" + cmds + "' " + resp.kind() + " " + b.toString(StandardCharsets.ISO_8859_1));
                    }
                }
            }
            assertThat(wrong).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
