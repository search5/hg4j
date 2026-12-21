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
package io.github.search5.hg4j.internal.store;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.function.Predicate;

/**
 * Streaming reader for {@code store/fncache}, the list of store file names with one encoded-name entry per line.
 *
 * <p>The file is read line by line through a buffered stream, so memory use does not grow with the file size.
 * Only lines that start with {@code data/} or {@code meta/} are reported to callers.
 *
 * @implNote Entries are raw bytes, not decoded text. Every line (listed or not) is checked for path-escape hazards
 *     before it is handed on.
 */
public final class Fncache {
    private Fncache() {}

    /**
     * Calls {@code visitor} for each listed line of the {@code fncache} file, without the trailing {@code \n}.
     *
     * <p>Iteration stops as soon as the visitor returns {@code false}. A missing file, or a layout without
     * {@code fncache}, is treated as having no lines. Empty lines and lines outside {@code data/} and {@code meta/}
     * are skipped.
     *
     * @param layout the repository layout; its store layout decides whether an {@code fncache} exists
     * @param visitor receives each listed line as raw bytes; returns {@code false} to stop the iteration
     * @throws IOException on I/O failure while reading the file
     * @throws RepoFormatException with {@link HgErrorKind#CORRUPT} when a line could point outside the store: a leading
     *     {@code /}, a path component {@code .} or {@code ..}, a NUL byte, or an empty component in a {@code data/} or
     *     {@code meta/} line
     * @apiNote Not thread safe with a concurrent writer; the file is read without a lock.
     */
    public static void forEachLine(RepoLayout layout, Predicate<byte[]> visitor) throws IOException {
        if (!layout.storeLayout().hasFncache()) {
            return;
        }
        Path file = layout.storeDir().resolve("fncache");
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file), 1 << 16)) {
            ByteArrayOutputStream line = new ByteArrayOutputStream(128);
            int lineNo = 1;
            int c;
            do {
                c = in.read();
                if (c >= 0 && c != '\n') {
                    line.write(c);
                    continue;
                }
                byte[] l = line.toByteArray();
                if (dangerous(l)) {
                    throw invalid(lineNo);
                }
                if (listed(l) && !visitor.test(l)) {
                    return;
                }
                line.reset();
                lineNo++;
            } while (c >= 0);
        } catch (NoSuchFileException e) {
            // the file vanished between the layout check and the open: no lines
        }
    }

    private static RepoFormatException invalid(int lineNo) {
        return new RepoFormatException(HgErrorKind.CORRUPT, "invalid entry in fncache, line " + lineNo);
    }

    /** Tells whether the line starts with {@code data/} or {@code meta/}. */
    static boolean listed(byte[] l) {
        return startsWith(l, "data/") || startsWith(l, "meta/");
    }

    /**
     * Tells whether the line could resolve outside the store (see {@link #forEachLine}).
     *
     * @apiNote A {@code data/} or {@code meta/} line with an empty piece, such as {@code data/} alone, counts as dangerous. Mercurial
     *     accepts such lines; this stricter rule is intended.
     */
    static boolean dangerous(byte[] l) {
        if (l.length > 0 && l[0] == '/') {
            return true;
        }
        int start = 0;
        for (int i = 0; i <= l.length; i++) {
            if (i < l.length && l[i] == 0) {
                return true;
            }
            if (i == l.length || l[i] == '/') {
                int n = i - start;
                if (n == 1 && l[start] == '.' || n == 2 && l[start] == '.' && l[start + 1] == '.' || n == 0 && listed(l)) {
                    return true;
                }
                start = i + 1;
            }
        }
        return false;
    }

    private static boolean startsWith(byte[] l, String p) {
        if (l.length < p.length()) {
            return false;
        }
        for (int i = 0; i < p.length(); i++) {
            if (l[i] != p.charAt(i)) {
                return false;
            }
        }
        return true;
    }
}
