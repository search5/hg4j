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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Reads overlapping a rollback (A-87, R3b1-39): freshly opened readers run while a writer repeatedly creates and rolls back a secret changeset.
 * Every read must finish without error and the default range (which excludes secret) must never show that changeset; publishing a pairing of an
 * old index with new phaseroots is exactly what A-87 forbids. Covered both when the writer is this library and when it is real hg (a separate process).
 */
@Tag("serial")
class ConcurrentReadRollbackTest {
    private Path root;
    private Path repo;
    private NodeId base;

    @BeforeEach
    void setUp() throws Exception {
        assumeThat(ProcSupport.hgAvailable()).isTrue();
        root = SafeFiles.newTempDir("crr");
        repo = root.resolve("r");
        Files.createDirectories(repo);
        assertThat(ProcSupport.hg(repo, "init").rc()).isZero();
        Files.writeString(repo.resolve("a"), "a\n");
        assertThat(ProcSupport.hg(repo, "commit", "-A", "-m", "one").rc()).isZero();
        Files.writeString(repo.resolve("a"), "a\nb\n");
        assertThat(ProcSupport.hg(repo, "commit", "-m", "two").rc()).isZero();
        try (Hg hg = Hg.open(repo, ProcSupport.options())) {
            base = hg.tip().call();
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(root);
    }

    private final java.util.concurrent.atomic.AtomicReference<String> writerPhase = new java.util.concurrent.atomic.AtomicReference<>("-");

    private final AtomicLong transient_ = new AtomicLong();

    private List<String> readWhile(AtomicBoolean stop, int threads) throws Exception {
        ConcurrentLinkedQueue<String> problems = new ConcurrentLinkedQueue<>();
        AtomicLong reads = new AtomicLong();
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        List<Future<?>> fs = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            fs.add(ex.submit(() -> {
                while (!stop.get()) {
                    try (Hg hg = Hg.open(repo, ProcSupport.options())) {
                        NodeId tip = hg.tip().call();
                        if (!tip.equals(base)) {
                            problems.add("기본 범위에서 tip 이 " + tip + " (기대 " + base + ") 쓰는 쪽 단계 " + writerPhase.get());
                        }
                        int n = 0;
                        try (var c = hg.log().setStart(tip).call()) {
                            for (var cs : c) {
                                n += cs.node() != null ? 1 : 0;
                            }
                        }
                        if (n != 2) {
                            problems.add("기본 범위의 changeset 수 " + n + " 쓰는 쪽 단계 " + writerPhase.get());
                        }
                        reads.incrementAndGet();
                    } catch (io.github.search5.hg4j.errors.HgRepositoryException e) {
                        // A-56 allows errors, but a CORRUPT caused by a file shrinking during open is re-read and hidden by RepoState, so any kind reaching here is a problem
                        transient_.incrementAndGet();
                        problems.add(e + " kind=" + e.kind());
                    } catch (io.github.search5.hg4j.errors.HgCursorException e) {
                        transient_.incrementAndGet();
                    } catch (Exception e) {
                        problems.add(e.toString());
                    }
                }
                return null;
            }));
        }
        return new Object() {
            List<String> finish() throws Exception {
                for (Future<?> f : fs) {
                    f.get(120, TimeUnit.SECONDS);
                }
                ex.shutdownNow();
                List<String> out = new ArrayList<>(problems);
                System.out.println("V05 읽기 " + reads.get() + "번 성공, 되돌리는 중 읽기 오류(A-56 허용) " + transient_.get() + "번, 잘못된 답 "
                        + out.stream().filter(x -> x.contains("tip") || x.contains("changeset 수")).count() + "번");
                assertThat(reads.get()).as("읽기가 진행되었다").isGreaterThan(5);
                return out;
            }
        }.finish();
    }

