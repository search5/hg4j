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
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.HeapInjection;
import io.github.search5.hg4j.model.FileStatus;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S11 H-8b: the number of steps taken while tracing a copy source has no upper limit. Cancellation (thread interrupt) and resource
 * exhaustion end with a clear exception instead of silently dropping the source. Serial because the injection point is JVM-wide. The
 * scenario is a rename chain over 3000 revisions (case 29) that must pass through 3000 file revisions to finish.
 */
@Tag("serial")
class TraceChainSmallTest {
    private static final int N = 3000;
    private static final int EVERY = 100;

    @AfterEach
    void clear() {
        HeapInjection.at = null;
        Thread.interrupted();
    }

    private static List<String> status(Hg hg) throws Exception {
        List<String> out = new ArrayList<>();
        try (HgCursor<FileStatus> c = hg.status().setFrom(new RevisionSelector.Rev(0)).setTo(new RevisionSelector.Tip()).call()) {
            for (FileStatus f : c) {
                out.add(f.status() + " " + f.path() + " <- " + (f.copySource() == null ? "" : f.copySource()));
            }
        }
        return out;
    }

    @Test
    void theWholeChainIsFollowed() throws Exception {
        assumeTrue(TestHg.available());
        Path root = SafeFiles.newTempDir("tchain");
        try {
            Path repo = TraceChainRepo.build(root, N, EVERY);
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(TraceChainRepo.env()))) {
                String last = TraceChainRepo.name(TraceChainRepo.renames(N, EVERY));
                assertThat(status(hg)).containsExactlyInAnyOrder("ADDED " + last + " <- " + TraceChainRepo.name(0),
                        "REMOVED " + TraceChainRepo.name(0) + " <- ");
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    void aCancelledTraceEndsWithACancelledErrorNotAMissingCopy() throws Exception {
        assumeTrue(TestHg.available());
        Path root = SafeFiles.newTempDir("tchain");
        try {
            Path repo = TraceChainRepo.build(root, N, EVERY);
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(TraceChainRepo.env()))) {
                AtomicInteger seen = new AtomicInteger();
                HeapInjection.at = name -> {
                    if (name.equals("query.trace") && seen.incrementAndGet() == 2) {
                        Thread.currentThread().interrupt(); // the same as the caller cancelling
                    }
                    return false;
                };
                assertThatThrownBy(() -> status(hg)).isInstanceOf(HgException.class)
                        .satisfies(e -> assertThat(((HgException) e).kind()).isEqualTo(HgErrorKind.CANCELLED));
                assertThat(Thread.currentThread().isInterrupted()).as("인터럽트 표시를 지우지 않는다").isTrue();
                Thread.interrupted();
                HeapInjection.at = null;
                assertThat(status(hg)).as("취소 뒤에도 같은 핸들이 정상").hasSize(2);
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    /** S11 H-8b: when a deadline is set, the call ends with TIMEOUT once it passes and returns no partial result; with no deadline or a generous one, the result is unchanged. */
    @Test
    void aDeadlineEndsTheTraceWithATimeoutAndALongOneChangesNothing() throws Exception {
        assumeTrue(TestHg.available());
        Path root = SafeFiles.newTempDir("tchain");
        try {
            Path repo = TraceChainRepo.build(root, N, EVERY);
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(TraceChainRepo.env()))) {
                HeapInjection.at = name -> {
                    if (name.equals("query.trace")) {
                        try {
                            Thread.sleep(40); // every step check is slowed so the deadline is certain to pass
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return false;
                };
                assertThatThrownBy(() -> {
                    try (HgCursor<FileStatus> c = hg.status().setFrom(new RevisionSelector.Rev(0)).setTo(new RevisionSelector.Tip())
                            .setTimeout(java.time.Duration.ofMillis(30)).call()) {
                        c.forEach(f -> { });
                    }
                }).isInstanceOf(HgException.class).satisfies(e -> assertThat(((HgException) e).kind()).isEqualTo(HgErrorKind.TIMEOUT));
                HeapInjection.at = null;
                try (HgCursor<FileStatus> c = hg.status().setFrom(new RevisionSelector.Rev(0)).setTo(new RevisionSelector.Tip())
                        .setTimeout(java.time.Duration.ofMinutes(5)).call()) {
                    long n = 0;
                    for (FileStatus ignored : c) {
                        n++;
                    }
                    assertThat(n).as("넉넉한 마감은 결과를 바꾸지 않는다").isEqualTo(2);
                }
                assertThat(status(hg)).as("마감 뒤에도 같은 핸들이 정상").hasSize(2);
                assertThatThrownBy(() -> hg.status().setTimeout(java.time.Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
                // the deadline value does not linger on this thread after the call returns
                HeapInjection.at = name -> name.equals("query.trace") && sleepOnce();
                assertThat(status(hg)).hasSize(2);
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    private static boolean sleepOnce() {
        try {
            Thread.sleep(40);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    @Test
    void anExhaustedResourceEndsWithAResourceErrorNotAMissingCopy() throws Exception {
        assumeTrue(TestHg.available());
        Path root = SafeFiles.newTempDir("tchain");
        try {
            Path repo = TraceChainRepo.build(root, N, EVERY);
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(TraceChainRepo.env()))) {
                AtomicInteger seen = new AtomicInteger();
                HeapInjection.at = name -> name.equals("query.trace") && seen.incrementAndGet() == 2;
                assertThatThrownBy(() -> status(hg)).isInstanceOf(HgException.class)
                        .satisfies(e -> assertThat(((HgException) e).kind()).isEqualTo(HgErrorKind.RESOURCE));
                HeapInjection.at = null;
                assertThat(status(hg)).hasSize(2);
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
