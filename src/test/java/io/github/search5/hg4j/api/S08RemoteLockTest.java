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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** R-2 (N33 A): while receiving from a slow remote the repository lock is not held; the data is applied under the lock only after it has been received. */
class S08RemoteLockTest {
    @Test
    void theRepositoryLockIsNotHeldWhileDownloading() throws Exception {
        assumeTrue(Files.isExecutable(Path.of(RemoteFixtures.HG)));
        RepoBundle repos = Vectors.bundle("S08", "repos.tar.xz");
        Path work = SafeFiles.newTempDir("s08lock-");
        try {
            S08VectorTest.copyTree(repos.master().resolve("src"), work.resolve("src"));
            S08VectorTest.copyTree(repos.master().resolve("empty"), work.resolve("dst"));
            HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
            try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, work.resolve("src"), java.util.List.of());
                    RemoteFixtures.Proxy proxy = new RemoteFixtures.Proxy(serve.port,
                            Map.of("delay_cmd", "getbundle", "delay_ms", 4000), Map.of());
                    Hg h = Hg.open(work.resolve("dst"), OpenOptions.defaults().environment(env))) {
                CompletableFuture<Integer> pull = CompletableFuture
                        .supplyAsync(() -> {
                            try {
                                return h.pull().setSource("http://127.0.0.1:" + proxy.port + "/").call().newNodes().size();
                            } catch (Exception e) {
                                throw new IllegalStateException(e);
                            }
                        });
                // while receiving (getbundle delayed by 4 seconds): there is no lock file
                for (int i = 0; i < 20 && !pull.isDone(); i++) {
                    TimeUnit.MILLISECONDS.sleep(100);
                    assertThat(work.resolve("dst/.hg/store/lock")).doesNotExist();
                    assertThat(Files.exists(work.resolve("dst/.hg/store/lock"), LinkOption.NOFOLLOW_LINKS)).isFalse();
                    assertThat(Files.exists(work.resolve("dst/.hg/wlock"), LinkOption.NOFOLLOW_LINKS)).isFalse();
                }
                assertThat(pull.isDone()).as("아직 받는 중").isFalse();
                assertThat(pull.get(60, TimeUnit.SECONDS)).isEqualTo(5);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** If the same changeset arrives in the meantime, it is re-checked inside the lock and the one already present is skipped, so the repository stays intact (R-2). */
    @Test
    void changesetsThatArrivedMeanwhileAreSkippedUnderTheLock() throws Exception {
        assumeTrue(Files.isExecutable(Path.of(RemoteFixtures.HG)));
        RepoBundle repos = Vectors.bundle("S08", "repos.tar.xz");
        Path work = SafeFiles.newTempDir("s08lock2-");
        try {
            S08VectorTest.copyTree(repos.master().resolve("src"), work.resolve("src"));
            S08VectorTest.copyTree(repos.master().resolve("empty"), work.resolve("dst"));
            HgEnvironment env = HgEnvironment.builder()
                    .addressPolicy(AddressPolicy.builder().allow("127.0.0.1").allowLocalSources(true).build()).build();
            try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, work.resolve("src"), java.util.List.of());
                    RemoteFixtures.Proxy proxy = new RemoteFixtures.Proxy(serve.port,
                            Map.of("delay_cmd", "getbundle", "delay_ms", 3000), Map.of());
                    Hg slow = Hg.open(work.resolve("dst"), OpenOptions.defaults().environment(env));
                    Hg fast = Hg.open(work.resolve("dst"), OpenOptions.defaults().environment(env))) {
                CompletableFuture<Integer> pull = CompletableFuture.supplyAsync(() -> {
                    try {
                        return slow.pull().setSource("http://127.0.0.1:" + proxy.port + "/").call().newNodes().size();
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                });
                TimeUnit.MILLISECONDS.sleep(800);
                // meanwhile the same changeset arrives first (a pull from a local source)
                assertThat(fast.pull().setSource(work.resolve("src").toString()).call().newNodes()).hasSize(5);
                assertThat(pull.get(60, TimeUnit.SECONDS)).isZero();
            }
            S08VectorTest.Run v = S08VectorTest.hg(work, S08VectorTest.repoArgs(work.resolve("dst"), "verify", "-q"));
            assertThat(v.rc()).as(v.out() + v.err()).isZero();
            assertThat(S08VectorTest.hg(work, S08VectorTest.repoArgs(work.resolve("dst"), "log", "-T", "{node|short}\n")).out()
                    .lines().count()).isEqualTo(5);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
