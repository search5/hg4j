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
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.query.BranchCache;
import io.github.search5.hg4j.model.BranchCacheWarmResult.State;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S01 BC-13: branch cache warming that an application calls explicitly. It is a write command; reads do not create the file. */
class WarmBranchCacheTest {
    private Path root;
    private Path repo;
    private int seq;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .limits(HgLimits.builder().lockTimeout(Duration.ZERO).build()).build());
    }

    private Path cache() {
        return repo.resolve(".hg/cache/" + BranchCache.FILE_NAME);
    }

    /** Commits with a large description so that the changelog index leaves inline form (a small repository otherwise does not write a cache: BC-3). */
    private void grow(int size) throws Exception {
        seq++;
        try (Hg hg = Hg.open(repo, options())) {
            ParentSpec parent = seq == 1 ? new ParentSpec.Root() : new ParentSpec.Node(hg.tip().call());
            hg.commit().setParent(parent).setUser(new HgUser("t <t@example.org>")).setMessage("x".repeat(size))
                    .addChange(new FileChange.Put("f" + seq, FileContent.of(new byte[] {(byte) seq}), null)).call();
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        root = SafeFiles.newTempDir("warmbc");
        repo = root.resolve("r");
        Hg.init().setDirectory(repo).setOptions(options()).call().close();
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(root);
    }

    @Test
    void createsTheFileOnceAndThenChangesNothing() throws Exception {
        grow(300_000);
        Files.delete(cache()); // delete what the write command created, so the repository is like one that has never been written
        try (Hg hg = Hg.open(repo, options())) {
            hg.branches().call(); // reads do not create the file (S11 D-5)
            assertThat(cache()).doesNotExist();
            assertThat(hg.warmBranchCache().call().state()).isEqualTo(State.CREATED);
            assertThat(cache()).exists();
            byte[] bytes = Files.readAllBytes(cache());
            long mtime = Files.getLastModifiedTime(cache()).toMillis();
            Thread.sleep(20);
            assertThat(hg.warmBranchCache().call().state()).isEqualTo(State.UNCHANGED);
            assertThat(Files.readAllBytes(cache())).isEqualTo(bytes);
            assertThat(Files.getLastModifiedTime(cache()).toMillis()).isEqualTo(mtime);
            assertThat(repo.resolve(".hg/store/lock")).doesNotExist();
            assertThat(repo.resolve(".hg/cache/" + BranchCache.FILE_NAME + ".tmp")).doesNotExist();
        }
    }

    @Test
    void anOlderFileIsUpdated() throws Exception {
        grow(300_000);
        byte[] old = Files.readAllBytes(cache());
        grow(1000);
        Files.write(cache(), old); // stale file (previous state)
        try (Hg hg = Hg.open(repo, options())) {
            assertThat(hg.warmBranchCache().call().state()).isEqualTo(State.UPDATED);
            assertThat(hg.warmBranchCache().call().state()).isEqualTo(State.UNCHANGED);
        }
    }

    @Test
    void whenTheCacheCannotBeUsedNothingIsWritten() throws Exception {
        grow(300_000);
        Files.delete(cache());
        Files.writeString(repo.resolve(".hg/store/phaseroots.pending"), ""); // BC-3: a marker of a write in progress means the cache is not written
        try (Hg hg = Hg.open(repo, options())) {
            assertThat(hg.warmBranchCache().call().state()).isEqualTo(State.UNAVAILABLE);
        }
        assertThat(cache()).doesNotExist();
    }

    @Test
    void aLeftoverJournalIsRefusedAndNothingIsWritten() throws Exception {
        grow(300_000);
        Files.delete(cache());
        Files.writeString(repo.resolve(".hg/store/journal"), "");
        try (Hg hg = Hg.open(repo, options())) {
            assertThatThrownBy(() -> hg.warmBranchCache().call()).isInstanceOf(HgRepositoryException.class)
                    .satisfies(e -> assertThat(((HgRepositoryException) e).kind()).isEqualTo(HgErrorKind.ABANDONED));
        }
        assertThat(cache()).doesNotExist();
        assertThat(repo.resolve(".hg/store/lock")).doesNotExist();
    }

    @Test
    void aHeldLockIsReportedAsLockedWithoutWriting() throws Exception {
        grow(300_000);
        Files.delete(cache());
        Files.createSymbolicLink(repo.resolve(".hg/store/lock"), Path.of("otherhost:1"));
        try (Hg hg = Hg.open(repo, options())) {
            assertThatThrownBy(() -> hg.warmBranchCache().call()).isInstanceOf(HgRepositoryException.class)
                    .satisfies(e -> assertThat(((HgRepositoryException) e).kind()).isEqualTo(HgErrorKind.LOCKED));
        }
        assertThat(cache()).doesNotExist();
    }

    @Test
    void aWriteFailureIsReportedNotSwallowed() throws Exception {
        assumeFalse("root".equals(System.getProperty("user.name")));
        grow(300_000);
        Files.delete(cache());
        Path dir = repo.resolve(".hg/cache");
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("r-xr-xr-x"));
        try (Hg hg = Hg.open(repo, options())) {
            assertThatThrownBy(() -> hg.warmBranchCache().call()).isInstanceOf(HgRepositoryException.class)
                    .satisfies(e -> assertThat(((HgRepositoryException) e).kind()).isEqualTo(HgErrorKind.IO));
        } finally {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        assertThat(cache()).doesNotExist();
    }
}
