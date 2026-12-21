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
package io.github.search5.hg4j.internal.lfs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.config.ConfigLoader;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S09 L-19a: how quoted strings in the hgrc {@code lfs.track} value are decoded, compared with real hg including the path that reads the config file. */
class LfsTrackConfigQuotingHgTest {
    @Test
    void quotedStringsInHgrcAreDecodedLikeHglfs() throws Exception {
        assumeTrue(TestHg.available());
        String[] values = {"\"**.\\x62in\"", "\"**.\\142in\"", "size(\">\\x35b\")", "r\"**.\\x62in\"", "\"**.bin", "\"**.\\x６２in\"",
            "\"**.\\x٦٢in\""};
        Path w = SafeFiles.newTempDir("lfsq");
        try {
            int n = 0;
            for (String v : values) {
                Path repo = w.resolve("r" + n++);
                assertThat(TestHg.run(w, "init", repo.toString()).rc()).isZero();
                Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nlfs=\n[lfs]\ntrack=" + v + "\nusercache=" + w.resolve("uc") + "\n");
                Files.writeString(repo.resolve("a.bin"), "123456\n");
                Files.writeString(repo.resolve("b.txt"), "1\n");
                TestHg.Out c = TestHg.run(repo, "commit", "-Aqm", "c");
                List<String> hg = null;
                if (c.rc() == 0) {
                    hg = new ArrayList<>();
                    for (String f : new String[] {"a.bin", "b.txt"}) {
                        if (TestHg.run(repo, "debugdata", f, "0").out().startsWith("version https://git-lfs")) {
                            hg.add(f);
                        }
                    }
                }
                List<String> ours = null;
                try {
                    String value = ConfigLoader.load(Map.of("HGRCPATH", ""), repo).config().get("lfs", "track");
                    LfsTrack t = LfsTrack.compile(null, value, null);
                    ours = new ArrayList<>();
                    if (t.isLfs("a.bin".getBytes(StandardCharsets.UTF_8), 7)) {
                        ours.add("a.bin");
                    }
                    if (t.isLfs("b.txt".getBytes(StandardCharsets.UTF_8), 2)) {
                        ours.add("b.txt");
                    }
                } catch (RepoFormatException e) {
                    assertThat(c.rc()).as(v + ": " + e.getMessage()).isNotZero();
                }
                assertThat(ours).as(v + ": " + c.out()).isEqualTo(hg);
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }
}
