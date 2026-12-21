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
package io.github.search5.hg4j.internal.exchange.apply;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** P1: contract of the parallel ingest lanes: jobs on one lane run in submission order, the failure with the earliest sequence number is the one reported, and the queued byte size is bounded. */
class IngestLanesTest {
    private static void await(CountDownLatch l) throws IOException {
        try {
            l.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
    }

    private static void pause(long ms) throws IOException {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
    }

    @Test
    void jobsOnOneLaneRunInTheOrderTheyWereSubmitted() throws Exception {
        java.util.concurrent.ConcurrentLinkedQueue<String> seen = new java.util.concurrent.ConcurrentLinkedQueue<>();
        try (IngestLanes lanes = new IngestLanes(3, 1 << 20)) {
            for (int i = 0; i < 200; i++) {
                final int n = i;
                lanes.submit(1 + (i % 2), i, 10, () -> seen.add((n % 2 == 0 ? "e" : "o") + n));
            }
            lanes.drain();
        }
        String[] all = seen.toArray(new String[0]);
        assertThat(all).hasSize(200);
        int lastEven = -1;
        int lastOdd = -1;
        for (String s : all) {
            int v = Integer.parseInt(s.substring(1));
            if (s.startsWith("e")) {
                assertThat(v).isGreaterThan(lastEven);
                lastEven = v;
            } else {
                assertThat(v).isGreaterThan(lastOdd);
                lastOdd = v;
            }
        }
    }

    @Test
    void theFailureWithTheEarliestSequenceWinsEvenWhenItFinishesLast() throws Exception {
        CountDownLatch laterFailed = new CountDownLatch(1);
        AtomicInteger ranAfter = new AtomicInteger();
        try (IngestLanes lanes = new IngestLanes(3, 1 << 20)) {
            lanes.submit(0, 3, 10, () -> {
                await(laterFailed);
                pause(50);
                throw new IOException("earlier");
            });
            lanes.submit(1, 5, 10, () -> {
                laterFailed.countDown();
                throw new IOException("later");
            });
            assertThatThrownBy(lanes::drain).isInstanceOf(IOException.class).hasMessage("earlier");
        }
        assertThat(ranAfter.get()).isZero();
    }

    @Test
    void jobsAfterAFailureAreSkippedButEarlierOnesStillRun() throws Exception {
        AtomicInteger ran = new AtomicInteger();
        CountDownLatch failed = new CountDownLatch(1);
        try (IngestLanes lanes = new IngestLanes(2, 1 << 20)) {
            lanes.submit(0, 1, 10, () -> {
                await(failed);
                ran.incrementAndGet(); // sequence 1 precedes the failing sequence 2, so it still runs to completion
            });
            lanes.submit(1, 2, 10, () -> {
                failed.countDown();
                throw new IOException("boom");
            });
            Thread.sleep(100);
            assertThatThrownBy(() -> lanes.submit(1, 3, 10, ran::incrementAndGet)).hasMessage("boom");
        }
        assertThat(ran.get()).isEqualTo(1);
    }

    @Test
    void theByteBudgetBlocksTheSubmitterInsteadOfGrowingTheQueue() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger started = new AtomicInteger();
        try (IngestLanes lanes = new IngestLanes(2, 100)) {
            lanes.submit(0, 0, 100, () -> {
                started.incrementAndGet();
                await(release);
            });
            Thread t = new Thread(() -> {
                try {
                    lanes.submit(0, 1, 100, started::incrementAndGet); // the byte budget is full, so this submit blocks until the earlier job finishes
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            });
            t.start();
            Thread.sleep(150);
            assertThat(t.isAlive()).isTrue();
            release.countDown();
            t.join(5000);
            lanes.drain();
        }
        assertThat(started.get()).isEqualTo(2);
    }
}
