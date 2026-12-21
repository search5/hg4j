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

import io.github.search5.hg4j.internal.revlog.Filelog;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.jspecify.annotations.Nullable;

/**
 * Helpers for largefiles standins ({@code .hglf/<path>}). A standin holds a 40-digit hex hash and a newline.
 *
 * @apiNote The content is data written by someone else and stored in the repository. It is used as an object name only when
 *     the value, after stripping leading and trailing ASCII whitespace, is exactly {@code [0-9a-f]{40}}; otherwise no path is
 *     built and no file is opened.
 */
public final class Standin {
    private static final byte[] DIR = ".hglf/".getBytes(StandardCharsets.US_ASCII);
    /** Read limit: a valid standin is 41 bytes, so anything much larger is treated as malformed. */
    private static final int READ_LIMIT = 256;

    private Standin() {}

    /**
     * Returns the standin path of a large file.
     *
     * @param largePath path of the large file
     * @return {@code .hglf/} followed by the path
     */
    public static byte[] standinPath(byte[] largePath) {
        byte[] out = Arrays.copyOf(DIR, DIR.length + largePath.length);
        System.arraycopy(largePath, 0, out, DIR.length, largePath.length);
        return out;
    }

    /**
     * Tells whether a path lies below {@code .hglf/} (the folder itself does not count).
     *
     * @param path repository path
     * @return {@code true} for a standin path
     */
    public static boolean isStandinPath(byte[] path) {
        if (path.length <= DIR.length) {
            return false;
        }
        for (int i = 0; i < DIR.length; i++) {
            if (path[i] != DIR[i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns the large file path that a standin path stands for.
     *
     * @param standinPath a path for which {@link #isStandinPath} is true
     * @return the path without the {@code .hglf/} prefix
     */
    public static byte[] largePath(byte[] standinPath) {
        return Arrays.copyOfRange(standinPath, DIR.length, standinPath.length);
    }

    /**
     * Reads the hash from standin content.
     *
     * @param content standin bytes
     * @return the 40-digit hash, or {@code null} if the content is malformed or longer than the read limit
     */
    public static @Nullable String hashOf(byte[] content) {
        if (content.length > READ_LIMIT) {
            return null;
        }
        int from = 0;
        int to = content.length;
        while (from < to && isSpace(content[from])) {
            from++;
        }
        while (to > from && isSpace(content[to - 1])) {
            to--;
        }
        if (to - from != 40) {
            return null;
        }
        for (int i = from; i < to; i++) {
            byte c = content[i];
            if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f')) {
                return null;
            }
        }
        return new String(content, from, 40, StandardCharsets.US_ASCII);
    }

    /**
     * Reads the hash from a filelog revision.
     *
     * @param standinLog filelog of the standin file
     * @param rev revision number
     * @return the hash, or {@code null} if the standin is malformed; only the first bytes are read and a longer standin counts
     *     as malformed
     * @throws IOException if the revision cannot be read
     */
    public static @Nullable String readHash(Filelog standinLog, int rev) throws IOException {
        Head head = new Head();
        try {
            standinLog.content(rev, head);
        } catch (Head.TooLong e) {
            return null;
        }
        return hashOf(Arrays.copyOf(head.buf, head.len));
    }

    /**
     * Reads the hash of a standin that is stored as an LFS revision. The standin content is read from the object, not from the
     * pointer text.
     *
     * @param objects LFS object folder
     * @param oid object id taken from the pointer
     * @param size object size taken from the pointer
     * @return the hash, or {@code null} if the object is too large to be a standin or its content is wrong
     * @throws java.nio.file.NoSuchFileException if the object is not in this repository
     * @throws IOException if reading fails
     */
    public static @Nullable String readStoredHash(LfsObjectDir objects, String oid, long size) throws IOException {
        if (size > READ_LIMIT) {
            return null;
        }
        try (java.io.InputStream in = LfsContent.open(objects, oid, size)) {
            return hashOf(in.readAllBytes());
        } catch (ObjectStoreException e) {
            return null;
        }
    }

    private static boolean isSpace(byte c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == 0x0b || c == 0x0c;
    }

    /** Bounded sink that collects the first {@link #READ_LIMIT} bytes and fails with {@code TooLong} on more. */
    private static final class Head extends OutputStream {
        static final class TooLong extends IOException {
            private static final long serialVersionUID = 1L;

            TooLong() {
                super("standin is too long");
            }
        }

        final byte[] buf = new byte[READ_LIMIT];
        int len;

        @Override
        public void write(int b) throws IOException {
            if (len >= READ_LIMIT) {
                throw new TooLong();
            }
            buf[len++] = (byte) b;
        }

        @Override
        public void write(byte[] b, int off, int n) throws IOException {
            if (len + n > READ_LIMIT) {
                throw new TooLong();
            }
            System.arraycopy(b, off, buf, len, n);
            len += n;
        }
    }
}
