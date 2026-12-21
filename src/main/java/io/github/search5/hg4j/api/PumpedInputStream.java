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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.Cleaner;
import org.jspecify.annotations.Nullable;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * Turns a push-style read (a function that writes content to an {@code OutputStream}) into a pull-style {@code InputStream}.
 *
 * <p>One worker thread puts chunks (at most 64 KiB each) into a small queue (4 chunks) and the reader drains it, so heap use does
 * not grow with the content length. An error in the worker (verification failure, repository corruption) is thrown by
 * {@code read} as an {@link IOException} after the part already read has been delivered, so short or wrong content never ends as
 * a success. {@link #close()} stops the worker and waits for it to finish.
 *
 * @implNote If the stream is dropped without being closed (it is garbage collected), a {@link Cleaner} wakes the worker and ends
 * it. The worker holds only the {@link State}, never this object. When the queue is full, the worker is woken by an interrupt, so
 * there is no periodic polling.
 */
final class PumpedInputStream extends InputStream {
    /** Writes the content to {@code out}. */
    interface Source {
        void writeTo(OutputStream out) throws IOException;
    }

    private static final int CHUNKS = 4;
    private static final byte[] END = new byte[0];
    private static final Cleaner CLEANER = Cleaner.create();

    /** State shared by the worker and the reader. It must not refer to the reader object, so that an abandoned stream can be collected. */
    static final class State {
        final BlockingQueue<Object> queue = new ArrayBlockingQueue<>(CHUNKS + 2);
        volatile boolean closed;
        @Nullable Thread worker;

        void shut() {
            closed = true;
            queue.clear();
            Thread w = worker;
            if (w != null) {
                w.interrupt();
            }
        }
    }

    private final State state = new State();
    private final BlockingQueue<Object> queue = state.queue;
    private final Thread worker;
    private volatile boolean closed;
    private byte[] current = END;
    private int pos;
    private boolean finished;

    PumpedInputStream(Source source) {
        State st = state;
        worker = new Thread(() -> run(st, source), "hg4j-cat-stream");
        worker.setDaemon(true);
        st.worker = worker;
        CLEANER.register(this, st::shut);
        worker.start();
    }

    /** Tells whether the worker thread is alive (for tests). */
    boolean workerAlive() {
        return worker.isAlive();
    }

    private static void run(State state, Source source) {
        Object last = END;
        try {
            source.writeTo(new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    write(new byte[] {(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    int at = off;
                    int end = off + len;
                    while (at < end) {
                        int n = Math.min(64 << 10, end - at);
                        offer(state, java.util.Arrays.copyOfRange(b, at, at + n));
                        at += n;
                    }
                }
            });
        } catch (IOException | RuntimeException | Error e) {
            last = e;
        }
        try {
            offer(state, last);
        } catch (IOException e) {
            // the reader has already closed the stream
        }
    }

    private static void offer(State state, Object item) throws IOException {
        try {
            if (state.closed) {
                throw new IOException("the stream was closed");
            }
            state.queue.put(item); // close and abandonment wake the worker with an interrupt
            if (state.closed) {
                throw new IOException("the stream was closed");
            }
        } catch (InterruptedException e) {
            throw new java.io.InterruptedIOException(state.closed ? "the stream was closed" : "interrupted");
        }
    }

    /**
     * Waits for the first chunk, the end or a failure, whichever comes first.
     *
     * @return the error if the failure happened before any data (a missing object, censorship or corruption; the caller turns
     *         it into an exception with a kind), otherwise {@code null}
     */
    Throwable awaitStart() {
        try {
            Object item = queue.take();
            if (item == END) {
                finished = true;
            } else if (item instanceof byte[] b) {
                current = b;
                pos = 0;
            } else {
                finished = true;
                return (Throwable) item;
            }
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new java.io.InterruptedIOException("interrupted");
        }
    }

    private boolean fill() throws IOException {
        if (pos < current.length) {
            return true;
        }
        if (finished) {
            return false;
        }
        if (closed) {
            throw new IOException("the stream is closed");
        }
        Object item;
        try {
            item = queue.take();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new java.io.InterruptedIOException("interrupted");
        }
        if (item == END) {
            finished = true;
            return false;
        }
        if (item instanceof byte[] b) {
            current = b;
            pos = 0;
            return true;
        }
        finished = true;
        if (item instanceof IOException io) {
            throw new IOException(io.getMessage(), io);
        }
        if (item instanceof RuntimeException re) {
            throw new IOException(re.getMessage(), re);
        }
        throw new IOException("reading failed", (Throwable) item);
    }

    @Override
    public int read() throws IOException {
        if (!fill()) {
            return -1;
        }
        return current[pos++] & 0xff;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        java.util.Objects.checkFromIndexSize(off, len, b.length);
        if (len == 0) {
            return 0;
        }
        if (!fill()) {
            return -1;
        }
        int n = Math.min(len, current.length - pos);
        System.arraycopy(current, pos, b, off, n);
        pos += n;
        return n;
    }

    @Override
    public int available() {
        return current.length - pos;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        state.shut();
        try {
            worker.join(10_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
