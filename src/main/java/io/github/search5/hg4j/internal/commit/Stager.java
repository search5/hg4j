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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.format.ExtraEntry;
import io.github.search5.hg4j.internal.format.FilelogText;
import io.github.search5.hg4j.internal.revlog.Filelog;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Output stream that collects the stored text of a file revision (header plus content).
 *
 * <p>Up to {@link #MEMORY_LIMIT} bytes stay in memory; more goes to a scratch file inside the repository so that the heap
 * does not grow with the content size. The header is added only when copy metadata exists or the content starts with
 * {@code \1\n}, in which case an empty header is inserted so the content is not mistaken for metadata.
 *
 * @implNote Not thread safe. After {@link #finish()} the caller owns the {@link Staged} result and must call
 *     {@link Staged#delete()}; if the request fails before that, {@link #abandon()} removes the scratch file.
 */
final class Stager extends OutputStream {
    /** Number of bytes kept in memory before the text moves to a scratch file (4 MiB). */
    static final int MEMORY_LIMIT = 4 << 20;
    /** Length limit of one revlog revision: the signed 32-bit maximum minus one byte for the {@code u} prefix of uncompressed text. */
    static final long MAX_LENGTH = Integer.MAX_VALUE - 1L;

    /** Check called between long steps, used for cancellation. */
    @FunctionalInterface
    interface Tick {
        /** @throws IOException to stop the work, for example when the request was cancelled */
        void run() throws IOException;
    }

    /**
     * The collected stored text. If {@code mem} is {@code null} the text is in {@code file}.
     *
     * @param mem the text when it fits in memory, otherwise {@code null}
     * @param file the scratch file holding the text, otherwise {@code null}
     * @param length the length of header plus content
     * @param headerLen the length of the header at the start of the text
     */
    record Staged(byte @Nullable [] mem, @Nullable Path file, long length, int headerLen) {
        /** Removes the scratch file, if any. Failures are ignored. */
        void delete() {
            if (file != null) {
                try {
                    io.github.search5.hg4j.internal.txn.Recovery.discardScratch(file);
                } catch (IOException e) {
                    // a leftover scratch file is not repository data, even if it is never removed
                }
            }
        }

        /** Opens the content without the header, from the start. */
        InputStream openContent() throws IOException {
            InputStream in = openFull();
            in.skipNBytes(headerLen);
            return in;
        }

        /** Opens the whole stored text including the header, from the start; used to compute the node id. */
        InputStream openFull() throws IOException {
            return mem != null ? new java.io.ByteArrayInputStream(mem) : Files.newInputStream(file);
        }

        /** Returns whether the content (without header) equals the content of revision {@code rev} of {@code fl}. */
        boolean sameAs(Filelog fl, int rev) throws IOException {
            return sameAs(fl, rev, () -> {});
        }

        /**
         * Compares the content with revision {@code rev} of {@code fl}, calling {@code tick} after every 4 MiB compared.
         *
         * @param fl the file log
         * @param rev the revision to compare with
         * @param tick the cancellation check
         * @return {@code true} if both have the same bytes
         * @throws IOException if reading fails or {@code tick} throws
         * @implNote The revision is streamed and compared chunk by chunk, so the heap does not depend on the size. After a
         *     difference is found the rest is read but no longer compared.
         */
        boolean sameAs(Filelog fl, int rev, Tick tick) throws IOException {
            try (InputStream in = mem != null ? new java.io.ByteArrayInputStream(mem) : Files.newInputStream(file)) {
                in.skipNBytes(headerLen);
                long[] seen = {0};
                long[] ticked = {0};
                boolean[] differ = {false};
                OutputStream cmp = new OutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        write(new byte[] {(byte) b}, 0, 1);
                    }

                    @Override
                    public void write(byte[] buf, int off, int len) throws IOException {
                        if (differ[0]) {
                            return;
                        }
                        byte[] exp = in.readNBytes(len);
                        seen[0] += len;
                        if (seen[0] - ticked[0] >= (4 << 20)) {
                            ticked[0] = seen[0];
                            tick.run();
                        }
                        if (exp.length != len || !Arrays.equals(exp, 0, len, buf, off, off + len)) {
                            differ[0] = true;
                        }
                    }
                };
                fl.content(rev, cmp);
                return !differ[0] && seen[0] == length - headerLen && in.read() < 0;
            }
        }
    }

    private final Path dir;
    private final long maxLength;
    private final int memoryLimit;
    private final ByteArrayOutputStream head = new ByteArrayOutputStream();
    private ByteArrayOutputStream mem = new ByteArrayOutputStream();
    private @Nullable OutputStream spill;
    private @Nullable Path spillFile;
    private boolean decided;
    private long length;
    private int headerLen;

    /**
     * Creates a stager with the default limits.
     *
     * @param dir directory for the scratch file
     * @param meta metadata such as copy information; empty means the first two content bytes decide whether a header is needed
     */
    Stager(Path dir, List<ExtraEntry> meta) {
        this(dir, meta, MAX_LENGTH);
    }

    /**
     * Creates a stager with a length limit.
     *
     * @param dir directory for the scratch file
     * @param meta metadata such as copy information
     * @param maxLength limit of the stored text length; input that may become a large file is accepted without a limit and checked after the storage route is chosen
     */
    Stager(Path dir, List<ExtraEntry> meta, long maxLength) {
        this(dir, meta, maxLength, MEMORY_LIMIT);
    }

    /**
     * Creates a stager with explicit limits.
     *
     * @param dir directory for the scratch file
     * @param meta metadata such as copy information
     * @param maxLength limit of the stored text length
     * @param memoryLimit number of bytes above which the text moves to a scratch file; pass a smaller value when the request already holds much memory
     */
    Stager(Path dir, List<ExtraEntry> meta, long maxLength, int memoryLimit) {
        this.memoryLimit = memoryLimit;
        this.dir = dir;
        this.maxLength = maxLength;
        byte[] fixedHeader = meta.isEmpty() ? null : FilelogText.build(meta, new byte[0]);
        if (fixedHeader != null) {
            decided = true;
            mem.writeBytes(fixedHeader);
            length = fixedHeader.length;
            headerLen = fixedHeader.length;
        }
    }

    @Override
    public void write(int b) throws IOException {
        write(new byte[] {(byte) b}, 0, 1);
    }

    /**
     * {@inheritDoc}
     *
     * @throws CommitException with kind {@code TOO_BIG} if the stored text exceeds the length limit
     * @throws IOException if the scratch file cannot be written
     */
    @Override
    public void write(byte[] b, int off, int len) throws IOException {
        int o = off;
        int n = len;
        while (!decided && n > 0) {
            head.write(b[o]);
            o++;
            n--;
            if (head.size() == 2) {
                decide();
            }
        }
        if (n > 0) {
            put(b, o, n);
        }
    }

    // The first two content bytes decide whether the header is needed; they are held back until then.
    private void decide() throws IOException {
        decided = true;
        byte[] h = head.toByteArray();
        if (h.length == 2 && h[0] == 1 && h[1] == '\n') {
            byte[] header = {1, '\n', 1, '\n'};
            put(header, 0, 4);
            headerLen = 4;
        }
        put(h, 0, h.length);
    }

    private void put(byte[] b, int off, int len) throws IOException {
        length += len;
        if (length > maxLength) {
            throw new CommitException(HgErrorKind.TOO_BIG, "a file is larger than 2 GiB");
        }
        if (spill == null && mem.size() + len > memoryLimit) {
            spillFile = io.github.search5.hg4j.internal.txn.Recovery.newScratchFile(dir, "stage");
            spill = Files.newOutputStream(spillFile, StandardOpenOption.WRITE);
            mem.writeTo(spill);
            mem = new ByteArrayOutputStream(0);
        }
        if (spill != null) {
            spill.write(b, off, len);
        } else {
            mem.write(b, off, len);
        }
    }

    /**
     * Ends the stream and returns the collected text.
     *
     * @return the stored text; the caller must delete it with {@link Staged#delete()}
     * @throws IOException if the scratch file cannot be closed or written
     */
    Staged finish() throws IOException {
        if (!decided) {
            decide();
        }
        if (spill != null) {
            spill.close();
            return new Staged(null, spillFile, length, headerLen);
        }
        return new Staged(mem.toByteArray(), null, length, headerLen);
    }

    /** Closes the stream and removes the scratch file, if any, after a failure. Failures are ignored. */
    void abandon() {
        try {
            if (spill != null) {
                spill.close();
            }
            if (spillFile != null) {
                io.github.search5.hg4j.internal.txn.Recovery.discardScratch(spillFile);
            }
        } catch (IOException e) {
            // an undeleted scratch file is not repository data
        }
    }
}
