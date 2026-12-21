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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S03 K-18a: whether a repository counts as a "generaldelta repository" for {@code server.bundle1gd} is decided by whether the effective requirements contain {@code generaldelta}.
 * Eight repository shapes are compared with whether a real hg server with {@code bundle1gd=false} refuses a bundle1 pull. Skipped when no real hg is available.
 */
class Bundle1GdRepoShapesHgTest {
    private static final String[] SHARE = {"--config", "extensions.share="};

    @Test
    void theEffectiveRequirementDecides() throws Exception {
        assumeTrue(TestHg.available());
        Path w = SafeFiles.newTempDir("b1gdshape");
        try {
            String[][] sources = {
                {"plain"}, {"oldstore", "format.usestore=false"}, {"nosafe", "format.use-share-safe=false"},
                {"nogd", "format.usegeneraldelta=false", "format.sparse-revlog=false"},
                {"nogdnosafe", "format.usegeneraldelta=false", "format.sparse-revlog=false", "format.use-share-safe=false"}};
            List<String> repos = new ArrayList<>();
            for (String[] s : sources) {
                List<String> args = new ArrayList<>();
                for (int i = 1; i < s.length; i++) {
                    args.add("--config");
                    args.add(s[i]);
                }
                args.add("init");
                args.add(s[0]);
                TestHg.Out o = TestHg.run(w, args.toArray(String[]::new));
                assertThat(o.rc()).as(o.out()).isZero();
                Path r = w.resolve(s[0]);
                Files.writeString(r.resolve("x"), "x\n");
                assertThat(TestHg.run(r, "commit", "-Aqm", "x").rc()).isZero();
                repos.add(s[0]);
            }
            for (String src : new String[] {"plain", "nosafe", "nogd"}) {
                TestHg.Out o = TestHg.run(w, SHARE[0], SHARE[1], "share", "-U", src, "sh-" + src);
                assertThat(o.rc()).as(o.out()).isZero();
                repos.add("sh-" + src);
            }
            int rejected = 0;
            for (String name : repos) {
                Path repo = w.resolve(name);
                Files.writeString(repo.resolve(".hg/hgrc"), "[server]\nbundle1gd=false\n");
                Path wrap = w.resolve("wrap-" + name + ".sh");
                Files.writeString(wrap, "#!/bin/bash\ncd '" + repo + "' && HOME='" + w + "' exec /usr/bin/hg -R . serve --stdio\n");
                wrap.toFile().setExecutable(true);
                assertThat(TestHg.run(w, "init", "pull-" + name).rc()).isZero();
                TestHg.Out pulled = TestHg.run(w.resolve("pull-" + name), "--config", "devel.legacy.exchange=bundle1", "pull", "--ssh",
                        wrap.toString(), "ssh://h/r");
                boolean hgAllows = pulled.out().contains("added 1 changesets");
                RepoLayout layout = RepoLayout.open(repo);
                ServerSettings s = new ServerSettings(ConfigLoader.load(Map.of("HGRCPATH", ""), repo).config());
                assertThat(s.acceptsLegacyBundle(false, layout.has("generaldelta"))).as(name + ": " + pulled.out()).isEqualTo(hgAllows);
                rejected += hgAllows ? 0 : 1;
            }
            assertThat(repos).hasSize(8);
            assertThat(rejected).isEqualTo(5);
        } finally {
            SafeFiles.deleteTree(w);
        }
    }
}
