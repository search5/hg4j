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

import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgCursorException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.HeapInjection;
import io.github.search5.hg4j.internal.write.DeadlineRepos;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Runs the same checks as {@link ReadDeadlineTest} on a merge-heavy history: 4501 revisions built by branching twice and merging,
 * repeated 1500 times (1500 merges). Each checkpoint is slowed so that the deadline is certain to pass, and the test asserts TIMEOUT with no partial result, identical results for a generous deadline and for no deadline,
 * and CANCELLED on interrupt. It runs serially because the injection point is a JVM-wide value.
 */
@Tag("serial")
class ReadDeadlineMergeTest {
    private static final int GROUPS = 1500;
    private static final int N = 1 + 3 * GROUPS;
    private static final Duration SHORT = Duration.ofMillis(30);
    private static final Duration LONG = Duration.ofMinutes(5);
    private static Path repo;

    @BeforeAll
    static void build() throws Exception {
        assumeTrue(TestHg.available());
        repo = DeadlineRepos.mergeHeavy(GROUPS);
    }

    @AfterAll
    static void drop() throws Exception {
        if (repo != null) {
            SafeFiles.deleteTree(repo);
        }
    }

    @AfterEach
    void clear() {
        HeapInjection.at = null;
        Thread.interrupted();
    }

    private static Hg open() throws Exception {
        return Hg.open(repo, OpenOptions.defaults().environment(TraceChainRepo.env()));
    }

