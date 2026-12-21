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
package io.github.search5.hg4j.internal.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * S04 E-89 cross test: a real hg client reads the {@code reply:changegroup} and {@code reply:pushkey} parts of our server (which put their parameters in the advisory column)
 * and completes both a push and a bookmark push successfully. Verified with the standard 7.2 client.
 */
@Tag("serial")
class PushReplyColumnsHgTest {
    private static S06Scenes.Run hg(String bin, Path dir, Path cwd, String... args) throws Exception {
        return ContainerFx.hg(bin, dir, cwd, args);
    }

    private static void ok(S06Scenes.Run r, String what) {
        assertThat(r.code()).as(what + "\n" + r.out() + r.err()).isZero();
    }

    private void pushes(String bin) throws Exception {
        try (ContainerFx fx = ContainerFx.empty(new TomcatContainerTest().maker())) {
            Path dir = fx.dir;
            Path c = dir.resolve("c");
            ok(hg(bin, dir, dir, "init", c.toString()), "init");
            Files.writeString(c.resolve("f"), "v\n");
            ok(hg(bin, dir, c, "-R", c.toString(), "commit", "-Am", "one", "-d", "1 0", "-q"), "commit");
            ok(hg(bin, dir, c, "-R", c.toString(), "bookmark", "bm"), "bookmark");
            S06Scenes.Run push = hg(bin, dir, c, "-R", c.toString(), "push", "-B", "bm", fx.url("alice"));
            ok(push, "push");
            String all = push.out() + push.err();
            assertThat(all).contains("added 1 changesets").contains("exporting bookmark bm");
            assertThat(all).doesNotContain("abort").doesNotContain("unknown exception");
            S06Scenes.Run bm = S06Scenes.hg(S06Scenes.HG, dir, null, List.of("-R", fx.repo.toString(), "bookmarks"), 60);
            assertThat(bm.out()).contains("bm");
            assertThat(fx.app.failures).isEmpty();
        }
    }

    @Test
    void standardHgClientReadsOurReplyParts() throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        pushes(S06Scenes.HG);
    }
}
