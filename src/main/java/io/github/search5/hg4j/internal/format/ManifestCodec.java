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
package io.github.search5.hg4j.internal.format;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Parses, validates and serializes flat manifest text: a sequence of {@code <path>\0<40-character node><flag>\n} lines.
 *
 * <p>Paths are raw bytes in strictly ascending unsigned byte order. The flag is empty, {@code x} (executable) or
 * {@code l} (symlink). Stateless and thread safe.
 */
public final class ManifestCodec {
    private ManifestCodec() {}

    /**
     * Validates the shape of manifest text: every line is {@code <path>\0<40 hexadecimal>[x|l]\n} and paths are strictly
     * ascending in unsigned byte order. Empty text is valid.
     *
     * @param text the manifest text
     * @throws RepoFormatException with {@link HgErrorKind#CORRUPT} for a missing final newline, a missing NUL, a wrong node
     *     length or non-hexadecimal node, a flag other than {@code x} or {@code l}, or lines out of order or duplicated
     */
    public static void check(byte[] text) throws RepoFormatException {
        int p = 0;
        int prev = -1;
        int prevEnd = -1;
        while (p < text.length) {
            int nul = -1;
            int nl = p;
            while (nl < text.length && text[nl] != '\n') {
                if (nul < 0 && text[nl] == 0) {
                    nul = nl;
                }
                nl++;
            }
            if (nl == text.length || nul < 0) {
                throw malformed();
            }
            int rest = nl - nul - 1;
            if (rest != 40 && !(rest == 41 && (text[nl - 1] == 'x' || text[nl - 1] == 'l'))) {
                throw malformed();
            }
            for (int i = nul + 1; i < nul + 41; i++) {
                if (Character.digit((char) (text[i] & 0xff), 16) < 0) {
                    throw malformed();
                }
            }
            if (prev >= 0 && Arrays.compareUnsigned(text, prev, prevEnd, text, p, nul) >= 0) {
                throw new RepoFormatException(HgErrorKind.CORRUPT, "manifest lines are not in order");
            }
            prev = p;
            prevEnd = nul;
            p = nl + 1;
        }
    }

    static boolean isHex(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.digit(s.charAt(i), 16) < 0) {
                return false;
            }
        }
        return true;
    }

    private static RepoFormatException malformed() {
        return new RepoFormatException(HgErrorKind.CORRUPT, "manifest line is malformed");
    }

    /** Receives the lines of a manifest without creating an object per line; see {@link #forEachLine}. */
    @FunctionalInterface
    public interface LineVisitor {
        /**
         * Handles one line. The path is {@code [pathStart, pathEnd)}, the hexadecimal node is the 40 bytes from
         * {@code nodeStart}, and the flag is {@code [nodeStart + 40, flagEnd)}.
         *
         * @param text the whole manifest text
         * @param pathStart the first index of the path
         * @param pathEnd the index after the path (the NUL byte)
         * @param nodeStart the first index of the node
         * @param flagEnd the index after the flag (the newline)
         * @throws IOException to stop the iteration with a failure
         */
        void line(byte[] text, int pathStart, int pathEnd, int nodeStart, int flagEnd) throws IOException;
    }

    /**
     * Validates the text with {@link #check} and then visits every line.
     *
     * @param text the manifest text
     * @param visitor receives the offsets of each line in {@code text}
     * @throws IOException when the text is malformed (as {@link RepoFormatException}) or the visitor fails
     * @implNote No object is created per line, so the visitor builds only what it needs and a large manifest is never
     *     collected into a list of entries. The text is scanned twice: once to validate, once to visit.
     */
    public static void forEachLine(byte[] text, LineVisitor visitor) throws IOException {
        check(text);
        int p = 0;
        while (p < text.length) {
            int nl = p;
            while (nl < text.length && text[nl] != '\n') {
                nl++;
            }
            int nul = p;
            while (text[nul] != 0) {
                nul++;
            }
            visitor.line(text, p, nul, nul + 1, nl);
            p = nl + 1;
        }
    }

    /**
     * Parses manifest text into entries, copying path bytes.
     *
     * @param text the manifest text
     * @return the entries in text order
     * @throws IOException when the text is malformed (as {@link RepoFormatException})
     */
    public static List<ManifestEntry> parse(byte[] text) throws IOException {
        List<ManifestEntry> out = new ArrayList<>();
        forEachLine(text, (t, ps, pe, ns, fe) -> out.add(new ManifestEntry(Arrays.copyOfRange(t, ps, pe),
                new String(t, ns, 40, StandardCharsets.ISO_8859_1), new String(t, ns + 40, fe - ns - 40, StandardCharsets.ISO_8859_1))));
        return out;
    }

    /**
     * Builds manifest text from entries, sorted by path in unsigned byte order.
     *
     * @param entries the entries in any order
     * @return the manifest text
     * @apiNote Neither flags nor node length are validated, and duplicate paths are written as given.
     */
    public static byte[] serialize(List<ManifestEntry> entries) {
        List<ManifestEntry> sorted = new ArrayList<>(entries);
        sorted.sort(Comparator.comparing(ManifestEntry::path, Arrays::compareUnsigned));
        ByteArrayOutputStream out = new ByteArrayOutputStream(sorted.size() * 64);
        for (ManifestEntry e : sorted) {
            out.writeBytes(e.path());
            out.write(0);
            out.writeBytes(e.node().getBytes(StandardCharsets.ISO_8859_1));
            out.writeBytes(e.flag().getBytes(StandardCharsets.ISO_8859_1));
            out.write('\n');
        }
        return out.toByteArray();
    }

    /** Receives the lines produced for {@link #serializeOrdered}. */
    public interface LineSink {
        /**
         * Appends one line. Paths must arrive in strictly ascending byte order.
         *
         * @param path the path, one character per byte (ISO-8859-1)
         * @param node the node as 40 hexadecimal characters
         * @param flag the flag: empty, {@code x} or {@code l}
         * @throws IllegalStateException when the path is not greater than the previous one
         */
        void line(String path, String node, String flag);
    }

    /**
     * Builds manifest text from entries that already arrive in path order; the result equals that of
     * {@link #serialize}.
     *
     * @param expected the expected number of lines, used to size the buffer
     * @param fill called once with the sink; it must feed every line in strictly ascending path order
     * @return the manifest text
     * @throws IllegalStateException when a line is not in strictly ascending order
     * @implNote No list of entries is created and nothing is sorted, which avoids an extra object per file in manifests
     *     with a hundred thousand files or more. Ordering is checked with {@code String} comparison, which equals unsigned
     *     byte order because every character is below 256.
     */
    public static byte[] serializeOrdered(int expected, java.util.function.Consumer<LineSink> fill) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, expected * 64));
        String[] prev = {null};
        fill.accept((path, node, flag) -> {
            if (prev[0] != null && prev[0].compareTo(path) >= 0) {
                throw new IllegalStateException("manifest lines are not in order");
            }
            prev[0] = path;
            out.writeBytes(path.getBytes(StandardCharsets.ISO_8859_1));
            out.write(0);
            out.writeBytes(node.getBytes(StandardCharsets.ISO_8859_1));
            out.writeBytes(flag.getBytes(StandardCharsets.ISO_8859_1));
            out.write('\n');
        });
        return out.toByteArray();
    }
}
