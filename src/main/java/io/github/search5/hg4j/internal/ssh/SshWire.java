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
package io.github.search5.hg4j.internal.ssh;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import org.jspecify.annotations.Nullable;

/**
 * Reads and writes the primitives of the SSH stream: bounded lines, length-prefixed values (pure decimal lengths, no
 * up-front allocation of the declared size) and length frames. Reads are not thread-safe; one instance wraps one input stream.
 */
final class SshWire {
    /** The input broke the protocol rules; the session ends. */
    static final class Violation extends IOException {
        private static final long serialVersionUID = 1L;

        Violation(String message) {
            super(message);
        }
    }

    /**
     * Result of reading a line.
     *
     * @param bytes the line without the final {@code \n}, truncated to the limit
     * @param overflow whether the line was longer than the limit and the rest was discarded
     */
    record Line(byte[] bytes, boolean overflow) {}

    private final InputStream in;

    SshWire(InputStream in) {
        this.in = in;
    }

    InputStream in() {
        return in;
    }

    /**
     * Reads up to the next {@code \n}, keeping only the first {@code max} bytes and discarding the rest of the line, so a
     * hostile peer cannot make the line buffer grow without bound.
     *
     * @param max maximum number of bytes kept
     * @return the line, or {@code null} when the input ended without a line end (including a partial line) or had nothing
     * @throws IOException on a read error
     */
    @Nullable Line readLine(int max) throws IOException {
        byte[] buf = new byte[Math.min(max, 256)];
        int n = 0;
        boolean overflow = false;
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') {
                byte[] out = new byte[n];
                System.arraycopy(buf, 0, out, 0, n);
                return new Line(out, overflow);
            }
            if (n < max) {
                if (n == buf.length) {
                    buf = java.util.Arrays.copyOf(buf, Math.min(max, buf.length * 2));
                }
                buf[n++] = (byte) c;
            } else {
                overflow = true;
            }
        }
        return null;
    }

    /**
     * Parses a number made of decimal digits only (no sign, no spaces). An overflow saturates at {@code Long.MAX_VALUE} so the
     * caller's limit comparison rejects it.
     *
     * @throws Violation when the range is empty or contains a non-digit
     */
    static long decimal(byte[] b, int from, int to) throws Violation {
        if (to <= from) {
            throw new Violation("empty number");
        }
        long n = 0;
        for (int i = from; i < to; i++) {
            if (b[i] < '0' || b[i] > '9') {
                throw new Violation("bad number");
            }
            n = n > (Long.MAX_VALUE - 9) / 10 ? Long.MAX_VALUE : n * 10 + (b[i] - '0');
        }
        return n;
    }

    /**
     * Reads exactly {@code len} bytes, growing the buffer as data arrives instead of allocating the declared length up front.
     *
     * @throws Violation when the input ends first
     */
    byte[] readExactly(long len) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream((int) Math.min(len, 8192));
        byte[] buf = new byte[(int) Math.min(Math.max(len, 1), 65536)];
        long left = len;
        while (left > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (r < 0) {
                throw new Violation("input ended inside a value");
            }
            out.write(buf, 0, r);
            left -= r;
        }
        return out.toByteArray();
    }

    // ---- writing ----

    static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    /** Writes {@code <length>\n<bytes>}. */
    static void writeFrame(OutputStream out, byte[] body) throws IOException {
        out.write(ascii(body.length + "\n"));
        out.write(body);
    }
}
