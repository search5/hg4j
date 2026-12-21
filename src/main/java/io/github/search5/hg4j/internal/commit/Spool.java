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
package io.github.search5.hg4j.internal.commit;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.jspecify.annotations.Nullable;

/**
 * Output stream that holds the content between two filter steps.
 *
 * <p>Content up to {@link #MEMORY_LIMIT} stays in memory; more is moved to a scratch file inside the repository so that the
 * heap does not grow with the content size. After the stream is closed the content can be read again from the start any
 * number of times with {@link #open()}. {@link #delete()} removes the scratch file.
 *
 * @implNote Not thread safe. The scratch file is created through {@code Recovery.newScratchFile}, so a file left behind by
 *     a crash is recognized and cleaned up later.
 */
final class Spool extends OutputStream {
    /** Number of bytes kept in memory before the content moves to a scratch file (4 MiB). */
    static final int MEMORY_LIMIT = 4 << 20;

    private final Path dir;
    private ByteArrayOutputStream mem = new ByteArrayOutputStream();
    private @Nullable OutputStream spill;
    private @Nullable Path file;
    private long length;
    private boolean closed;

    /** @param dir directory in which the scratch file is created when the content outgrows memory */
    Spool(Path dir) {
        this.dir = dir;
    }

    @Override
    public void write(int b) throws IOException {
        write(new byte[] {(byte) b}, 0, 1);
    }

    /**
     * {@inheritDoc}
     *
     * @throws IOException if the spool is closed or the scratch file cannot be written
     */
    @Override
    public void write(byte[] b, int off, int len) throws IOException {
        if (closed) {
            throw new IOException("the spool is closed");
        }
        if (spill == null && mem.size() + (long) len > MEMORY_LIMIT) {
            file = io.github.search5.hg4j.internal.txn.Recovery.newScratchFile(dir, "filter");
            spill = Files.newOutputStream(file, StandardOpenOption.WRITE);
            mem.writeTo(spill);
            mem = new ByteArrayOutputStream(0);
        }
        if (spill != null) {
            spill.write(b, off, len);
        } else {
            mem.write(b, off, len);
        }
        length += len;
    }

    @Override
    public void close() throws IOException {
        if (!closed) {
            closed = true;
            if (spill != null) {
                spill.close();
            }
        }
    }

    /** Closes the spool if needed and returns a new stream over the whole content. */
    InputStream open() throws IOException {
        close();
        return file != null ? Files.newInputStream(file) : new ByteArrayInputStream(mem.toByteArray());
    }

    /** Closes the spool and removes the scratch file, if any. Failures are ignored. */
    void delete() {
        try {
            if (spill != null) {
                spill.close();
            }
            if (file != null) {
                io.github.search5.hg4j.internal.txn.Recovery.discardScratch(file);
            }
        } catch (IOException e) {
            // an undeleted scratch file is not repository data
        }
    }
}
