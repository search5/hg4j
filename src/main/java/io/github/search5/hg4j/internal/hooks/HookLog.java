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
package io.github.search5.hg4j.internal.hooks;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Writes hook output line by line to the log, for runs that have no response to carry it (library calls, SSH without an
 * error channel).
 *
 * @implNote Lines are logged at {@code DEBUG} level and are split at {@value #LINE_MAX} bytes, so output is never collected on
 *     the heap. Bytes are not even buffered when {@code DEBUG} is disabled. Methods are synchronized.
 */
public final class HookLog extends OutputStream {
    private static final System.Logger LOG = System.getLogger("io.github.search5.hg4j.hooks");
    private static final int LINE_MAX = 4096;

    private final byte[] line = new byte[LINE_MAX];
    private int size;

    @Override
    public synchronized void write(int b) {
        if (b == '\n') {
            emit();
            return;
        }
        line[size++] = (byte) b;
        if (size == LINE_MAX) {
            emit();
        }
    }

    @Override
    public synchronized void write(byte[] b, int off, int len) {
        if (!LOG.isLoggable(System.Logger.Level.DEBUG)) {
            return;
        }
        for (int i = off; i < off + len; i++) {
            write(b[i]);
        }
    }

    /** A final line without a line feed is logged at the next {@code flush}. */
    @Override
    public synchronized void flush() {
        emit();
    }

    private void emit() {
        if (size > 0) {
            LOG.log(System.Logger.Level.DEBUG, "hook output: " + new String(line, 0, size, StandardCharsets.UTF_8));
            size = 0;
        }
    }
}
