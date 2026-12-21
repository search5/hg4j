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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Even if deleting the file fails while releasing a lock, the same process can write to that repository again. */
@SuppressWarnings("try")
class LockReleaseFailureTest {
    @Test
    void aLockThatCouldNotBeRemovedIsTakenAgainByThisProcess() throws Exception {
        Path dir = SafeFiles.newTempDir("lockrel");
        try {
            Path lock = dir.resolve("lock");
            RepoLock held = RepoLock.acquire(lock, 0);
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("r-x------"));
            try {
                assumeTrue(!Files.isWritable(dir), "root 는 권한을 무시한다");
                held.close();
                assertThat(Files.exists(lock, LinkOption.NOFOLLOW_LINKS)).isTrue();
            } finally {
                Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
            }
            try (RepoLock again = RepoLock.acquire(lock, 0)) {
                assertThat(RepoLock.ownerOf(lock)).contains(RepoLock.selfOwner());
            }
            assertThat(Files.exists(lock, LinkOption.NOFOLLOW_LINKS)).isFalse();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void anotherThreadOfThisProcessStillCannotTakeAHeldLock() throws Exception {
        Path dir = SafeFiles.newTempDir("lockrel");
        try {
            Path lock = dir.resolve("lock");
            try (RepoLock held = RepoLock.acquire(lock, 0)) {
                Thread t = new Thread(() -> assertThatThrownBy(() -> RepoLock.acquire(lock, 0)).isInstanceOf(TxnException.class));
                t.start();
                t.join();
                assertThat(RepoLock.heldByCurrentThread(lock)).isTrue();
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
