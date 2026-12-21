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

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** S02 A-85a: restoring a copy writes no new data (it rolls back even on a full disk). */
class RestoreWithoutCopyTest {
    @TempDir
    Path dir;

    private static Object inode(Path p) throws Exception {
        return Files.getAttribute(p, "unix:ino");
    }

    @Test
    void restoreReusesTheBackupAndLeavesNoTempName() throws Exception {
        Path target = Files.writeString(dir.resolve("f"), "old");
        Object original = inode(target);
        Path backup = Files.createLink(dir.resolve("bck"), target);
        Path replacement = Files.writeString(dir.resolve("new"), "split");
        FileOps.move(replacement, target);

        FileOps.restoreFrom(backup, target);

        assertThat(target).hasContent("old");
        assertThat(inode(target)).isEqualTo(original);
        // shape of dying before the swap: the target and the copy are already the same file
        FileOps.restoreFrom(backup, target);
        assertThat(target).hasContent("old");
        assertThat(dir.toFile().list()).containsExactlyInAnyOrder("f", "bck");
    }

    @Test
    void truncatingARestoredFileKeepsItsInodeOnlyWhenNobodyElseHoldsIt() throws Exception {
        Path target = Files.writeString(dir.resolve("f"), "old-appended");
        Path backup = Files.createLink(dir.resolve("bck"), target);
        Object original = inode(target);

        FileOps.truncateRestored(target, backup, 3);

        assertThat(target).hasContent("old");
        assertThat(inode(target)).isEqualTo(original);

        Files.writeString(target, "old-appended");
        Path fork = Files.createLink(dir.resolve("fork"), target);
        FileOps.truncateRestored(target, backup, 3);
        assertThat(target).hasContent("old");
        assertThat(fork).hasContent("old-appended");
    }
}