    private static void slow() {
        HeapInjection.at = name -> {
            if (name.equals("stop.poll") || name.equals("query.trace")) {
                try {
                    Thread.sleep(40); // slows every checkpoint so the 30 ms deadline is certain to pass
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return false;
        };
    }

    private static HgErrorKind kindOf(Throwable t) {
        Throwable c = t instanceof HgCursorException h ? h.getCause() : t;
        return ((HgException) c).kind();
    }

    private static void expectTimeout(Callable<?> action) {
        assertThatThrownBy(action::call).satisfies(e -> {
            assertThat(e).isInstanceOfAny(HgException.class, HgCursorException.class);
            assertThat(kindOf(e)).isEqualTo(HgErrorKind.TIMEOUT);
        });
    }

    private static long count(HgCursor<?> c) {
        long n = 0;
        try (c) {
            for (Object ignored : c) {
                n++;
            }
        }
        return n;
    }

    private static NodeId first(Hg hg, NodeId tip) throws Exception {
        return hg.log().setStart(tip).call().toBoundedList(N).get(N - 1).node();
    }

    @Test
    void logHonorsADeadlineAcrossMerges() throws Exception {
        try (Hg hg = open()) {
            NodeId tip = hg.tip().call();
            long all = count(hg.log().setStart(tip).call());
            long file = count(hg.log().setStart(tip).setPath("f3").setFollow(true).call());
            long plain = count(hg.log().setStart(tip).setPath("f3").call());
            assertThat(all).isEqualTo(N);
            assertThat(file).isPositive();
            slow();
            expectTimeout(() -> count(hg.log().setStart(tip).setTimeout(SHORT).call()));
            expectTimeout(() -> count(hg.log().setStart(tip).setPath("f3").setFollow(true).setTimeout(SHORT).call()));
            expectTimeout(() -> count(hg.log().setStart(tip).setPath("f3").setTimeout(SHORT).call()));
            HeapInjection.at = null;
            assertThat(count(hg.log().setStart(tip).setTimeout(LONG).call())).as("넉넉한 마감은 결과를 바꾸지 않는다").isEqualTo(all);
            assertThat(count(hg.log().setStart(tip).setPath("f3").setFollow(true).setTimeout(LONG).call())).isEqualTo(file);
            assertThat(count(hg.log().setStart(tip).setPath("f3").setTimeout(LONG).call())).isEqualTo(plain);
        }
    }

    @Test
    void rangeAndAncestryHonorADeadlineAcrossMerges() throws Exception {
        try (Hg hg = open()) {
            NodeId tip = hg.tip().call();
            NodeId first = first(hg, tip);
            // range between the two side branches (neither side is the merge): computation that crosses the merge history
            List<io.github.search5.hg4j.model.Changeset> top = hg.log().setStart(tip).call().toBoundedList(6);
            NodeId side = top.get(2).node();
            NodeId other = top.get(3).node();
            long sideRange = count(hg.range().setInclude(side).setExclude(other).call());
            slow();
            expectTimeout(() -> count(hg.range().setInclude(tip).setExclude(first).setTimeout(SHORT).call()));
            expectTimeout(() -> count(hg.range().setInclude(side).setExclude(other).setTimeout(SHORT).call()));
            expectTimeout(() -> hg.ancestry().setAncestor(first).setDescendant(tip).setTimeout(SHORT).call());
            HeapInjection.at = null;
            assertThat(hg.ancestry().setAncestor(first).setDescendant(tip).setTimeout(LONG).call()).isTrue();
            assertThat(hg.ancestry().setAncestor(tip).setDescendant(first).setTimeout(LONG).call()).isFalse();
            assertThat(count(hg.range().setInclude(tip).setExclude(first).setTimeout(LONG).call())).isEqualTo(N - 1);
            assertThat(count(hg.range().setInclude(side).setExclude(other).setTimeout(LONG).call())).isEqualTo(sideRange);
        }
    }

    @Test
    void manifestTreeAndCatHonorADeadline() throws Exception {
        try (Hg hg = open()) {
            NodeId tip = hg.tip().call();
            slow();
            expectTimeout(() -> count(hg.manifest().setRevision(tip).setTimeout(SHORT).call()));
            expectTimeout(() -> count(hg.tree().setRevision(tip).setIncludeLastChange(true).setTimeout(SHORT).call()));
            expectTimeout(() -> hg.cat().setRevision(tip).setPath("f3").setTimeout(SHORT).call());
            expectTimeout(() -> hg.cat().setRevision(tip).setPath("f3").setTimeout(SHORT).copyTo(new ByteArrayOutputStream()));
            HeapInjection.at = null;
            assertThat(count(hg.manifest().setRevision(tip).setTimeout(LONG).call())).isEqualTo(20);
            assertThat(count(hg.tree().setRevision(tip).setIncludeLastChange(true).setTimeout(LONG).call())).isEqualTo(20);
            assertThat(hg.cat().setRevision(tip).setPath("f3").setTimeout(LONG).call()).isEqualTo(hg.cat().setRevision(tip).setPath("f3").call());
        }
    }

    @Test
    void diffHonorsADeadlineAcrossMerges() throws Exception {
        try (Hg hg = open()) {
            NodeId tip = hg.tip().call();
            NodeId first = first(hg, tip);
            ByteArrayOutputStream plain = new ByteArrayOutputStream();
            hg.diff().setFrom(first).setTo(tip).copyTo(plain);
            assertThat(plain.size()).isPositive();
            slow();
            expectTimeout(() -> hg.diff().setFrom(first).setTo(tip).setTimeout(SHORT).copyTo(new ByteArrayOutputStream()));
            expectTimeout(() -> {
                try (var s = hg.diff().setFrom(first).setTo(tip).setTimeout(SHORT).call()) {
                    s.forEach(f -> { });
                }
                return null;
            });
            HeapInjection.at = null;
            ByteArrayOutputStream again = new ByteArrayOutputStream();
            hg.diff().setFrom(first).setTo(tip).setTimeout(LONG).copyTo(again);
            assertThat(again.toByteArray()).isEqualTo(plain.toByteArray());
        }
    }

    @Test
    void branchesAndTagsHonorADeadline() throws Exception {
        try (Hg hg = open()) {
            slow();
            expectTimeout(() -> hg.branches().setTimeout(SHORT).call());
            expectTimeout(() -> hg.tags().setTimeout(SHORT).call());
            HeapInjection.at = null;
            assertThat(hg.branches().setTimeout(LONG).call()).hasSize(1);
            assertThat(hg.tags().setTimeout(LONG).call()).extracting(t -> t.name()).contains("tip");
        }
    }

    @Test
    void aSetInterruptCancelsAcrossMergesAndKeepsTheMark() throws Exception {
        try (Hg hg = open()) {
            NodeId tip = hg.tip().call();
            NodeId first = first(hg, tip);
            HeapInjection.at = name -> {
                if (name.equals("stop.poll")) {
                    Thread.currentThread().interrupt();
                }
                return false;
            };
            assertThatThrownBy(() -> count(hg.range().setInclude(tip).setExclude(first).call()))
                    .satisfies(e -> assertThat(kindOf(e)).isEqualTo(HgErrorKind.CANCELLED));
            assertThat(Thread.currentThread().isInterrupted()).as("인터럽트 표시를 지우지 않는다").isTrue();
            Thread.interrupted();
        } finally {
            HeapInjection.at = null;
            Thread.interrupted();
        }
        try (Hg hg = open()) {
            assertThat(count(hg.range().setInclude(hg.tip().call()).setExclude(first(hg, hg.tip().call())).call())).isEqualTo(N - 1);
        }
    }
}
