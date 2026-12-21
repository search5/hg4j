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
package io.github.search5.hg4j.internal.remote;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestHg;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Read-rule candidate R3b2-01 (S08 section 3, R-12, R-13a, {@code ui.remotecmd}): when the remotecmd value is empty or contains spaces,
 * shell metacharacters, newlines or single quotes, compares the command line we run on the remote with the last argument real hg 7.2 passes to a fake {@code ssh}.
 */
class RemoteCmdShapesHgTest {
    private static final String[] VALUES = {"hg", "", " ", " hg ", "hg;touch x", "a b", "hg\n", "'x'", "/usr/bin/hg --debug", "hg\t", "\"hg\"",
            "$HOME/hg", "hg && id", "-hg", "hé"};

    /** Values where we deliberately differ from hg, with the reason. */
    private static final Map<String, String> DIFFERENT = Map.of("hg\n", "hg 는 끝 개행을 인용 없이 통과시킨다(정규식 끝 앵커 때문으로 보임, 관찰): 개행은 명령 구분자라 우리는 인용");

    @Test
    void remoteCommandLineMatchesRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("rcmd-");
        try {
            Path fake = dir.resolve("fakessh");
            Path log = dir.resolve("ssh.log");
            Files.writeString(fake, "#!/bin/sh\nfor a in \"$@\"; do last=\"$a\"; done\nprintf '%s' \"$last\" > '" + log + "'\nexit 1\n");
            assertThat(fake.toFile().setExecutable(true)).isTrue();
            Path repo = dir.resolve("r");
            assertThat(TestHg.run(dir, "init", repo.toString()).rc()).isZero();
            StringBuilder diffs = new StringBuilder();
            for (String v : VALUES) {
                Files.deleteIfExists(log);
                TestHg.run(repo, "-R", repo.toString(), "pull", "-e", fake.toString(), "--remotecmd", v, "ssh://h/x y");
                String hg = Files.exists(log) ? Files.readString(log, StandardCharsets.UTF_8) : null;
                String ours = RemotePull.remoteCommand(v, "x y");
                if (!DIFFERENT.containsKey(v) && (hg == null || !hg.equals(ours))) {
                    diffs.append('[').append(v.replace("\n", "\\n")).append("] hg=").append(hg).append(" ours=").append(ours).append('\n');
                }
            }
            assertThat(diffs.toString()).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
