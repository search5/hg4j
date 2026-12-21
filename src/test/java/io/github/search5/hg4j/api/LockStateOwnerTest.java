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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.LockState;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import io.github.search5.hg4j.FileContent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S02 A-14a: the exception of every public command that ends in a lock timeout carries the owner in a structured lockState. */
class LockStateOwnerTest {
    private Path root;
    private Path repo;
    private Path other;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .addressPolicy(io.github.search5.hg4j.transport.AddressPolicy.builder().allowLocalSources(true).build())
                .limits(HgLimits.builder().lockTimeout(Duration.ZERO).build()).build());
    }

    private static void seed(Path dir) throws Exception {
        Hg.init().setDirectory(dir).setOptions(options()).call().close();
        try (Hg hg = Hg.open(dir, options())) {
            hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("t <t@example.org>")).setMessage("m")
                    .addChange(new FileChange.Put("f", FileContent.of(new byte[] {1}), null)).call();
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        root = SafeFiles.newTempDir("lockstate");
        repo = root.resolve("r");
        other = root.resolve("o");
        seed(repo);
        seed(other);
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(root);
    }

    private void storeLockedBy(String owner) throws Exception {
        Files.createSymbolicLink(repo.resolve(".hg/store/lock"), Path.of(owner));
    }

    private static HgRepositoryException locked(Callable<?> c) {
        try {
            c.call();
        } catch (HgRepositoryException e) {
            assertThat(e.kind()).isEqualTo(HgErrorKind.LOCKED);
            return e;
        } catch (Exception e) {
            throw new AssertionError("not a LOCKED repository exception: " + e, e);
        }
        throw new AssertionError("no exception");
    }

    private static void assertOwner(HgRepositoryException e, LockState.Kind kind, String host, Long pid) {
        LockState s = e.lockState();
        assertThat(s).as("lockState").isNotNull();
        assertThat(s.kind()).isEqualTo(kind);
        assertThat(s.ownerHost()).isEqualTo(host);
        assertThat(s.ownerPid()).isEqualTo(pid);
        assertThat(s.stale()).isFalse();
        // A-13: the owner is not in the message
        assertThat(e.getMessage()).doesNotContain(host).doesNotContain(String.valueOf(pid));
    }

    @Test
    void everyCommandThatWaitsOnTheStoreLockCarriesTheOwner() throws Exception {
        storeLockedBy("otherhost:77");
        Path bundle = root.resolve("b.hg");
        try (Hg o = Hg.open(other, options())) {
            o.bundle().setOutput(bundle).setAll(true).call();
        }
        try (Hg hg = Hg.open(repo, options())) {
            List<Callable<?>> calls = List.of(
                    () -> hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("t <t@example.org>")).setMessage("x")
                            .addChange(new FileChange.Put("g", FileContent.of(new byte[] {2}), null)).call(),
                    () -> hg.rebuildFncache().call(),
                    () -> hg.pull().setSource(other.toString()).call(),
                    () -> hg.unbundle().setSource(bundle).call(),
                    () -> hg.warmBranchCache().call());
            for (Callable<?> c : calls) {
                assertOwner(locked(c), LockState.Kind.STORE, "otherhost", 77L);
            }
        }
    }

    @Test
    void recoverVerifyAndForkCarryTheOwner() throws Exception {
        storeLockedBy("otherhost:78");
        try (Hg hg = Hg.open(repo, options())) {
            assertOwner(locked(() -> hg.recover().call()), LockState.Kind.STORE, "otherhost", 78L);
            assertOwner(locked(() -> hg.verify().call()), LockState.Kind.STORE, "otherhost", 78L);
            assertOwner(locked(() -> hg.fork().setDestination(root.resolve("fork")).call()), LockState.Kind.STORE, "otherhost", 78L);
        }
    }

    @Test
    void aStreamBundleWaitsOnTheStoreLockAndCarriesTheOwner() throws Exception {
        storeLockedBy("otherhost:80");
        try (Hg hg = Hg.open(repo, options())) {
            assertOwner(locked(() -> hg.bundle().setOutput(root.resolve("s.hg"))
                    .setSpec(io.github.search5.hg4j.transport.BundleSpec.parse("none-v2;stream=v2")).setAll(true).call()),
                    LockState.Kind.STORE, "otherhost", 80L);
        }
    }

    @Test
    void theWorkingCopyLockIsReportedAsWorkingCopyAndAnUnreadablePidIsNull() throws Exception {
        Files.createSymbolicLink(repo.resolve(".hg/wlock"), Path.of("otherhost/ns:abc"));
        try (Hg hg = Hg.open(repo, options())) {
            HgRepositoryException e = locked(() -> hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("t <t@example.org>"))
                    .setMessage("x").addChange(new FileChange.Put("g", FileContent.of(new byte[] {2}), null)).call());
            LockState s = e.lockState();
            assertThat(s).isNotNull();
            assertThat(s.kind()).isEqualTo(LockState.Kind.WORKING_COPY);
            assertThat(s.ownerHost()).isEqualTo("otherhost/ns");
            assertThat(s.ownerPid()).isNull();
        }
    }

    @Test
    void theValueCanBeGivenBackToBreakLock() throws Exception {
        storeLockedBy("otherhost:79");
        try (Hg hg = Hg.open(repo, options())) {
            HgRepositoryException e = locked(() -> hg.rebuildFncache().call());
            assertThat(hg.breakLock().setExpected(e.lockState()).call().broken()).isEqualTo(e.lockState());
            assertThat(repo.resolve(".hg/store/lock")).doesNotExist();
        }
    }

    @Test
    void anUnreadableOwnerGivesNoLockState() throws Exception {
        Files.writeString(repo.resolve(".hg/store/lock"), ""); // a lock file without an owner text
        try (Hg hg = Hg.open(repo, options())) {
            HgRepositoryException e = locked(() -> hg.rebuildFncache().call());
            assertThat(e.lockState()).isNull();
        }
    }
}
