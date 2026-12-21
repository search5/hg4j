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
package io.github.search5.hg4j.internal.txn;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S03 H-32: the {@code prelock} environment of a fork run on the source has only the common variables and no {@code HG_SOURCE}, while {@code preoutgoing}
 * has {@code HG_SOURCE=clone} (confirmed by capturing the source-side environment of {@code hg clone} with standard 7.2).
 */
class ForkHookEnvTest {
    @Test
    void prelockHasNoSourceVariableWhilePreoutgoingHasClone() throws Exception {
        Path root = SafeFiles.newTempDir("fhe");
        try {
            Path repo = root.resolve("r");
            OpenOptions o = OpenOptions.defaults()
                    .environment(HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            try (Hg hg = Hg.init().setDirectory(repo).setOptions(o).call()) {
                hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("T <t@example.org>")).setMessage("a")
                        .setDate(OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC))
                        .addChange(new FileChange.Put("a.txt", FileContent.of("a\n".getBytes(StandardCharsets.UTF_8)), null)).call();
            }
            Files.writeString(repo.resolve(".hg/hgrc"),
                    "[hooks]\nprelock.t = env | grep '^HG_' | sort > ../pl.log\npreoutgoing.t = env | grep '^HG_' | sort > ../po.log\n",
                    StandardOpenOption.APPEND, StandardOpenOption.CREATE);
            try (Hg hg = Hg.open(repo, o)) {
                hg.fork().setDestination(root.resolve("d")).call();
            }
            List<String> pl = Files.readAllLines(root.resolve("pl.log"));
            assertThat(pl).containsExactly("HG_HOOKNAME=prelock.t", "HG_HOOKTYPE=prelock");
            List<String> po = Files.readAllLines(root.resolve("po.log"));
            assertThat(po).containsExactly("HG_HOOKNAME=preoutgoing.t", "HG_HOOKTYPE=preoutgoing", "HG_SOURCE=clone");
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    /**
     * S03 H-23b: a fork that moves only the visible changesets (built by pull because the source holds secret changesets) also runs the source's
     * {@code preoutgoing} and {@code outgoing} hooks exactly once each.
     */
    @Test
    void aForkThatSkipsSecretChangesetsRunsTheSourceOutgoingHooksOnce() throws Exception {
        Path root = SafeFiles.newTempDir("fhe2");
        try {
            Path repo = root.resolve("r");
            OpenOptions o = OpenOptions.defaults()
                    .environment(HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            try (Hg hg = Hg.init().setDirectory(repo).setOptions(o).call()) {
                var a = hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("T <t@example.org>")).setMessage("a")
                        .setDate(OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC))
                        .addChange(new FileChange.Put("a.txt", FileContent.of("a\n".getBytes(StandardCharsets.UTF_8)), null)).call().node();
                var b = hg.commit().setParent(new ParentSpec.Node(a)).setUser(new HgUser("T <t@example.org>")).setMessage("b")
                        .setDate(OffsetDateTime.of(2023, 11, 14, 22, 13, 21, 0, ZoneOffset.UTC))
                        .addChange(new FileChange.Put("b.txt", FileContent.of("b\n".getBytes(StandardCharsets.UTF_8)), null)).call().node();
                hg.phase().setRevisions(List.of(b)).setPhase(io.github.search5.hg4j.Phase.SECRET).setForce(true).call();
            }
            Files.writeString(repo.resolve(".hg/hgrc"),
                    "[hooks]\npreoutgoing.t = echo pre >> ../po2.log\noutgoing.t = echo out >> ../og2.log\n",
                    StandardOpenOption.APPEND, StandardOpenOption.CREATE);
            try (Hg hg = Hg.open(repo, o)) {
                hg.fork().setDestination(root.resolve("d")).call();
            }
            assertThat(Files.readAllLines(root.resolve("po2.log"))).containsExactly("pre");
            assertThat(Files.readAllLines(root.resolve("og2.log"))).containsExactly("out");
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
