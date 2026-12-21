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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.query.BranchCache;
import io.github.search5.hg4j.internal.query.HeapInjection;
import io.github.search5.hg4j.model.BranchCacheWarmResult.State;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S01 BC-13, S11 H-8b: deadline and cancellation of {@code warmBranchCache}. Both are honored during the computation and while waiting
 * for the lock; when interrupted, neither a cache file nor a temporary file is created and an existing file is left as is. Serial
 * because the injection point ({@code stop.poll}) is JVM-wide.
 */
@Tag("serial")
class WarmBranchCacheCancelTest {
    private Path root;
    private Path repo;
    private int seq;

    private static OpenOptions options(Duration lockTimeout) {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .limits(HgLimits.builder().lockTimeout(lockTimeout).build()).build());
    }

    private Path cache() {
        return repo.resolve(".hg/cache/" + BranchCache.FILE_NAME);
    }

    private void grow(int size) throws Exception {
        seq++;
        try (Hg hg = Hg.open(repo, options(Duration.ZERO))) {
            ParentSpec parent = seq == 1 ? new ParentSpec.Root() : new ParentSpec.Node(hg.tip().call());
            hg.commit().setParent(parent).setUser(new HgUser("t <t@example.org>")).setMessage("x".repeat(size))
                    .addChange(new FileChange.Put("f" + seq, FileContent.of(new byte[] {(byte) seq}), null)).call();
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        root = SafeFiles.newTempDir("warmcancel");
        repo = root.resolve("r");
        Hg.init().setDirectory(repo).setOptions(options(Duration.ZERO)).call().close();
    }

    @AfterEach
    void tearDown() throws Exception {
        HeapInjection.at = null;
        Thread.interrupted();
        SafeFiles.deleteTree(root);
    }

    private static void slow() {
        HeapInjection.at = name -> {
            if (name.equals("stop.poll")) {
                try {
                    Thread.sleep(40);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return false;
        };
    }

    private List<String> cacheDir() throws Exception {
        try (Stream<Path> s = Files.list(repo.resolve(".hg/cache"))) {
            List<String> out = new ArrayList<>();
            s.forEach(p -> out.add(p.getFileName().toString()));
            out.sort(null);
            return out;
        }
    }

    @Test
    void aDeadlineDuringTheComputationWritesNothing() throws Exception {
        grow(300_000);
        Files.delete(cache());
        List<String> before = cacheDir();
        try (Hg hg = Hg.open(repo, options(Duration.ZERO))) {
            slow();
            assertThatThrownBy(() -> hg.warmBranchCache().setTimeout(Duration.ofMillis(30)).call())
                    .isInstanceOf(HgCancelledException.class)
                    .satisfies(e -> assertThat(((HgCancelledException) e).kind()).isEqualTo(HgErrorKind.TIMEOUT));
            assertThat(cache()).doesNotExist();
            assertThat(cacheDir()).as("부분 파일과 임시 파일이 없다").isEqualTo(before);
            assertThat(repo.resolve(".hg/store/lock")).doesNotExist();
            assertThat(repo.resolve(".hg/wlock")).doesNotExist();
            HeapInjection.at = null;
            assertThat(hg.warmBranchCache().setTimeout(Duration.ofMinutes(5)).call().state()).as("끊긴 뒤에도 같은 핸들이 정상")
                    .isEqualTo(State.CREATED);
        }
    }

    @Test
    void anOlderFileSurvivesAnInterruptedUpdate() throws Exception {
        grow(300_000);
        byte[] old = Files.readAllBytes(cache());
        grow(1000);
        Files.write(cache(), old);
        try (Hg hg = Hg.open(repo, options(Duration.ZERO))) {
            HeapInjection.at = name -> {
                if (name.equals("stop.poll")) {
                    Thread.currentThread().interrupt(); // cancel in the middle of the call
                }
                return false;
            };
            assertThatThrownBy(() -> hg.warmBranchCache().call()).isInstanceOf(HgCancelledException.class)
                    .satisfies(e -> assertThat(((HgCancelledException) e).kind()).isEqualTo(HgErrorKind.CANCELLED));
            assertThat(Thread.currentThread().isInterrupted()).as("인터럽트 표시를 지우지 않는다").isTrue();
            Thread.interrupted();
            HeapInjection.at = null;
            assertThat(Files.readAllBytes(cache())).isEqualTo(old);
            assertThat(hg.warmBranchCache().call().state()).isEqualTo(State.UPDATED);
        }
    }

    @Test
    void aMonitorCancelStopsAndEveryTaskIsClosed() throws Exception {
        grow(300_000);
        Files.delete(cache());
        List<String> events = new ArrayList<>();
        HgProgressMonitor mon = new HgProgressMonitor() {
            @Override
            public void beginTask(String title, long totalWork) {
                events.add("begin " + title);
            }

            @Override
            public void endTask() {
                events.add("end");
            }

            @Override
            public boolean isCancelled() {
                return true;
            }
        };
        try (Hg hg = Hg.open(repo, options(Duration.ZERO))) {
            assertThatThrownBy(() -> hg.warmBranchCache().setProgressMonitor(mon).call()).isInstanceOf(HgCancelledException.class)
                    .satisfies(e -> assertThat(((HgCancelledException) e).kind()).isEqualTo(HgErrorKind.CANCELLED));
            assertThat(cache()).doesNotExist();
            assertThat(events).containsExactly("begin branch cache", "end");
            events.clear();
            HgProgressMonitor ok = new HgProgressMonitor() {
                @Override
                public void beginTask(String title, long totalWork) {
                    events.add("begin " + title);
                }

                @Override
                public void endTask() {
                    events.add("end");
                }

                @Override
                public boolean isCancelled() {
                    return false;
                }
            };
            assertThat(hg.warmBranchCache().setProgressMonitor(ok).call().state()).isEqualTo(State.CREATED);
            assertThat(events).containsExactly("begin branch cache", "end");
        }
    }

    @Test
    void theDeadlineIsHeardWhileWaitingForTheLock() throws Exception {
        grow(300_000);
        Files.delete(cache());
        Files.createSymbolicLink(repo.resolve(".hg/store/lock"), Path.of("otherhost:1")); // lock held by another host: it is not broken as stale
        try (Hg hg = Hg.open(repo, options(Duration.ofSeconds(60)))) {
            long t0 = System.nanoTime();
            assertThatThrownBy(() -> hg.warmBranchCache().setTimeout(Duration.ofMillis(300)).call())
                    .isInstanceOf(HgCancelledException.class)
                    .satisfies(e -> assertThat(((HgCancelledException) e).kind()).isEqualTo(HgErrorKind.TIMEOUT));
            assertThat(Duration.ofNanos(System.nanoTime() - t0)).as("잠금 한도(60초)가 아니라 마감에 멈춘다").isLessThan(Duration.ofSeconds(20));
            assertThat(cache()).doesNotExist();
            assertThatThrownBy(() -> hg.warmBranchCache().setTimeout(Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
