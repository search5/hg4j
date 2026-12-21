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
package io.github.search5.hg4j.internal.query;

import java.util.Arrays;

/**
 * Read-only view over flat manifest text.
 *
 * <p>Each line is {@code <path>\0<40 hex digits of the node><optional flag x or l>\n}, and lines are sorted by unsigned path
 * bytes. A line is identified by its start offset ({@code int}).
 *
 * @implNote No object is created per entry: the text is scanned in place or searched by binary search ({@link #lowerBound}),
 *     which re-aligns each probe to the start of its line. The text is not validated; methods assume well-formed lines.
 */
public final class ManifestText {
    private final byte[] text;

    /**
     * Wraps the manifest text without copying it.
     *
     * @param text manifest text; must not be modified afterwards
     */
    public ManifestText(byte[] text) {
        this.text = text;
    }

    /** Length of the text in bytes. */
    public int length() {
        return text.length;
    }

    /** Start of the next line, or {@code length()} at the end. */
    public int next(int line) {
        int p = line;
        while (p < text.length && text[p] != '\n') {
            p++;
        }
        return Math.min(text.length, p + 1);
    }

    /** End of the path (the position of the NUL byte). */
    public int pathEnd(int line) {
        int p = line;
        while (p < text.length && text[p] != 0) {
            p++;
        }
        return p;
    }

    /** Path bytes of the line. */
    public byte[] path(int line) {
        return Arrays.copyOfRange(text, line, pathEnd(line));
    }

    /** Node as 40 hex characters. */
    public String nodeHex(int line) {
        int p = pathEnd(line) + 1;
        return new String(text, p, 40, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    /** Node as 20 bytes. */
    public byte[] nodeBytes(int line) {
        return java.util.HexFormat.of().parseHex(nodeHex(line));
    }

    /** Flag character ({@code x} or {@code l}), or 0 if there is none. */
    public char flag(int line) {
        int p = pathEnd(line) + 41;
        return p < text.length && text[p] != '\n' ? (char) text[p] : 0;
    }

    /** Compares the line's path with {@code path} by unsigned bytes. */
    public int compare(int line, byte[] path) {
        int end = pathEnd(line);
        return Arrays.compareUnsigned(text, line, end, path, 0, path.length);
    }

    /** Start of the line whose path equals {@code path}, or -1. */
    public int find(byte[] path) {
        int line = lowerBound(path);
        return line < text.length && compare(line, path) == 0 ? line : -1;
    }

    /** Start of the first line whose path is greater than or equal to {@code path}, or {@code length()} if none. */
    public int lowerBound(byte[] path) {
        int lo = 0;
        int hi = text.length;
        while (lo < hi) {
            int mid = lo + (hi - lo) / 2;
            int start = mid;
            while (start > 0 && text[start - 1] != '\n') {
                start--;
            }
            if (start < lo) {
                start = lo;
            }
            if (compare(start, path) < 0) {
                lo = next(start);
            } else {
                hi = start;
            }
        }
        return lo;
    }

    /** Tells whether the path of the line starts with {@code prefix}. */
    public boolean startsWith(int line, byte[] prefix) {
        return line + prefix.length <= text.length && Arrays.equals(text, line, line + prefix.length, prefix, 0, prefix.length)
                && pathEnd(line) >= line + prefix.length;
    }
}
