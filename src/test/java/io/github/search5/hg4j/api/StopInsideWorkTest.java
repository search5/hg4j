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
 * 한 파일의 비교(diff) 안과 한 개정의 delta 사슬을 복원하는 도중에도 마감과 취소가 걸린다. 확인 지점마다
 * 세는 주입 자리({@code stop.poll}, 주입 자리가 JVM 전체의 값이라 직렬)로 (1) 넉넉한 마감에서 확인 지점이 항목 수보다 훨씬 많이 불리고
 * (2) 정해 둔 번째 확인 지점에서 마감이 지나거나 인터럽트되면 그 확인 지점에서 바로 끝나는지(더 부르지 않음) 본다. 느리게 하는 것이 아니라
 * 지정한 번째에서만 멈추므로 확인 지점이 안에 있다는 증거가 된다.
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

    /** 확인 지점을 센다. {@code stopAt} 번째에서 {@code stop} 을 부른다(0 이면 세기만 한다). */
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

    // ---- delta 사슬 ----

    /** 같은 일을 하는 읽기 셋(글 흘려 읽기, 메모리로 읽기, diff 의 양쪽 글 읽기). */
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
            // 마감 없는 조회(log)도 확인 지점을 부르므로 세기 전에 필요한 개정을 모두 찾아 둔다
            NodeId tip = tip(hg);
            NodeId mid = hg.log().setStart(tip).call().toBoundedList(CHAIN_REVS).get(CHAIN_REVS - 2).node();
            read.run(hg, tip, mid, LONG);
            read.run(hg, tip, mid, LONG); // 데우기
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
            read.run(hg, tip, mid, LONG); // 멈춘 뒤에도 같은 핸들이 멀쩡하다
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

    // ---- 한 파일의 비교 ----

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
