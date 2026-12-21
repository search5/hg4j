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

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.function.Consumer;

/**
 * Collects the human-readable text sent by a remote and splits it into {@code remote: } lines.
 *
 * <p>A line ends with LF, CR, or CRLF, and a trailing remainder without a newline is also a line (as observed in Mercurial
 * 7.2). The thread that adds data and the thread that delivers lines may differ; the methods are synchronized.
 *
 * @implNote Memory is bounded: lines not yet delivered are kept only up to the last {@code KEEP} (64 KiB) bytes, and older
 *     lines are dropped. A single line longer than {@code KEEP} is split into pieces of that size.
 */
public final class RemoteLines {
    private static final int KEEP = 64 * 1024;

    private final ArrayDeque<byte[]> ready = new ArrayDeque<>();
    private final ByteArrayOutputStream partial = new ByteArrayOutputStream();
    private int readyBytes;
    private boolean afterCr;

    /**
     * Reads a stream to its end and hands over each line prefixed with {@code remote: }.
     *
     * @param payload stream of the remote's text; read to its end but not closed
     * @param sink receives each line; its exceptions are ignored
     * @throws java.io.IOException if reading the stream fails
     * @apiNote Only the last 64 KiB or so of the text is kept and delivered.
     */
    public static void relay(java.io.InputStream payload, Consumer<String> sink) throws java.io.IOException {
        RemoteLines lines = new RemoteLines();
        byte[] buf = new byte[8192];
        for (int n; (n = payload.read(buf)) >= 0;) {
            lines.add(buf, n);
        }
        lines.finish();
        lines.deliver(sink);
    }

    synchronized void add(byte[] b, int len) {
        for (int i = 0; i < len; i++) {
            byte c = b[i];
            if (c == '\n' && afterCr) {
                afterCr = false;
                continue;
            }
            afterCr = c == '\r';
            if (c == '\n' || c == '\r') {
                endLine();
            } else {
                partial.write(c);
                if (partial.size() >= KEEP) {
                    endLine();
                }
            }
        }
    }

    /** Marks the end of input and turns an unterminated remainder into a line. */
    synchronized void finish() {
        if (partial.size() > 0) {
            endLine();
        }
    }

    private void endLine() {
        byte[] line = partial.toByteArray();
        partial.reset();
        ready.add(line);
        readyBytes += line.length + 1;
        while (readyBytes > KEEP && ready.size() > 1) {
            readyBytes -= ready.remove().length + 1;
        }
    }

    private synchronized byte[] next() {
        byte[] line = ready.poll();
        if (line != null) {
            readyBytes -= line.length + 1;
        }
        return line;
    }

    /** Delivers the collected lines on the calling thread; a failure in the sink does not affect the caller. */
    void deliver(Consumer<String> sink) {
        for (byte[] line; (line = next()) != null;) {
            try {
                sink.accept("remote: " + new String(line, StandardCharsets.UTF_8));
            } catch (RuntimeException ignored) {
                // a failing notification must not break the transfer
            }
        }
    }
}
