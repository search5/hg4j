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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.lfs.LfsMode;
import io.github.search5.hg4j.model.LfsFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Changeset selection of {@code Hg.lfsFiles()} (null node, null revision, secret, prefix). The same selection is checked against real hg
 * (the standard 7.2 and the Rust 7.2.4 build) by running {@code files -r SELECTION "set:lfs()"} on the same repository. Secret changesets are not hidden in hg;
 * they are hidden only in this server's default scope (S11 V-1), an intended difference (a default-scope handle answers as an unknown revision, and its sibling handle that includes secret reads it).
 */
@Tag("serial")
class LfsFilesRevisionSelectorHgTest {
    private static List<String> paths(List<LfsFile> files) {
        return files.stream().map(LfsFile::path).toList();
    }

    private static List<LfsFile> list(Hg hg, RevisionSelector sel, LfsMode mode) throws Exception {
        return hg.lfsFiles().setRevision(sel).setMode(mode).call();
    }

    private static String hgFiles(String hg, Path repo, String rev) throws Exception {
        TestHg.Out o = TestHg.runWith(hg, repo, "files", "-r", rev, "set:lfs()");
        return "rc=" + (o.rc() == 0 ? 0 : o.rc() == 1 ? 1 : 255) + " " + o.out().trim().replace('\n', ',');
    }

    @Test
    void zeroNodeNullRevisionSecretAndPrefixesBehaveLikeRealHgExceptSecretHiding() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("lfsrevsel-");
        try {
            Path repo = dir.resolve("r");
            assertThat(TestHg.run(dir, "init", repo.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
            Files.writeString(repo.resolve(".hg/hgrc"),
                    "[extensions]\nlfs=\n[lfs]\nthreshold=20\nusercache=" + dir.resolve("uc") + "\nurl=null://\n");
            Files.writeString(repo.resolve("a"), "hello hello hello big\n");
            Files.writeString(repo.resolve("p"), "plain\n");
            assertThat(TestHg.run(repo, "commit", "-Aqm", "one", "-d", "1 0").rc()).isZero();
            Files.writeString(repo.resolve("a"), "second second second\n");
            Files.writeString(repo.resolve("z"), "zzzzzzzzzzzzzzzzzzzzzzzzzzzzzz\n");
            assertThat(TestHg.run(repo, "commit", "-Aqm", "two", "-d", "2 0").rc()).isZero();
            assertThat(TestHg.run(repo, "phase", "--force", "--secret", "-r", "1").rc()).isZero();
            String n0 = TestHg.run(repo, "log", "-r", "0", "-T", "{node}").out().trim();
            String n1 = TestHg.run(repo, "log", "-r", "1", "-T", "{node}").out().trim();

            String[] hgs = TestHg.rustAvailable() ? new String[] {"/usr/bin/hg", TestHg.RUST} : new String[] {"/usr/bin/hg"};
            for (String hg : hgs) {
                // hg: the null revision gives an empty list (exit code 1), the zero node is also the null revision, a unique prefix resolves, and a secret revision is visible
                assertThat(hgFiles(hg, repo, "null")).as(hg).isEqualTo("rc=1 ");
                assertThat(hgFiles(hg, repo, "0000000000000000000000000000000000000000")).as(hg).isEqualTo("rc=1 ");
                assertThat(hgFiles(hg, repo, n0.substring(0, 12))).as(hg).isEqualTo("rc=0 a");
                assertThat(hgFiles(hg, repo, n1)).as(hg).isEqualTo("rc=0 a,z");
            }

            try (Hg hg = Hg.open(repo)) {
                for (LfsMode mode : LfsMode.values()) {
                    assertThat(list(hg, new RevisionSelector.NullRevision(), mode)).as("null " + mode).isEmpty();
                    assertThat(list(hg, new RevisionSelector.Node(NodeId.zero()), mode)).as("영 node " + mode).isEmpty();
                    assertThat(list(hg, new RevisionSelector.HexPrefix(n0.substring(0, 12)), mode).stream().map(LfsFile::path))
                            .as("접두 " + mode).containsExactly("a");
                    assertThat(list(hg, new RevisionSelector.Node(NodeId.fromHex(n0)), mode)).hasSize(1);
                }
                // in the default scope a secret revision does not exist (for every way of selecting it)
                assertThatThrownBy(() -> list(hg, new RevisionSelector.Node(NodeId.fromHex(n1)), LfsMode.ALL))
                        .isInstanceOf(HgLookupException.class);
                assertThatThrownBy(() -> list(hg, new RevisionSelector.HexPrefix(n1.substring(0, 12)), LfsMode.CHANGED_BY))
                        .isInstanceOf(HgLookupException.class);
                assertThatThrownBy(() -> list(hg, new RevisionSelector.Rev(1), LfsMode.ALL)).isInstanceOf(HgLookupException.class);
                // the sibling handle that includes secret reads with the same selection (the same result as hg)
                try (Hg sec = hg.includingSecret()) {
                    assertThat(paths(list(sec, new RevisionSelector.Node(NodeId.fromHex(n1)), LfsMode.ALL))).containsExactly("a", "z");
                    assertThat(paths(list(sec, new RevisionSelector.HexPrefix(n1.substring(0, 12)), LfsMode.CHANGED_BY)))
                            .containsExactly("a", "z");
                    assertThat(paths(list(sec, new RevisionSelector.Rev(1), LfsMode.ALL))).containsExactly("a", "z");
                }
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
