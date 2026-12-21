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
package io.github.search5.hg4j.internal.sig;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * Turns a producer that pushes content into an {@link OutputStream} (for example a filelog revision read) into an
 * {@link InputStream}. It lets a large {@code .hgsigs} flow into a new revision without being collected on the heap.
 *
 * @apiNote Not thread safe for readers. A failure of the producer is thrown from {@code read} as an {@link IOException}.
 *     Closing the stream interrupts and ends the producer thread.
 * @implNote The producer runs on a daemon thread and at most 16 chunks of 64 KiB are buffered, so the heap use is bounded to
 *     about 1 MiB plus the chunk being filled.
 */
public final class ProducedStream extends InputStream {
    /** Writes the content to be read through the stream. */
    @FunctionalInterface
    public interface Producer {
        /**
         * Writes the whole content.
         *
         * @param out sink for the content
         * @throws IOException if producing fails; the reader sees it from {@code read}
         */
        void writeTo(OutputStream out) throws IOException;
    }

    private record Failure(Throwable error) {}

    private static final Object END = new Object();
    private static final int CHUNK = 64 * 1024;

    private final BlockingQueue<Object> queue = new ArrayBlockingQueue<>(16);
    private final Thread thread;
    private byte[] current = new byte[0];
    private int at;
    private boolean done;
    private boolean closed;

    /**
     * Starts the producer thread.
     *
     * @param producer writes the content; it runs on a new daemon thread
     */
    public ProducedStream(Producer producer) {
        this.thread = new Thread(() -> {
            try {
                ChunkOut out = new ChunkOut();
                producer.writeTo(out);
                out.flushChunk();
                queue.put(END);
            } catch (InterruptedException | InterruptedIOException e) {
                // closed: stop writing
            } catch (IOException | RuntimeException e) {
                try {
                    queue.put(new Failure(e));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "hg4j-produced-stream");
        thread.setDaemon(true);
        thread.start();
    }

    private final class ChunkOut extends OutputStream {
        private byte[] buf = new byte[CHUNK];
        private int used;

        @Override
        public void write(int b) throws IOException {
            if (used == buf.length) {
                flushChunk();
            }
            buf[used++] = (byte) b;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            while (len > 0) {
                if (used == buf.length) {
                    flushChunk();
                }
                int n = Math.min(len, buf.length - used);
                System.arraycopy(b, off, buf, used, n);
                used += n;
                off += n;
                len -= n;
            }
        }

        void flushChunk() throws IOException {
            if (used == 0) {
                return;
            }
            byte[] full = used == buf.length ? buf : java.util.Arrays.copyOf(buf, used);
            buf = new byte[CHUNK];
            used = 0;
            try {
                queue.put(full);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("closed");
            }
        }
    }

    private boolean fill() throws IOException {
        while (at >= current.length) {
            if (done || closed) {
                return false;
            }
            Object o;
            try {
                o = queue.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted");
            }
            if (o == END) {
                done = true;
                return false;
            }
            if (o instanceof Failure f) {
                done = true;
                if (f.error() instanceof IOException io) {
                    throw io;
                }
                throw new IOException(f.error());
            }
            current = (byte[]) o;
            at = 0;
        }
        return true;
    }

    @Override
    public int read() throws IOException {
        return fill() ? current[at++] & 0xff : -1;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) {
            return 0;
        }
        if (!fill()) {
            return -1;
        }
        int n = Math.min(len, current.length - at);
        System.arraycopy(current, at, b, off, n);
        at += n;
        return n;
    }

    @Override
    public void close() {
        closed = true;
        thread.interrupt();
        queue.clear();
    }
}
