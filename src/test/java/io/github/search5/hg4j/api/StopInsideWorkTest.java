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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgCursorException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.HeapInjection;
import io.github.search5.hg4j.internal.write.DeadlineRepos;
import io.github.search5.hg4j.query.DiffOptions;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Deadlines and cancellation also take effect in the middle of one file's diff and while rebuilding the delta chain of one revision.
 * Using an injection point that counts checkpoint polls ({@code stop.poll}; the tests run serially because the injection point is
 * JVM-wide), it checks that (1) under a generous deadline the checkpoint is polled far more often than there are items, and (2) when
 * the deadline passes or the thread is interrupted at a chosen poll, the work ends at that poll without polling again. Nothing is
 * slowed down; the work stops only at the chosen poll, which proves the checkpoints sit inside the work.
 */
@Tag("serial")
class StopInsideWorkTest {
    private static final int CHAIN_REVS = 3000;
    private static final int CHAIN_LINES = 12_000;
    private static final Duration DEADLINE = Duration.ofMillis(1500);
    private static final Duration LONG = Duration.ofMinutes(5);
    private static final long PASS_MS = 1700;

    private static Path chainRepo;
    private static Path diffRepo;
    private static Path smallRepo;
    private static final AtomicInteger polls = new AtomicInteger();

    @BeforeAll
    static void build() throws Exception {
        assumeTrue(TestHg.available());
        chainRepo = DeadlineRepos.longChain(CHAIN_REVS, CHAIN_LINES);
        diffRepo = DeadlineRepos.bigDiff(150_000, 2);
        smallRepo = DeadlineRepos.bigDiff(10, 2);
    }

    @AfterAll
    static void drop() throws Exception {
        for (Path p : new Path[] {chainRepo, diffRepo, smallRepo}) {
            if (p != null) {
                SafeFiles.deleteTree(p);
            }
        }
    }

    @AfterEach
    void clear() {
        HeapInjection.at = null;
        Thread.interrupted();
    }

    private static Hg open(Path repo) throws Exception {
        return Hg.open(repo, OpenOptions.defaults().environment(TraceChainRepo.env()));
    }

    /** Counts checkpoint polls and calls {@code stop} at the {@code stopAt}-th poll (0 only counts). */
    private static void count(int stopAt, Runnable stop) {
        polls.set(0);
        HeapInjection.at = name -> {
            if (name.equals("stop.poll")) {
                int n = polls.incrementAndGet();
                if (stopAt > 0 && n == stopAt) {
                    stop.run();
                }
            }
            return false;
        };
    }

