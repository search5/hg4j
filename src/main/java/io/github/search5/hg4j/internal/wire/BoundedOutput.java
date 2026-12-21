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
package io.github.search5.hg4j.internal.wire;

import io.github.search5.hg4j.internal.common.ByteBlocks;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Collects the hook output of a read request (the text that goes to the SSH error channel) with a hard limit.
 *
 * <p>At most 16 MiB are kept; the rest is discarded and one notice line is appended at the end. The hook itself always runs to
 * completion.
 *
 * @implNote Bytes are held in chunked blocks and {@link #writeTo} streams them without making a copy; the array of the superclass
 *     is never used. {@link #toByteArray()} does make one copy of the whole content. {@link #reset()} is not supported. Methods
 *     are synchronized because hook output may come from several threads.
 */
final class BoundedOutput extends ByteArrayOutputStream {
    private static final int LIMIT = 16 << 20;
    private static final byte[] NOTICE = "warning: hook output truncated at 16 MiB\n".getBytes(StandardCharsets.US_ASCII);

    private final ByteBlocks blocks = new ByteBlocks();
    private boolean truncated;

    BoundedOutput() {
        super(0);
    }

    @Override
    public synchronized void write(int b) {
        if (blocks.size() < LIMIT) {
            blocks.write(b);
        } else {
            truncated = true;
        }
    }

    @Override
    public synchronized void write(byte[] b, int off, int len) {
        int room = LIMIT - blocks.size();
        blocks.write(b, off, Math.min(len, room));
        truncated |= len > room;
    }

    @Override
    public synchronized int size() {
        return blocks.size() + (truncated ? NOTICE.length : 0);
    }

    @Override
    public synchronized void writeTo(OutputStream out) throws IOException {
        blocks.writeTo(out);
        if (truncated) {
            out.write(NOTICE);
        }
    }

    @Override
    public synchronized byte[] toByteArray() {
        ByteArrayOutputStream all = new ByteArrayOutputStream(size());
        try {
            writeTo((OutputStream) all);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return all.toByteArray();
    }

    @Override
    public synchronized void reset() {
        throw new UnsupportedOperationException();
    }
}
