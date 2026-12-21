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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S10 B-57c: a fork copy carries diverged names (such as {@code a@1}) over unchanged, like a local hg clone.
 * Forking a repository where only some changesets are visible (it has non-public changesets) gives the same result as forking one where all are visible.
 */
class ForkDivergentBookmarksTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static void run(boolean withSecret) throws Exception {
        Path work = SafeFiles.newTempDir("forkdiv");
        try {
            Path src = work.resolve("src");
            OpenOptions opts = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            Hg.init().setDirectory(src).setOptions(opts).call().close();
            try (Hg hg = Hg.open(src, opts)) {
                NodeId c1 = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("c1").setDate(WHEN)
                        .addChange(new FileChange.Put("a", FileContent.of("a\n".getBytes(StandardCharsets.UTF_8)), null)).call().node();
                if (withSecret) {
                    NodeId c2 = hg.commit().setParent(new ParentSpec.Node(c1)).setUser(USER).setMessage("c2").setDate(WHEN)
                            .addChange(new FileChange.Put("b", FileContent.of("b\n".getBytes(StandardCharsets.UTF_8)), null)).call().node();
                    hg.phase().setRevisions(List.of(c2)).setPhase(Phase.SECRET).setForce(true).call();
                }
                String hex = c1.toHex();
                Files.writeString(src.resolve(".hg/bookmarks"), hex + " a\n" + hex + " a@1\n" + hex + " b@x\n" + hex + " @1\n",
                        StandardCharsets.UTF_8);
                Path dst = work.resolve("dst");
                hg.fork().setDestination(dst).call();
                assertThat(Files.readAllLines(dst.resolve(".hg/bookmarks")).stream().map(l -> l.substring(41)).sorted().toList())
                        .containsExactly("@1", "a", "a@1", "b@x");
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void forkOfARepositoryWhoseChangesetsAreAllServedKeepsDivergentNames() throws Exception {
        run(false);
    }

    @Test
    void forkOfARepositoryWithASecretChangesetKeepsDivergentNames() throws Exception {
        run(true);
    }
}
