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
package io.github.search5.hg4j.internal.remote;

import io.github.search5.hg4j.errors.HgErrorKind;
import org.jspecify.annotations.Nullable;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Enforces the overall deadline, cancellation, and the per-read time limit of one remote operation.
 *
 * <p>A separate daemon thread inspects the state every 50 ms, so that a deadline, a cancellation, or a read that exceeds its
 * limit is noticed even while the worker is blocked in a read. When that happens, the registered connections are closed to wake
 * the blocked read, and later calls fail with a {@link RemoteException} of kind {@code TIMEOUT} or {@code CANCELLED}. Must be
 * closed to stop the thread.
 *
 * @implNote Once tripped, a watchdog stays tripped: {@link #register} trips any connection registered afterwards. Time is
 *     measured with {@code System.nanoTime()} and compared by subtraction, so it is safe against overflow. A read limit of zero
 *     disables the per-read, per-write, and per-phase limits.
 */
final class Watchdog implements Closeable {
    private static final int WRITE_PIECE = 32 * 1024;
    private final long deadlineNanos;
    private final long readLimitNanos;
    private final BooleanSupplier cancelled;
    private final Set<Closeable> active = ConcurrentHashMap.newKeySet();
    private volatile HgErrorKind failure;
    private volatile long readStarted;
    private volatile @Nullable Closeable reading;
    private volatile @Nullable Scope scope;
    private volatile long phaseDeadlineNanos;
    private volatile long writeStarted;
    private final Thread thread;
    private volatile boolean stop;

    /**
     * Creates the watchdog and starts its thread.
     *
     * @param totalMillis time until the overall deadline in milliseconds; zero or less means no deadline
     * @param readMillis limit for one read in milliseconds; zero or less means no limit
     * @param cancelled polled every 50 ms and on each check; {@code true} cancels the operation
     */
    Watchdog(long totalMillis, long readMillis, BooleanSupplier cancelled) {
        this.deadlineNanos = totalMillis > 0 ? System.nanoTime() + totalMillis * 1_000_000L : 0;
        this.readLimitNanos = readMillis > 0 ? readMillis * 1_000_000L : 0;
        this.cancelled = cancelled;
        thread = new Thread(this::run, "hg4j-remote-watchdog");
        thread.setDaemon(true);
        thread.start();
    }

    private void run() {
        while (!stop && failure == null) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                return;
            }
            long now = System.nanoTime();
            if (cancelled.getAsBoolean()) {
                trip(HgErrorKind.CANCELLED);
            } else if (deadlineNanos != 0 && now - deadlineNanos > 0 || phasePassed(now) || writeStalled(now)) {
                trip(HgErrorKind.TIMEOUT);
            } else {
                long started = readStarted;
                if (readLimitNanos != 0 && started != 0 && now - started > readLimitNanos) {
                    Scope own = scope;
                    if (own != null) {
                        own.expire(reading);
                    } else {
                        trip(HgErrorKind.TIMEOUT);
                    }
                }
            }
        }
    }

    private boolean phasePassed(long now) {
        long phase = phaseDeadlineNanos;
        return phase != 0 && now - phase > 0;
    }

    private boolean writeStalled(long now) {
        long started = writeStarted;
        return readLimitNanos != 0 && started != 0 && now - started > readLimitNanos;
    }

    /**
     * Writes a request in pieces of 32 KiB and flushes after each piece.
     *
     * @param out the connection's output
     * @param data the bytes to send
     * @throws IOException if writing fails; a piece that does not get out within the read limit ends the operation with
     *     {@code TIMEOUT}, and deadline or cancellation errors are mapped by {@link #translate}
     * @implNote Splitting the request lets a remote that never reads the request be detected: the stalled write is woken by
     *     closing the registered connections.
     */
    void write(OutputStream out, byte[] data) throws IOException {
        try {
            int off = 0;
            do {
                check();
                int n = Math.min(data.length - off, WRITE_PIECE);
                writeStarted = System.nanoTime();
                out.write(data, off, n);
                out.flush();
                writeStarted = 0;
                off += n;
            } while (off < data.length);
        } catch (RemoteException e) {
            throw e;
        } catch (IOException e) {
            throw translate(e);
        } finally {
            writeStarted = 0;
        }
    }

    /**
     * Starts a phase that, up to {@link #endPhase()}, as a whole must finish within one read limit.
     *
     * <p>This ends a handshake with a remote that sends tiny pieces more often than the read limit. Does nothing when there is
     * no read limit. If the phase ends with an error the whole operation ends, so no cleanup is needed.
     */
    void beginPhase() {
        phaseDeadlineNanos = readLimitNanos == 0 ? 0 : System.nanoTime() + readLimitNanos;
    }

    /** Ends the phase started by {@link #beginPhase()}. */
    void endPhase() {
        phaseDeadlineNanos = 0;
    }

    /** Region opened by {@link #ownReadLimit()}; close it to leave the region. */
    final class Scope implements Closeable {
        private volatile boolean expired;

        private void expire(@Nullable Closeable stream) {
            if (!expired) {
                expired = true;
                closeQuietly(stream);
            }
        }

        @Override
        public void close() {
            scope = null;
        }
    }

    /**
     * Opens a region in which a read timeout closes only the stream being read and surfaces as a
     * {@link java.net.SocketTimeoutException}, instead of stopping the whole operation. This lets one LFS object be retried.
     *
     * @return the region; closing it restores the normal behavior
     * @apiNote The overall deadline and cancellation still stop the whole operation inside the region.
     */
    Scope ownReadLimit() {
        Scope s = new Scope();
        scope = s;
        return s;
    }

    private static void closeQuietly(@Nullable Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException | RuntimeException e) {
                // a failure while closing is covered by the blocked read ending with an error
            }
        }
    }

    private void trip(HgErrorKind kind) {
        failure = kind;
        for (Closeable c : active) {
            try {
                c.close();
            } catch (IOException | RuntimeException e) {
                // a failure while closing is covered by the blocked read ending with an error
            }
        }
    }

    /** Registers a connection or stream to be closed when the watchdog trips; closes it at once if it has already tripped. */
    void register(Closeable c) {
        active.add(c);
        if (failure != null) {
            trip(failure);
        }
    }

    /** Removes a connection registered with {@link #register}. */
    void unregister(Closeable c) {
        active.remove(c);
    }

    /** Whether a deadline or cancellation has been detected. */
    boolean tripped() {
        return failure != null;
    }

    /** Returns a {@code TIMEOUT} or {@code CANCELLED} {@link RemoteException} if the watchdog tripped, otherwise {@code original}. */
    IOException translate(IOException original) {
        HgErrorKind k = failure;
        if (k == null) {
            return original;
        }
        return new RemoteException(k, k == HgErrorKind.CANCELLED ? "the operation was cancelled" : "the operation timed out");
    }

    /**
     * Checks cancellation and the overall deadline.
     *
     * @throws RemoteException with kind {@code CANCELLED} or {@code TIMEOUT} if either applies
     */
    void check() throws RemoteException {
        HgErrorKind k = failure;
        if (k == null && cancelled.getAsBoolean()) {
            trip(HgErrorKind.CANCELLED);
            k = HgErrorKind.CANCELLED;
        }
        if (k == null && deadlineNanos != 0 && System.nanoTime() - deadlineNanos > 0) {
            trip(HgErrorKind.TIMEOUT);
            k = HgErrorKind.TIMEOUT;
        }
        if (k != null) {
            throw new RemoteException(k, k == HgErrorKind.CANCELLED ? "the operation was cancelled" : "the operation timed out");
        }
    }

    /**
     * Wraps an input stream so that every read is timed against the read limit.
     *
     * @param in the stream to guard
     * @return the guarded stream; its reads throw {@link RemoteException} on deadline or cancellation, and a
     *     {@link java.net.SocketTimeoutException} when a read limit inside an {@link #ownReadLimit()} region expires
     */
    InputStream guard(InputStream in) {
        return new InputStream() {
            @Override
            public int read() throws IOException {
                byte[] one = new byte[1];
                int n = read(one, 0, 1);
                return n < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                check();
                reading = in;
                readStarted = System.nanoTime();
                Scope own = scope;
                try {
                    int n = in.read(b, off, len);
                    if (n < 0 && own != null && own.expired) {
                        throw new java.net.SocketTimeoutException("read timed out");
                    }
                    return n;
                } catch (IOException e) {
                    if (own != null && own.expired && failure == null) {
                        throw new java.net.SocketTimeoutException("read timed out");
                    }
                    throw translate(e);
                } finally {
                    readStarted = 0;
                }
            }

            @Override
            public void close() throws IOException {
                in.close();
            }
        };
    }

    @Override
    public void close() {
        stop = true;
        thread.interrupt();
    }
}
