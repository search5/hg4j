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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S10 B-67b (gap, T-2): a revision pointed to by the working copy parent ({@code .}) or by a local tag does not become hidden, so
 * it is not an error. Compared with the answer that real hg (black box) gives for the same name (the snapshot recording holds
 * neither the dirstate nor localtags, so the test runs directly without a recording).
 */
class S10PinGapHgTest {
    private static String hg(Path dir, String... args) throws Exception {
        String[] full = new String[args.length + 2];
        full[0] = "--config";
        full[1] = "experimental.evolution.createmarkers=true";
        System.arraycopy(args, 0, full, 2, args.length);
        TestHg.Out o = TestHg.run(dir, full);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out().trim();
    }

    private static String hgAnswer(Path dir, String name) throws Exception {
        TestHg.Out o = TestHg.run(dir, "--config", "experimental.evolution.createmarkers=true", "log", "--rev=" + name, "-T", "{node}");
        return o.rc() == 0 ? "OK " + o.out().trim() : "ERR";
    }

    @Test
    void b67bTheWorkingCopyParentAndALocalTagKeepAnObsoleteChangesetVisible() throws Exception {
        assumeTrue(TestHg.available(), "hg 가 없다");
        Path work = SafeFiles.newTempDir("s10pin");
        try {
            Path dir = work.resolve("r");
            Files.createDirectories(dir);
            hg(dir, "init", ".");
            for (int i = 0; i < 4; i++) {
                Files.writeString(dir.resolve("f" + i), i + "\n");
                hg(dir, "commit", "-A", "-m", "c" + i, "-u", "t", "-d", "0 0");
                if (i < 3) {
                    hg(dir, "update", "-q", "-r", "0");
                }
            }
            // revisions 1, 2 and 3 are each a child of 0 (separate heads)
            String n1 = hg(dir, "--hidden", "log", "-r", "1", "-T", "{node}");
            String n2 = hg(dir, "--hidden", "log", "-r", "2", "-T", "{node}");
            String n3 = hg(dir, "--hidden", "log", "-r", "3", "-T", "{node}");
            hg(dir, "debugobsolete", n1);
            hg(dir, "debugobsolete", n2);
            hg(dir, "debugobsolete", n3);
            // revision 1 is pointed to by a local tag and revision 2 by the working copy parent; revision 3 is pointed to by nothing, so it is hidden
            Files.writeString(dir.resolve(".hg/localtags"), n1 + " pinned\n");
            hg(dir, "--hidden", "update", "-q", "-r", n2);
            assertThat(hgAnswer(dir, ".")).isEqualTo("OK " + n2);
            assertThat(hgAnswer(dir, "pinned")).isEqualTo("OK " + n1);
            assertThat(hgAnswer(dir, n3)).as("가리키는 이가 없으면 hg 도 오류").isEqualTo("ERR");
            OpenOptions opts = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            try (Hg h = Hg.open(dir, opts)) {
                assertThat(h.resolve().setName(".").call().toHex()).isEqualTo(n2);
                assertThat(h.resolve().setName("pinned").call().toHex()).isEqualTo(n1);
                assertThat(h.resolve().setName(n1).call().toHex()).isEqualTo(n1);
                assertThat(h.resolve().setName(n2).call().toHex()).isEqualTo(n2);
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> h.resolve().setName(n3).call()).isInstanceOf(HgException.class);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
