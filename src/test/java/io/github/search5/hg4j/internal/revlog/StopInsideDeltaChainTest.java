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
package io.github.search5.hg4j.internal.revlog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.HeapInjection;
import io.github.search5.hg4j.internal.query.QueryException;
import io.github.search5.hg4j.internal.query.StopCheck;
import io.github.search5.hg4j.internal.write.DeadlineRepos;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 한 개정을 복원하는 delta 사슬 안의 확인 지점: 사슬 길이만큼 확인 지점이 불리고, 지정한 번째에서 마감이 지나거나
 * 인터럽트되면 그 자리에서 끝나며(더 부르지 않음) 형식 오류로 바뀌지 않는다. 마감 칸이 없는 스레드에서는 아무 일도 없다.
 */
@Tag("serial")
@SuppressWarnings("try")
class StopInsideDeltaChainTest {
    private static final Duration DEADLINE = Duration.ofMillis(1500);
    private static final long PASS_MS = 1700;
    private static final AtomicInteger polls = new AtomicInteger();
    private static Path repo;
    private static Revlog log;
    private static int tip;
    private static int chain;

    @BeforeAll
    static void build() throws Exception {
        assumeTrue(TestHg.available());
        repo = DeadlineRepos.longChain(3000, 12_000);
        log = Revlog.open(repo.resolve(".hg/store/data/big.txt.i"), repo.resolve(".hg/store/data/big.txt.d"));
        tip = log.count() - 1;
        for (int r = tip; log.deltaParent(r) >= 0; r = log.deltaParent(r)) {
            chain++;
        }
        assertThat(chain).as("시험 입력의 delta 사슬 길이").isGreaterThan(200);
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

    private interface Work {
        void run() throws IOException;
    }

    private static final Work STREAM = () -> log.rawText(tip, OutputStream.nullOutputStream());
    private static final Work MEMORY = () -> log.rawText(tip);
    private static final Work CACHED = () -> {
        try (Revlog.TextCache c = new Revlog.TextCache(64L << 20, 1 << 20)) {
            log.rawTextCached(tip, c);
        }
    };
    private static final Work PREFIX = () -> log.rawPrefix(tip, 100);

    private static void count(int stopAt, Runnable stop) {
        polls.set(0);
        HeapInjection.at = name -> {
            if (name.equals("stop.poll")) {
                int n = polls.incrementAndGet();
                if (n == stopAt) {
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

    private static HgErrorKind kind(Throwable t) {
        assertThat(t).isInstanceOf(UncheckedIOException.class);
        assertThat(t.getCause()).isInstanceOf(QueryException.class);
        return ((QueryException) t.getCause()).kind();
    }

    private void stops(Work w) throws Exception {
        w.run(); // 데우기
        count(0, () -> { });
        try (var s = StopCheck.open(Duration.ofMinutes(5))) {
            w.run();
        }
        int total = polls.get();
        assertThat(total).as("delta 8 개마다(큰 delta 는 매번) 확인 지점").isGreaterThanOrEqualTo(chain / 8);
        int at = chain / 16;
        count(at, StopInsideDeltaChainTest::passTheDeadline);
        assertThatThrownBy(() -> {
            try (var s = StopCheck.open(DEADLINE)) {
                w.run();
            }
        }).satisfies(e -> assertThat(kind(e)).isEqualTo(HgErrorKind.TIMEOUT));
        assertThat(polls.get()).as("마감이 지난 확인 지점에서 바로 끝난다").isEqualTo(at);
        count(at, () -> Thread.currentThread().interrupt());
        assertThatThrownBy(() -> {
            try (var s = StopCheck.open(Duration.ofMinutes(5))) {
                w.run();
            }
        }).satisfies(e -> assertThat(kind(e)).isEqualTo(HgErrorKind.CANCELLED));
        assertThat(polls.get()).isEqualTo(at);
        Thread.interrupted();
        HeapInjection.at = null;
        w.run(); // 멈춘 뒤에도 같은 색인이 멀쩡하다
    }

    @Test
    void streamedTextStops() throws Exception {
        stops(STREAM);
    }

    @Test
    void inMemoryTextStops() throws Exception {
        stops(MEMORY);
    }

    @Test
    void cachedTextStops() throws Exception {
        stops(CACHED);
    }

    @Test
    void prefixStops() throws Exception {
        stops(PREFIX);
    }

    @Test
    void outsideAnyScopeNothingIsPolled() throws Exception {
        count(0, () -> { });
        STREAM.run();
        CACHED.run();
        assertThat(polls.get()).as("마감 칸이 없으면 확인 지점이 일하지 않는다").isZero();
    }
}
