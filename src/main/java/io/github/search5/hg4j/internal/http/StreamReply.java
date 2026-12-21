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
package io.github.search5.hg4j.internal.http;

import io.github.search5.hg4j.internal.wire.WireResponse;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import org.jspecify.annotations.Nullable;

/**
 * Streams a {@code stream} or {@code rawstream} response to the servlet response.
 *
 * <p>The first few KiB are held back without sending the status, so a server-side failure inside that window can still be
 * answered with a clean error status. A failure after the status was sent does not finish the compression and is reported as an
 * {@link IOException}, so that the container drops the connection without the final chunk and the truncated body cannot be
 * mistaken for a normal end.
 *
 * @implNote Heap use is bounded by the commit buffer; the body is produced and compressed on the fly. A failing response is
 *     closed through {@code discard}, which first blocks the path to the underlying stream so that no trailer is emitted, and
 *     then closes the compressor to release its resources. A compressor that is not closed (zstd) could otherwise write a
 *     fragment later from its finalizer into a response that the container has reused.
 */
final class StreamReply {
    /** Default number of bytes held back before the status is sent. */
    static final int DEFAULT_COMMIT_BUFFER = 8192;

    /** How the reply ended. */
    enum Outcome {
        /** Sent to the end (the status was sent). */
        SENT,
        /** A server-side failure happened before the status was sent: nothing went out, so the caller answers with an error status. */
        FAILED_BEFORE_COMMIT,
        /** Same, but caused by a shortage of heap: the caller answers 503. */
        FAILED_BEFORE_COMMIT_HEAP;

        boolean failedBeforeCommit() {
            return this != SENT;
        }
    }

    private StreamReply() {}

    /**
     * Writes the response.
     *
     * @param res the servlet response
     * @param resp the wire response to write
     * @param choice the compression, or {@code null} for no compression ({@code application/mercurial-0.1})
     * @param zlibLevel the zlib level; a value outside 0..9 selects the default
     * @param zstdLevel the zstd level
     * @param head true for a {@code HEAD} request: only the status is sent
     * @param tolerateClientLoss whether the call may end normally even if the response could not be delivered; used for the
     *     answer of a write that is already committed
     * @param commitBuffer the number of bytes held back before the status is sent
     * @return how the reply ended
     * @throws IOException on a failure after the status was sent
     */
    static Outcome write(HttpServletResponse res, WireResponse resp, Negotiation.@Nullable Choice choice, int zlibLevel, int zstdLevel,
            boolean head, boolean tolerateClientLoss, int commitBuffer) throws IOException {
        String contentType = choice == null ? "application/mercurial-0.1" : choice.contentType();
        Commit gate = new Commit(res, contentType, commitBuffer);
        if (head) {
            gate.commit();
            return Outcome.SENT;
        }
        OutputStream out = gate;
        try {
            if (choice != null) {
                out = choice.open(gate, zlibLevel, zstdLevel);
            }
            resp.writeTo(out);
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            discard(gate, out);
            if (!gate.committed) {
                return e instanceof OutOfMemoryError ? Outcome.FAILED_BEFORE_COMMIT_HEAP : Outcome.FAILED_BEFORE_COMMIT;
            }
            if (tolerateClientLoss && e instanceof IOException) {
                return Outcome.SENT; // the answer of a committed write could not be delivered: the call still ends normally
            }
            throw e instanceof IOException io ? io : new IOException("response aborted");
        }
        try {
            out.close();
            gate.close(); // sends the status and the remaining bytes even if the compressor does not close the stream below it (zstd)
        } catch (IOException e) {
            discard(gate, out);
            if (!tolerateClientLoss) {
                throw e;
            }
        }
        return Outcome.SENT;
    }

    /** Closes the compressor of an abandoned response; the path below is blocked first so that no trailer goes out. */
    private static void discard(Commit gate, OutputStream compressor) {
        gate.abandoned = true;
        try {
            compressor.close();
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            // the response has failed already
        }
    }

    /** Holds back the first {@code limit} bytes without sending the status. */
    private static final class Commit extends OutputStream {
        private final HttpServletResponse response;
        private final String contentType;
        private final byte[] buf;
        private int n;
        boolean committed;
        private boolean closed;
        /** The response is abandoned: later writes, flushes and closes are dropped. */
        boolean abandoned;
        private @Nullable OutputStream real;

        Commit(HttpServletResponse response, String contentType, int limit) {
            this.response = response;
            this.contentType = contentType;
            this.buf = new byte[limit];
        }

        void commit() throws IOException {
            if (!committed) {
                response.setStatus(200);
                response.setContentType(contentType);
                real = response.getOutputStream();
                committed = true;
            }
            if (n > 0) {
                real.write(buf, 0, n);
                n = 0;
            }
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (abandoned) {
                return;
            }
            if (!committed && n + len <= buf.length) {
                System.arraycopy(b, off, buf, n, len);
                n += len;
                return;
            }
            commit();
            real.write(b, off, len);
        }

        @Override
        public void flush() throws IOException {
            if (committed && !abandoned) {
                real.flush();
            }
        }

        @Override
        public void close() throws IOException {
            if (closed || abandoned) {
                return;
            }
            closed = true;
            commit();
            real.flush();
            real.close();
        }
    }
}