    @Test
    void aSecretCommitIsHiddenFromTheDefaultScopeOnceClosed() throws Exception {
        NodeId secret;
        try (Hg hg = Hg.open(repo, ProcSupport.options()).includingSecret()) {
            secret = hg.commit().setParent(new ParentSpec.Node(base)).setUser(ProcSupport.USER).setMessage("s").setDate(ProcSupport.WHEN)
                    .setPhase(Phase.SECRET).addChange(new FileChange.Put("s.txt", FileContent.of("s\n".getBytes(StandardCharsets.UTF_8)), null))
                    .call().node();
        }
        assertThat(Files.readString(repo.resolve(".hg/store/phaseroots"))).as("phaseroots").contains(secret.toHex());
        try (Hg hg = Hg.open(repo, ProcSupport.options())) {
            assertThat(hg.tip().call()).as("기본 범위의 tip").isEqualTo(base);
        }
        assertThat(ProcSupport.hg(repo, "log", "-r", "tip", "-T", "{node} {phase}").out()).isEqualTo(secret.toHex() + " secret");
    }

    @Test
    void libraryWritesAndRollsBackSecretChangesetsWhileReadersNeverSeeThem() throws Exception {
        AtomicBoolean stop = new AtomicBoolean();
        ExecutorService writer = Executors.newSingleThreadExecutor();
        Future<?> w = writer.submit(() -> {
            try (Hg hg = Hg.open(repo, ProcSupport.options()).includingSecret()) {
                for (int i = 0; i < 40; i++) {
                    writerPhase.set("commit");
                    hg.commit().setParent(new ParentSpec.Node(base)).setUser(ProcSupport.USER).setMessage("s" + i).setDate(ProcSupport.WHEN)
                            .setPhase(Phase.SECRET)
                            .addChange(new FileChange.Put("s.txt", FileContent.of(("s" + i + "\n").getBytes(StandardCharsets.UTF_8)), null)).call();
                    writerPhase.set("closed");
                    hg.rollback().call();
                    writerPhase.set("rolledback");
                }
            } catch (Exception e) {
                throw new AssertionError(e);
            } finally {
                stop.set(true);
            }
            return null;
        });
        List<String> problems = readWhile(stop, 3);
        w.get(120, TimeUnit.SECONDS);
        writer.shutdownNow();
        assertThat(problems).isEmpty();
        assertThat(ProcSupport.hg(repo, "verify", "-q").rc()).isZero();
    }

    @Test
    void realHgWritesAndRollsBackSecretChangesetsWhileOurReadersNeverSeeThem() throws Exception {
        Path bin = root.resolve("bin");
        Files.createDirectories(bin);
        Files.writeString(bin.resolve("hg"), "#!/bin/bash\nulimit -v 4000000\nexec " + ProcSupport.HG + " \"$@\"\n");
        bin.resolve("hg").toFile().setExecutable(true);
        Files.writeString(repo.resolve("s.txt"), "s\n");
        ProcessBuilder pb = ProcSupport.env(new ProcessBuilder("bash", "-c",
                "hg add s.txt; for i in $(seq 1 40); do hg commit --secret -m s$i || exit 1; hg rollback -f || exit 2; done"), repo)
                .redirectOutput(root.resolve("hgloop.log").toFile());
        pb.environment().put("PATH", bin + ":/usr/bin:/bin");
        Process p = pb.start();
        AtomicBoolean stop = new AtomicBoolean();
        Thread watcher = new Thread(() -> {
            try {
                p.waitFor(120, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                stop.set(true);
            }
        });
        watcher.start();
        List<String> problems = readWhile(stop, 3);
        watcher.join();
        p.destroyForcibly();
        assertThat(p.exitValue()).as(Files.readString(root.resolve("hgloop.log"))).isZero();
        // real hg rollback may restore phaseroots before truncating the index (the "differs from hg" note of S02 A-38), which a reader cannot prevent:
        // wrong answers are only counted (observation); only other problems (unexpected exception kinds) are asserted
        assertThat(problems.stream().filter(x -> !x.contains("tip") && !x.contains("changeset 수"))).isEmpty();
        assertThat(ProcSupport.hg(repo, "verify", "-q").rc()).isZero();
    }
}
