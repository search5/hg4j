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
package io.github.search5.hg4j.internal.merge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.model.GraftOutcome;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Effects of {@code GraftCommand.setLogSourceNote} and {@code setSkipEmpty}, which had no calling test. The repository is built
 * with a real hg (only as a tool to build it; the expected values come from the specification text: {@code \n(grafted from <40 characters>)}
 * after the description, and an empty result creates an empty changeset by default but none with skipEmpty).
 */
class GraftOptionEffectsTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
    private static final String PRELUDE = "export HGRCPATH= HGUSER=t LC_ALL=C.UTF-8\n"
            + "hg() { (ulimit -v 4000000; command /usr/bin/hg \"$@\"); }\n"
            + "text() { for i in 0 1 2 3 4 5 6 7 8 9 10 11; do echo \"line $i\"; done; }\n"
            + "c() { hg commit -A -m \"$1\" -d \"0 0\" >/dev/null; }\n"
            + "at() { hg up -q -C \"$1\"; }\n";

    private static String sh(Path dir, String script) throws Exception {
        Process p = new ProcessBuilder("bash", "-c", PRELUDE + script).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
        return out.strip();
    }

    private static NodeId node(Path r, int rev) throws Exception {
        return NodeId.fromHex(sh(r, "hg log -r " + rev + " -T '{node}'"));
    }

    /** 0 root, 1 destination (adds x), 2 source (changes line 3 of a), 3 the same change made separately on the destination side (grafting 2 gives an empty result). */
    private static Path repo(Path work) throws Exception {
        Path r = Files.createDirectories(work.resolve("r"));
        sh(r, "hg init .\ntext > a; c base\necho x > x; c dest\nat 0; sed -i 's/line 3/SRC/' a; c src\n"
                + "at 1; sed -i 's/line 3/SRC/' a; c same\n");
        return r;
    }

    @Test
    void logSourceNoteAppendsTheGraftedFromLineToTheDescription() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("graftopt");
        try {
            Path r = repo(work);
            NodeId src = node(r, 2);
            try (Hg hg = Hg.open(r)) {
                var plain = (GraftOutcome.Applied) hg.graft().setDestination(node(r, 1)).setSources(List.of(src)).setUser(USER).setDate(WHEN).setDryRun(true).call();
                var noted = (GraftOutcome.Applied) hg.graft().setDestination(node(r, 1)).setSources(List.of(src)).setUser(USER).setDate(WHEN)
                        .setLogSourceNote(true).setDryRun(true).call();
                // the description differs, so the node to be created differs
                assertThat(noted.steps().get(0).result()).isNotEqualTo(plain.steps().get(0).result());
                var real = (GraftOutcome.Applied) hg.graft().setDestination(node(r, 1)).setSources(List.of(src)).setUser(USER).setDate(WHEN)
                        .setLogSourceNote(true).call();
                NodeId made = real.steps().get(0).result();
                assertThat(made).isEqualTo(noted.steps().get(0).result());
                String desc = sh(r, "hg log -r " + made.toHex() + " -T '{desc}'");
                assertThat(desc).isEqualTo("src\n(grafted from " + src.toHex() + ")");
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void skipEmptyDoesNotCreateAChangesetForAnEmptyResult() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("graftskip");
        try {
            Path r = repo(work);
            NodeId src = node(r, 2);
            NodeId dest = node(r, 3);
            try (Hg hg = Hg.open(r)) {
                var kept = hg.graft().setDestination(dest).setSources(List.of(src)).setUser(USER).setDate(WHEN).setDryRun(true).call();
                assertThat(kept).isInstanceOf(GraftOutcome.Applied.class);
                var step = ((GraftOutcome.Applied) kept).steps().get(0);
                assertThat(step.emptyResult()).isTrue();
                assertThat(step.result()).as("기본은 빈 changeset 을 만든다").isNotNull();
                var skipped = hg.graft().setDestination(dest).setSources(List.of(src)).setUser(USER).setDate(WHEN).setSkipEmpty(true).call();
                assertThat(skipped).isInstanceOf(GraftOutcome.NoChange.class);
                assertThat(((GraftOutcome.NoChange) skipped).emptySources()).containsExactly(src);
            }
            assertThat(sh(r, "hg log -T '{rev}\\n' | wc -l")).isEqualTo("4");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
