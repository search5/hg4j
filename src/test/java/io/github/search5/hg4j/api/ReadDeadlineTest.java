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
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgCursorException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.HeapInjection;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S11 H-8b (later part): the deadline ({@code setTimeout}) of query commands. On a rename-chain repository (3000 revisions, a rename every 100 revisions), every checkpoint is
 * slowed (injection points {@code stop.poll} and {@code query.trace}) so that the deadline is certain to pass, and the test asserts TIMEOUT with no partial result, identical results for a generous deadline and for
 * no deadline, and CANCELLED on interrupt. It runs serially because the injection point is a JVM-wide value.
 */
@Tag("serial")
class ReadDeadlineTest {
    private static final int N = 3000;
    private static final Duration SHORT = Duration.ofMillis(30);
    private static final Duration LONG = Duration.ofMinutes(5);
    private static Path root;
    private static Path repo;

    @BeforeAll
    static void build() throws Exception {
        assumeTrue(TestHg.available());
        root = SafeFiles.newTempDir("rdead");
        repo = TraceChainRepo.build(root, N, 100);
    }

    @AfterAll
    static void drop() throws Exception {
        if (root != null) {
            SafeFiles.deleteTree(root);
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

    private static NodeId tip(Hg hg) throws Exception {
        return hg.tip().call();
    }

    @Test
    void logHonorsADeadlineInEveryShape() throws Exception {
        try (Hg hg = open()) {
            NodeId tip = tip(hg);
            long all = count(hg.log().setStart(tip).call());
            long file = count(hg.log().setStart(tip).setPath(TraceChainRepo.name(TraceChainRepo.renames(N, 100))).setFollow(true).call());
            assertThat(all).isEqualTo(N);
            assertThat(file).isEqualTo(N);
            slow();
            expectTimeout(() -> count(hg.log().setStart(tip).setTimeout(SHORT).call()));
            expectTimeout(() -> count(hg.log().setStart(tip).setPath(TraceChainRepo.name(TraceChainRepo.renames(N, 100)))
                    .setFollow(true).setTimeout(SHORT).call()));
            expectTimeout(() -> count(hg.log().setStart(tip).setPath(TraceChainRepo.name(TraceChainRepo.renames(N, 100)))
                    .setTimeout(SHORT).call()));
            HeapInjection.at = null;
            assertThat(count(hg.log().setStart(tip).setTimeout(LONG).call())).as("넉넉한 마감은 결과를 바꾸지 않는다").isEqualTo(all);
            assertThat(count(hg.log().setStart(tip).setPath(TraceChainRepo.name(TraceChainRepo.renames(N, 100))).setFollow(true)
                    .setTimeout(LONG).call())).isEqualTo(file);
            assertThatThrownBy(() -> hg.log().setTimeout(Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void rangeAndAncestryHonorADeadline() throws Exception {
        try (Hg hg = open()) {
            NodeId tip = tip(hg);
            NodeId first = hg.log().setStart(tip).call().toBoundedList(N).get(N - 1).node();
            slow();
            expectTimeout(() -> count(hg.range().setInclude(tip).setExclude(first).setTimeout(SHORT).call()));
            expectTimeout(() -> hg.ancestry().setAncestor(first).setDescendant(tip).setTimeout(SHORT).call());
            HeapInjection.at = null;
            assertThat(hg.ancestry().setAncestor(first).setDescendant(tip).setTimeout(LONG).call()).isTrue();
            assertThat(count(hg.range().setInclude(tip).setExclude(first).setTimeout(LONG).call())).isEqualTo(N - 1);
        }
    }

    @Test
    void manifestTreeAndCatHonorADeadline() throws Exception {
        try (Hg hg = open()) {
            NodeId tip = tip(hg);
            String file = TraceChainRepo.name(TraceChainRepo.renames(N, 100));
            slow();
            expectTimeout(() -> count(hg.manifest().setRevision(tip).setTimeout(SHORT).call()));
            expectTimeout(() -> count(hg.tree().setRevision(tip).setIncludeLastChange(true).setTimeout(SHORT).call()));
            expectTimeout(() -> hg.cat().setRevision(tip).setPath(file).setTimeout(SHORT).call());
            expectTimeout(() -> hg.cat().setRevision(tip).setPath(file).setTimeout(SHORT).copyTo(new ByteArrayOutputStream()));
            HeapInjection.at = null;
            assertThat(count(hg.manifest().setRevision(tip).setTimeout(LONG).call())).isEqualTo(1);
            assertThat(count(hg.tree().setRevision(tip).setIncludeLastChange(true).setTimeout(LONG).call())).isEqualTo(1);
            assertThat(hg.cat().setRevision(tip).setPath(file).setTimeout(LONG).call())
                    .isEqualTo(hg.cat().setRevision(tip).setPath(file).call());
        }
    }

    @Test
    void diffTracesCopiesUnderTheDeadline() throws Exception {
        try (Hg hg = open()) {
            NodeId tip = tip(hg);
            NodeId first = hg.log().setStart(tip).call().toBoundedList(N).get(N - 1).node();
            var opts = io.github.search5.hg4j.query.DiffOptions.builder().git(true).build();
            String plain = diffText(hg, first, tip, opts, null);
            assertThat(plain).contains("rename");
            slow();
            expectTimeout(() -> diffText(hg, first, tip, opts, SHORT));
            expectTimeout(() -> {
                try (var s = hg.diff().setFrom(first).setTo(tip).setOptions(opts).setTimeout(SHORT).call()) {
                    s.forEach(f -> { });
                }
                return null;
            });
            HeapInjection.at = null;
            assertThat(diffText(hg, first, tip, opts, LONG)).isEqualTo(plain);
        }
    }

    private static String diffText(Hg hg, NodeId a, NodeId b, io.github.search5.hg4j.query.DiffOptions o, Duration t) throws Exception {
        DiffCommand d = hg.diff().setFrom(a).setTo(b).setOptions(o);
        if (t != null) {
            d.setTimeout(t);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        d.copyTo(out);
        return out.toString("ISO-8859-1");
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
    void aSetInterruptCancelsAndKeepsTheMark() throws Exception {
        try (Hg hg = open()) {
            NodeId tip = tip(hg);
            // equivalent to cancelling in the middle of a call: interrupt the thread at a checkpoint (a flag set before reading is reported by the file channel as an IO error first)
            HeapInjection.at = name -> {
                if (name.equals("stop.poll")) {
                    Thread.currentThread().interrupt();
                }
                return false;
            };
            assertThatThrownBy(() -> count(hg.manifest().setRevision(tip).call()))
                    .satisfies(e -> assertThat(kindOf(e)).isEqualTo(HgErrorKind.CANCELLED));
            assertThat(Thread.currentThread().isInterrupted()).as("인터럽트 표시를 지우지 않는다").isTrue();
            Thread.interrupted();
        } finally {
            HeapInjection.at = null;
            Thread.interrupted();
        }
        try (Hg hg = open()) {
            assertThat(count(hg.manifest().setRevision(tip(hg)).call())).isEqualTo(1);
        }
    }
}
