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

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.concurrent.Semaphore;

/**
 * Processes received delta entries in parallel, with a fixed lane per revlog.
 *
 * <p>The entries of one revlog always go to the same lane and are handled in arrival order, so only one thread ever touches a
 * given revlog (the revlog appender is not thread safe). Different lanes hold unrelated revlogs.
 *
 * <p>Error precedence equals sequential processing: each entry has an arrival sequence number, and when several tasks fail the
 * one with the lowest sequence is thrown. Tasks after the failed sequence are skipped; earlier tasks still run to the end. For
 * an error thrown by the caller (the reading thread), {@link #drain} should be called first so that an earlier failure in a lane
 * is thrown instead.
 *
 * @implNote The total size of queued tasks is bounded by a semaphore (the reader waits), so heap use does not grow with the
 *     receiving speed. A task larger than the budget is clamped to the budget so it can still be admitted. Lane threads are
 *     daemon threads named {@code hg4j-ingest-N}.
 */
final class IngestLanes implements AutoCloseable {
    /** One unit of work. */
    @FunctionalInterface
    interface Job {
        void run() throws IOException;
    }

    private record Task(long seq, int bytes, Job job) {}

    private final class Lane extends Thread {
        private final ArrayDeque<Task> queue = new ArrayDeque<>();

        Lane(int index) {
            super("hg4j-ingest-" + index);
            setDaemon(true);
        }

        @Override
        public void run() {
            while (true) {
                Task t;
                synchronized (lock) {
                    while (queue.isEmpty() && !closed) {
                        try {
                            lock.wait();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                    t = queue.poll();
                    if (t == null) {
                        return;
                    }
                }
                try {
                    if (t.seq() < failedSeq) {
                        t.job().run();
                    }
                } catch (Throwable e) {
                    fail(t.seq(), e);
                } finally {
                    budget.release(t.bytes());
                    synchronized (lock) {
                        pending--;
                        if (pending == 0) {
                            lock.notifyAll();
                        }
                    }
                }
            }
        }
    }

    private final Object lock = new Object();
    private final Lane[] lanes;
    private final Semaphore budget;
    private final int budgetBytes;
    private int pending;
    private boolean closed;
    private volatile long failedSeq = Long.MAX_VALUE;
    private Throwable failure;

    IngestLanes(int laneCount, int budgetBytes) {
        this.lanes = new Lane[laneCount];
        this.budgetBytes = budgetBytes;
        this.budget = new Semaphore(budgetBytes);
        for (int i = 0; i < laneCount; i++) {
            lanes[i] = new Lane(i);
            lanes[i].start();
        }
    }

    int laneCount() {
        return lanes.length;
    }

    private void fail(long seq, Throwable e) {
        synchronized (lock) {
            if (seq < failedSeq) {
                failedSeq = seq;
                failure = e;
            }
        }
    }

    /** Queues a task on lane {@code lane}; waits while the queued size would exceed the budget; if a failure is already recorded, throws it through {@link #drain}. */
    void submit(int lane, long seq, int bytes, Job job) throws IOException {
        if (failedSeq != Long.MAX_VALUE) {
            drain();
        }
        int want = Math.min(Math.max(bytes, 1), budgetBytes);
        budget.acquireUninterruptibly(want);
        synchronized (lock) {
            pending++;
            lanes[lane].queue.add(new Task(seq, want, job));
            lock.notifyAll();
        }
    }

    /** Waits until all queued tasks finish, then throws the failure with the lowest sequence, if any. An interrupt is reported as an {@code InterruptedIOException}. */
    void drain() throws IOException {
        synchronized (lock) {
            while (pending > 0) {
                try {
                    lock.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new java.io.InterruptedIOException("interrupted while applying received revisions");
                }
            }
        }
        Throwable f;
        synchronized (lock) {
            f = failure;
        }
        if (f != null) {
            if (f instanceof IOException io) {
                throw io;
            }
            if (f instanceof RuntimeException re) {
                throw re;
            }
            if (f instanceof Error er) {
                throw er;
            }
            throw new IllegalStateException(f);
        }
    }

    /** Waits for unfinished tasks and then stops the lane threads; failures were already reported by {@link #drain}, or the caller's own error takes precedence. */
    @Override
    public void close() {
        synchronized (lock) {
            while (pending > 0) {
                try {
                    lock.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            closed = true;
            lock.notifyAll();
        }
    }
}
