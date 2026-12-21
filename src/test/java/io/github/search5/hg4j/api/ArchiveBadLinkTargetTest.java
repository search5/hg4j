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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.query.ArchiveFormat;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import vectors.SafeFiles;

/** Item 560 11211 (S11 A-8a): a {@code files} archive of a symlink whose target text cannot be a file system name. */
class ArchiveBadLinkTargetTest {
    @ParameterizedTest
    @ValueSource(strings = {"a\0b"})
    void aLinkTargetThatCannotBeALinkFailsAsAPathErrorAndLeavesNothing(String target) throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path dir = SafeFiles.newTempDir("badlink-");
        // Commits through this library reject such targets, so the history is created with hg import instead
        assertThat(TestHg.run(dir, "init", "r").rc()).isZero();
        String hunk = target.isEmpty() ? "" : "--- /dev/null\n+++ b/l\n@@ -0,0 +1,1 @@\n+" + target + "\n\\ No newline at end of file\n";
        Path patch = Files.writeString(dir.resolve("p.diff"), "diff --git a/l b/l\nnew file mode 120000\n" + hunk);
        var imported = TestHg.run(dir.resolve("r"), "import", "-q", "--bypass", "-m", "m", patch.toString());
        assertThat(imported.rc()).as(imported.out()).isZero();
        try (Hg hg = Hg.open(dir.resolve("r"))) {
            var node = hg.tip().call();
            Path out = dir.resolve("out");
            assertThatThrownBy(() -> hg.archive().setRevision(node).setFormat(ArchiveFormat.FILES).setDestination(out).call())
                    .isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.PATH));
            assertThat(out).doesNotExist();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
