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
package io.github.search5.hg4j.internal.serve;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Counts concurrent server requests so that the memory they use at the same time stays bounded.
 *
 * <p>Reads ({@code maxConcurrentRequests}), applying writes ({@code maxConcurrentWriteRequests}), and object uploads
 * ({@code maxConcurrentUploadRequests}) are counted in separate pools. Within each pool, anonymous requests may hold at most
 * {@code maxConcurrentAnonymousRequests} permits. A request that cannot get a permit within {@code requestGateWait} fails with
 * {@link BusyException}.
 *
 * @implNote One gate exists per {@link HgEnvironment} instance (kept in a weak map), so creating a new server object for
 *     every request does not split the permits. Both semaphores are fair. An anonymous request takes the anonymous share first
 *     and then the total, sharing one deadline; if the total cannot be taken the anonymous share is given back. A pool size
 *     below 1 is raised to 1, and the anonymous share is clamped to the pool size.
 */
public final class RequestGate {
    private static final Map<HgEnvironment, RequestGate> GATES = new WeakHashMap<>();

    /** Kind of request, counted in its own pool. */
    public enum Kind {
        /** Read request. */
        READ,
        /** Request that writes to the repository ({@code unbundle}, {@code pushkey}, or a {@code batch} containing a write). */
        WRITE,
        /** Object upload ({@code putlfile}, LFS {@code PUT}). */
        UPLOAD
    }

    private record Pool(Semaphore total, Semaphore anonymous) {
        static Pool of(int size, int anonymousShare) {
            int all = Math.max(1, size);
            return new Pool(new Semaphore(all, true), new Semaphore(Math.max(1, Math.min(all, anonymousShare)), true));
        }
    }

    private final Map<Kind, Pool> pools = new EnumMap<>(Kind.class);
    private final long waitNanos;

    private RequestGate(HgLimits limits) {
        int anonymous = limits.maxConcurrentAnonymousRequests();
        pools.put(Kind.READ, Pool.of(limits.maxConcurrentRequests(), anonymous));
        pools.put(Kind.WRITE, Pool.of(limits.maxConcurrentWriteRequests(), anonymous));
        pools.put(Kind.UPLOAD, Pool.of(limits.maxConcurrentUploadRequests(), anonymous));
        this.waitNanos = Math.max(0, limits.requestGateWait().toNanos());
    }

    /**
     * Returns the gate built from the environment's limits.
     *
     * @param env environment whose limits size the pools
     * @return the gate for {@code env}; the same environment instance always yields the same gate
     */
    public static RequestGate of(HgEnvironment env) {
        synchronized (GATES) {
            return GATES.computeIfAbsent(env, e -> new RequestGate(e.limits()));
        }
    }

    /** Thrown when no permit became available within the configured wait. Carries no stack trace. */
    public static final class BusyException extends Exception {
        private static final long serialVersionUID = 1L;

        BusyException() {
            super("busy", null, false, false);
        }
    }

    /** A held permit; release it with {@link #close()}. Closing more than once is harmless. */
    public static final class Permit implements AutoCloseable {
        private final Pool pool;
        private final boolean anonymous;
        private boolean open = true;

        private Permit(Pool pool, boolean anonymous) {
            this.pool = pool;
            this.anonymous = anonymous;
        }

        @Override
        public synchronized void close() {
            if (open) {
                open = false;
                pool.total().release();
                if (anonymous) {
                    pool.anonymous().release();
                }
            }
        }
    }

    /**
     * Acquires a permit, waiting up to {@code requestGateWait}.
     *
     * @param kind pool to take the permit from
     * @param anonymousRequest whether the request is anonymous; an anonymous request uses both the anonymous share and the
     *     total of the pool
     * @return the permit, to be closed when the request ends
     * @throws BusyException if no permit was available in time, or the thread was interrupted (the interrupt flag is
     *     restored)
     */
    public Permit acquire(Kind kind, boolean anonymousRequest) throws BusyException {
        Pool pool = Objects.requireNonNull(pools.get(kind));
        long deadline = System.nanoTime() + waitNanos;
        try {
            if (anonymousRequest && !pool.anonymous().tryAcquire(waitNanos, TimeUnit.NANOSECONDS)) {
                throw new BusyException();
            }
            long left = Math.max(0, deadline - System.nanoTime());
            if (!pool.total().tryAcquire(left, TimeUnit.NANOSECONDS)) {
                if (anonymousRequest) {
                    pool.anonymous().release();
                }
                throw new BusyException();
            }
            return new Permit(pool, anonymousRequest);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusyException();
        }
    }
}
