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
package io.github.search5.hg4j.internal.common;

import java.io.OutputStream;
import java.util.Arrays;

/**
 * Byte sink for data whose length is announced by its producer.
 *
 * <p>The announced length may be corrupt or hostile, so the buffer is never sized from it up front; it grows with the data
 * that actually arrives. Once the real data fills one eighth of the announced length the buffer jumps to the announced
 * length in one step, so the peak heap stays near 1.13 times the text size and the allocation never exceeds a small
 * multiple of what was read. Not thread-safe.
 *
 * @implNote After the jump there is no further copying, and if the final length matches the buffer size
 *     {@link #toByteArray()} returns the internal array without copying. An announced length that is not positive, or
 *     larger than three quarters of the maximum heap (or the array limit), is ignored and the buffer doubles instead.
 *     Growing past the array limit raises {@link IllegalStateException}.
 */
public final class DeclaredBuffer extends OutputStream {
    private static final int FIRST = 256 << 10;
    private static final int MAX_ARRAY = Integer.MAX_VALUE - 8;

    private final int declared;
    private byte[] buf;
    private int len;

    /**
     * Creates a buffer.
     *
     * @param declared announced length in bytes; zero or negative if unknown
     */
    public DeclaredBuffer(long declared) {
        long trusted = Math.min(Runtime.getRuntime().maxMemory() / 4 * 3, MAX_ARRAY);
        this.declared = declared > 0 && declared <= trusted ? (int) declared : 0;
        this.buf = new byte[this.declared == 0 ? 256 : Math.min(this.declared, FIRST)];
    }

    @Override
    public void write(int b) {
        ensure(1);
        buf[len++] = (byte) b;
    }

    @Override
    public void write(byte[] b, int off, int n) {
        ensure(n);
        System.arraycopy(b, off, buf, len, n);
        len += n;
    }

    private void ensure(int more) {
        long need = (long) len + more;
        if (need <= buf.length) {
            return;
        }
        if (need > MAX_ARRAY) {
            throw new IllegalStateException("text is too large for a byte array");
        }
        long next = Math.min(Math.max(need, (long) buf.length * 2), MAX_ARRAY);
        if (declared > 0 && need <= declared) {
            int eighth = declared / 8;
            next = need <= eighth ? Math.min(next, eighth) : declared;
        }
        buf = Arrays.copyOf(buf, (int) next);
    }

    /**
     * Returns the bytes written so far.
     *
     * @return the internal array itself if it is exactly full, otherwise a copy
     */
    public byte[] toByteArray() {
        return len == buf.length ? buf : Arrays.copyOf(buf, len);
    }
}
