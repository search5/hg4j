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

import io.github.search5.hg4j.model.SigFileKind;
import io.github.search5.hg4j.model.SigLine;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * Pull iterator over the {@link SigLine} entries parsed from a signature file. The lines are never collected into a list, so
 * memory stays bounded for any file size.
 *
 * <p>An {@link InputStream} source is read chunk by chunk on the calling thread. A {@link Producer} source (content pushed into
 * an {@link OutputStream}, such as a repository file streamed out of a revlog) is bridged through a short-lived daemon thread and
 * a small bounded queue.
 *
 * @apiNote Not thread safe. Call {@link #close()} when abandoning the iteration early; for a producer source this interrupts
 *     the producer thread. Read failures surface from {@link #hasNext()} or {@link #next()} as {@link UncheckedIOException}.
 */
public abstract class LineStream implements Iterator<SigLine>, AutoCloseable {
    /** Stops the iteration and releases any producer thread; later calls to {@link #hasNext()} may return {@code false}. */
    @Override
    public abstract void close();

    /** Writes the content to be parsed into an output stream; used for sources that cannot be offered as an input stream. */
    @FunctionalInterface
    public interface Producer {
        /**
         * Writes the whole content.
         *
         * @param out sink that parses what is written; it must not be used after this method returns
         * @throws IOException if producing the content fails; the error is rethrown to the consumer of the iterator
         */
        void writeTo(OutputStream out) throws IOException;
    }

    /**
     * Parses an input stream line by line.
     *
     * @param in source of the file content; the caller closes it
     * @param kind which signature file the content belongs to
     * @return an iterator over the parsed lines
     */
    public static LineStream of(InputStream in, SigFileKind kind) {
        return new FromInput(in, kind);
    }

    /**
     * Parses the content written by a producer line by line.
     *
     * @param producer writes the content; it runs on a separate daemon thread started by this call
     * @param kind which signature file the content belongs to
     * @return an iterator over the parsed lines; draining or closing it ends the producer thread
     */
    public static LineStream of(Producer producer, SigFileKind kind) {
        return new FromProducer(producer, kind);
    }

    /** Reads on demand in 64 KiB chunks; {@code ready} holds the lines of the chunk parsed last. */
    private static final class FromInput extends LineStream {
        private final InputStream in;
        private final SigLineParser parser;
        private final ArrayDeque<SigLine> ready = new ArrayDeque<>();
        private final byte[] chunk = new byte[64 * 1024];
        private boolean eof;
        private boolean closed;

        FromInput(InputStream in, SigFileKind kind) {
            this.in = in;
            this.parser = new SigLineParser(kind, ready::add);
        }

        private void fill() {
            while (ready.isEmpty() && !eof && !closed) {
                try {
                    int n = in.read(chunk);
                    if (n < 0) {
                        parser.finish();
                        eof = true;
                    } else {
                        parser.write(chunk, 0, n);
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }

        @Override
        public boolean hasNext() {
            fill();
            return !ready.isEmpty();
        }

        @Override
        public SigLine next() {
            fill();
            if (ready.isEmpty()) {
                throw new NoSuchElementException();
            }
            return ready.poll();
        }

        @Override
        public void close() {
            closed = true;
            ready.clear();
        }
    }

    /**
     * Runs the producer on a daemon thread that pushes lines into a bounded queue.
     *
     * @implNote The queue holds at most 256 entries, so the producer blocks while the consumer is slow. A failure of the producer
     *     is queued as a {@code Failure} marker and rethrown to the consumer once; the end of content is a sentinel object.
     *     Closing interrupts the thread, which then stops silently.
     */
    private static final class FromProducer extends LineStream {
        private record Failure(Throwable error) {}

        private static final Object END = new Object();
        private final BlockingQueue<Object> queue = new ArrayBlockingQueue<>(256);
        private final Thread thread;
        private Object head;
        private boolean closed;

        FromProducer(Producer producer, SigFileKind kind) {
            this.thread = new Thread(() -> {
                SigLineParser parser = new SigLineParser(kind, line -> {
                    try {
                        queue.put(line);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new UncheckedIOException(new java.io.InterruptedIOException("closed"));
                    }
                });
                try {
                    producer.writeTo(parser);
                    parser.finish();
                    queue.put(END);
                } catch (InterruptedException | UncheckedIOException e) {
                    // closed: stop writing
                } catch (IOException | RuntimeException e) {
                    try {
                        queue.put(new Failure(e));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
            }, "hg4j-sig-lines");
            thread.setDaemon(true);
            thread.start();
        }

        private void peek() {
            if (head != null || closed) {
                return;
            }
            try {
                head = queue.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new UncheckedIOException(new java.io.InterruptedIOException("interrupted"));
            }
        }

        @Override
        public boolean hasNext() {
            peek();
            if (head instanceof Failure f) {
                head = END;
                if (f.error() instanceof IOException io) {
                    throw new UncheckedIOException(io);
                }
                throw (RuntimeException) f.error();
            }
            return head != null && head != END;
        }

        @Override
        public SigLine next() {
            if (!hasNext()) {
                throw new NoSuchElementException();
            }
            SigLine l = (SigLine) head;
            head = null;
            return l;
        }

        @Override
        public void close() {
            closed = true;
            thread.interrupt();
            queue.clear();
        }
    }
}
