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
package io.github.search5.hg4j.internal.lfs;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Common path for reading the content of an object that a pointer or standin refers to; cat, archive, diff and merge all use
 * it.
 *
 * @apiNote Looks only at the object folder of this repository: the user cache is not consulted and nothing is downloaded.
 * @implNote Content is read as a stream, so the heap use does not grow with the object size.
 */
public final class LfsContent {
    private LfsContent() {}

    /**
     * Opens an object file as a stream that verifies length and hash while it is read.
     *
     * @param dir object folder
     * @param name object name (the hash)
     * @param expectedLength size recorded in the pointer, or -1 if unknown
     * @return the verifying stream; the caller closes it
     * @throws java.nio.file.NoSuchFileException if the file does not exist (an empty content or the pointer is never
     *     substituted)
     * @throws IOException if the file cannot be opened
     * @apiNote If the content differs from its name or length, an {@link ObjectStoreException} with reason {@code MISMATCH} is
     *     thrown by the read that would return the end ({@code -1}); the caller must read to the end for the check to
     *     complete. Bytes beyond the declared length are not passed on: the read that would deliver them fails at once.
     */
    public static InputStream open(ObjectDir dir, String name, long expectedLength) throws IOException {
        InputStream raw = Files.newInputStream(dir.path(name));
        MessageDigest md;
        try {
            md = MessageDigest.getInstance(dir.algorithm());
        } catch (NoSuchAlgorithmException e) {
            raw.close();
            throw new IllegalStateException(e);
        }
        return new Verifying(raw, md, name, expectedLength);
    }

    /** Stream wrapper that counts bytes and hashes them; the verdict is given at end of stream. */
    private static final class Verifying extends InputStream {
        private final InputStream in;
        private final MessageDigest md;
        private final String name;
        private final long expected;
        private long total;
        private boolean done;

        Verifying(InputStream in, MessageDigest md, String name, long expected) {
            this.in = in;
            this.md = md;
            this.name = name;
            this.expected = expected;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (done) {
                return -1;
            }
            if (len == 0) {
                return 0;
            }
            int n = in.read(b, off, len);
            if (n < 0) {
                done = true;
                if (expected >= 0 && total != expected || !HexFormat.of().formatHex(md.digest()).equals(name)) {
                    throw mismatch();
                }
                return -1;
            }
            total += n;
            if (expected >= 0 && total > expected) {
                done = true;
                throw mismatch();
            }
            md.update(b, off, n);
            return n;
        }

        @Override
        public void close() throws IOException {
            in.close();
        }

        private static ObjectStoreException mismatch() {
            return new ObjectStoreException(ObjectStoreException.Reason.MISMATCH, "object content does not match its hash");
        }
    }
}
