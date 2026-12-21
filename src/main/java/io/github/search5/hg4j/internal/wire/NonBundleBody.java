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

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Builds the text written to the SSH error channel when the beginning of a push body is not a bundle.
 *
 * <p>The texts follow what Mercurial 7.2 (and its Rust extension, 7.2.4) print for {@code serve --stdio} given the same body:
 * a body shorter than 4 bytes reports how many bytes were missing; one that does not start with {@code HG} gives
 * {@code stream: not a Mercurial bundle}; an unknown version gives {@code stream: unknown bundle version <two characters>};
 * an unknown compression of version {@code 10} gives {@code unknown stream compression type: <two characters>}; a version
 * {@code 10} header that is too short reports the missing bytes. A body of at least 4 bytes whose first byte is zero is a
 * headerless changegroup (the old way of pushing over SSH) and is treated as a bundle.
 *
 * @implNote Only the first 6 bytes are remembered. Bytes taken from the client are shown only after being reduced to printable
 *     ASCII, so the text never echoes raw client bytes.
 */
final class NonBundleBody {
    private NonBundleBody() {}

    /** An input stream that passes every byte through and remembers only the first 6 bytes. */
    static final class Peek extends InputStream {
        private final InputStream in;
        private final byte[] head = new byte[6];
        private int got;

        Peek(InputStream in) {
            this.in = in;
        }

        @Override
        public int read() throws IOException {
            int b = in.read();
            if (b >= 0 && got < head.length) {
                head[got++] = (byte) b;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            for (int i = 0; i < n && got < head.length; i++) {
                head[got++] = b[off + i];
            }
            return n;
        }

        @Override
        public void close() throws IOException {
            in.close();
        }

        /** Returns a line starting with {@code abort: } when the body is not a bundle that can be processed, or {@code null} when it is acceptable. Call after the body was read far enough. */
        String diagnose() {
            return NonBundleBody.diagnose(head, got);
        }
    }

    /**
     * Judges the first bytes of a body.
     *
     * @param head the first bytes (at most 6)
     * @param got how many of them are valid
     * @return the {@code abort: ...} line, or {@code null} for an acceptable bundle (bundle2 {@code HG20}, version 10 with
     *     compression {@code UN}, {@code GZ} or {@code BZ}, or a headerless changegroup)
     */
    static String diagnose(byte[] head, int got) {
        if (got >= 4 && head[0] == 0) {
            return null;
        }
        if (got < 4) {
            return abort("stream ended unexpectedly (got " + got + " bytes, expected 4)");
        }
        if (head[0] != 'H' || head[1] != 'G') {
            return abort("stream: not a Mercurial bundle");
        }
        String version = ascii(head, 2, 4);
        if (version.equals("20")) {
            return null;
        }
        if (!version.equals("10")) {
            return abort("stream: unknown bundle version " + version);
        }
        if (got < 6) {
            return abort("stream ended unexpectedly (got " + (got - 4) + " bytes, expected 2)");
        }
        String compression = ascii(head, 4, 6);
        return switch (compression) {
            case "UN", "GZ", "BZ" -> null;
            default -> abort("unknown stream compression type: " + compression);
        };
    }

    private static String abort(String text) {
        return "abort: " + text + "\n";
    }

    /** Keeps printable ASCII and replaces everything else with {@code ?}, so client bytes are never echoed back raw. */
    private static String ascii(byte[] b, int from, int to) {
        StringBuilder s = new StringBuilder();
        for (int i = from; i < to; i++) {
            s.append(b[i] >= 0x20 && b[i] < 0x7f ? (char) b[i] : '?');
        }
        return s.toString();
    }

    /** Returns the text as UTF-8 bytes. */
    static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