    private static void passTheDeadline() {
        try {
            Thread.sleep(PASS_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static HgErrorKind kindOf(Throwable t) {
        Throwable c = t instanceof HgCursorException h ? h.getCause() : t;
        return ((HgException) c).kind();
    }

    private static void expect(HgErrorKind kind, Callable<?> action) {
        assertThatThrownBy(action::call).satisfies(e -> assertThat(kindOf(e)).isEqualTo(kind));
    }

    private static NodeId tip(Hg hg) throws Exception {
        return hg.tip().call();
    }

    private static NodeId first(Hg hg) throws Exception {
        NodeId t = tip(hg);
        int n = hg.log().setStart(t).call().toBoundedList(1_000_000).size();
        return hg.log().setStart(t).call().toBoundedList(n).get(n - 1).node();
    }

    // ---- delta chain ----

    /** Read variants that do the same job (streamed read, in-memory read, reading both sides of a diff). */
    private interface Read {
        void run(Hg hg, NodeId tip, NodeId mid, Duration timeout) throws Exception;
    }

    private static final Read CAT_COPY = (hg, tip, mid, t) -> hg.cat().setRevision(tip).setPath(DeadlineRepos.BIG).setTimeout(t)
            .copyTo(OutputStream.nullOutputStream());
    private static final Read CAT_CALL = (hg, tip, mid, t) -> hg.cat().setRevision(tip).setPath(DeadlineRepos.BIG).setTimeout(t).call();
    private static final Read DIFF_ACROSS = (hg, tip, mid, t) -> {
        hg.diff().setFrom(mid).setTo(tip).setTimeout(t).copyTo(OutputStream.nullOutputStream());
    };

    private void chainStops(Read read) throws Exception {
        try (Hg hg = open(chainRepo)) {
            // A lookup without a deadline (log) also polls checkpoints, so find every needed revision before counting
            NodeId tip = tip(hg);
            NodeId mid = hg.log().setStart(tip).call().toBoundedList(CHAIN_REVS).get(CHAIN_REVS - 2).node();
            read.run(hg, tip, mid, LONG);
            read.run(hg, tip, mid, LONG); // warm up
            count(0, () -> { });
            read.run(hg, tip, mid, LONG);
            int total = polls.get();
            assertThat(total).as("사슬의 delta 마다 확인 지점이 불린다").isGreaterThan(200);
            count(100, StopInsideWorkTest::passTheDeadline);
            expect(HgErrorKind.TIMEOUT, () -> {
                read.run(hg, tip, mid, DEADLINE);
                return null;
            });
            assertThat(polls.get()).as("마감이 지난 확인 지점에서 바로 끝난다").isEqualTo(100);
            count(100, () -> Thread.currentThread().interrupt());
            expect(HgErrorKind.CANCELLED, () -> {
                read.run(hg, tip, mid, LONG);
                return null;
            });
            assertThat(polls.get()).isEqualTo(100);
            Thread.interrupted();
            HeapInjection.at = null;
            read.run(hg, tip, mid, LONG); // the same handle still works after stopping
        }
    }

    @Test
    void catCopyStopsInsideTheDeltaChain() throws Exception {
        chainStops(CAT_COPY);
    }

    @Test
    void catCallStopsInsideTheDeltaChain() throws Exception {
        chainStops(CAT_CALL);
    }

    @Test
    void diffAcrossTheChainStopsInsideTheDeltaChain() throws Exception {
        chainStops(DIFF_ACROSS);
    }

    // ---- diff of one file ----

    private static void diffBig(Hg hg, NodeId a, NodeId b, Duration t, OutputStream out) throws Exception {
        hg.diff().setFrom(a).setTo(b).setOptions(DiffOptions.builder().git(true).build()).setTimeout(t).copyTo(out);
    }

    @Test
    void oneFileDiffStopsInsideTheComparison() throws Exception {
        int small;
        try (Hg hg = open(smallRepo)) {
            NodeId a = first(hg);
            NodeId b = tip(hg);
            count(0, () -> { });
            diffBig(hg, a, b, LONG, OutputStream.nullOutputStream());
            small = polls.get();
        }
        try (Hg hg = open(diffRepo)) {
            NodeId a = first(hg);
            NodeId b = tip(hg);
            ByteArrayOutputStream plain = new ByteArrayOutputStream();
            diffBig(hg, a, b, LONG, plain);
            assertThat(plain.size()).isGreaterThan(1_000_000);
            count(0, () -> { });
            diffBig(hg, a, b, LONG, OutputStream.nullOutputStream());
            int total = polls.get();
            assertThat(total).as("글 안(줄 번호 매기기, 영역 나누기, hunk 만들기)의 확인 지점").isGreaterThan(small + 10);
            int at = small + 4;
            count(at, StopInsideWorkTest::passTheDeadline);
            expect(HgErrorKind.TIMEOUT, () -> {
                diffBig(hg, a, b, DEADLINE, OutputStream.nullOutputStream());
                return null;
            });
            assertThat(polls.get()).as("비교 안에서 바로 끝난다").isEqualTo(at);
            count(at, () -> Thread.currentThread().interrupt());
            expect(HgErrorKind.CANCELLED, () -> {
                diffBig(hg, a, b, LONG, OutputStream.nullOutputStream());
                return null;
            });
            assertThat(polls.get()).isEqualTo(at);
            Thread.interrupted();
            HeapInjection.at = null;
            ByteArrayOutputStream again = new ByteArrayOutputStream();
            diffBig(hg, a, b, LONG, again);
            assertThat(again.toByteArray()).as("멈춘 뒤에도 결과가 같다").isEqualTo(plain.toByteArray());
        }
    }
}
