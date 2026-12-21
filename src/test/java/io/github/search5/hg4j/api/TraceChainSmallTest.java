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
 * S11 H-8b: 복사 원본을 따라가는 단계 수에는 상한이 없다. 대신 취소(스레드 인터럽트)와 자원 부족은 조용히 원본을 버리지 않고
 * 명확한 예외로 끝난다. 주입 자리가 JVM 전체의 값이라 직렬이다. 이름 바꾸기 3000 개정 x 29번 사슬(파일 개정 3000개를 지나야 끝)로 본다.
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
                        Thread.currentThread().interrupt(); // 호출한 쪽이 취소한 것과 같다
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

    /** S11 H-8b: 마감을 정하면 지났을 때 TIMEOUT 으로 끝나고 부분 결과가 없으며, 마감이 없거나 넉넉하면 그대로다. */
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
                            Thread.sleep(40); // 단계 점검마다 느려져 마감이 반드시 지난다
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
                // 마감 값은 호출을 끝낸 뒤 이 스레드에 남지 않는다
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
