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

import io.github.search5.hg4j.internal.common.TextDecoding;
import io.github.search5.hg4j.internal.common.Whitespace;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.spi.HgEvent;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * Reads the bookmarks file. Writing is not done here.
 *
 * @implNote Each line is {@code <40 hex digits> <name>}. Names are decoded to UTF-8 (using the {@code ui.fallbackencoding}
 *     charset for bytes that are not valid UTF-8), so a name stored in a legacy encoding and its UTF-8 form are the same
 *     bookmark; the later line of the file wins (observed Mercurial 7.2). Malformed lines produce a warning and are skipped.
 */
public final class Bookmarks {
    private Bookmarks() {}

    /** Charset named by {@code ui.fallbackencoding}; ISO-8859-1 if it is unset or unknown. */
    public static Charset fallbackOf(OpenRepo repo) {
        return TextDecoding.fallbackCharset(repo.config().get("ui", "fallbackencoding"), w -> { });
    }

    /**
     * One bookmark.
     *
     * @param name name bytes (UTF-8)
     * @param node 20-byte node; all zeros is the null node
     */
    public record Entry(byte[] name, byte[] node) {}

    /**
     * Result of loading.
     *
     * @param entries bookmarks sorted by unsigned name bytes
     * @param normalized {@code true} if rewriting the file would change it (a name was re-encoded to UTF-8, or an earlier line
     *     with the same name was shadowed)
     */
    public record Loaded(List<Entry> entries, boolean normalized) {}

    /**
     * Reads the bookmarks sorted by unsigned name bytes, decoding legacy names as ISO-8859-1.
     *
     * <p>A node that is not in the changelog is silently dropped; the null node is kept. If a name occurs twice, the later
     * line wins.
     *
     * @param file bookmarks file; a missing file gives an empty list
     * @param changelog changelog used to check nodes
     * @return the bookmarks
     * @throws IOException on read failure
     */
    public static List<Entry> read(Path file, Revlog changelog) throws IOException {
        return load(file, changelog, StandardCharsets.ISO_8859_1).entries();
    }

    /** Like {@link #read(Path, Revlog)} but decodes legacy names with the given charset. */
    public static List<Entry> read(Path file, Revlog changelog, Charset fallback) throws IOException {
        return load(file, changelog, fallback).entries();
    }

    /** Returns a consumer that reports malformed-line warnings to the repository's event listener ({@code source=bookmarks}). */
    public static Consumer<String> warningsOf(OpenRepo repo) {
        return message -> repo.notifyEvent(HgEvent.Kind.WARNING, null, message, Map.of("source", "bookmarks"));
    }

    /**
     * Loads the bookmarks, decoding names to UTF-8 bytes with the fallback charset.
     *
     * @param file bookmarks file; a missing file gives an empty result
     * @param changelog changelog used to check nodes
     * @param fallback charset for names that are not valid UTF-8
     * @return the bookmarks and whether rewriting would change the file
     * @throws IOException on read failure
     * @implNote Observed Mercurial 7.2: if both {@code n\xe9w} and {@code n\xc3\xa9w} are in one file, the later line wins
     *     regardless of the byte form, and writing merges them into one line.
     */
    public static Loaded load(Path file, Revlog changelog, Charset fallback) throws IOException {
        return load(file, changelog, fallback, w -> { });
    }

    /** Like {@link #load(Path, Revlog, Charset)} but passes malformed-line warnings to {@code warnings}. */
    public static Loaded load(Path file, Revlog changelog, Charset fallback, Consumer<String> warnings) throws IOException {
        return parse(readText(file), changelog, fallback, shownName(file), warnings);
    }

    /** File name used in warnings: {@code .hg/store/bookmarks} for a repository that keeps it in the store (observed Mercurial 7.2), otherwise {@code .hg/bookmarks}. */
    public static String shownName(Path file) {
        Path dir = file.getParent();
        Path name = dir == null ? null : dir.getFileName();
        return name != null && name.toString().equals("store") ? ".hg/store/bookmarks" : ".hg/bookmarks";
    }

    /**
     * Returns the bytes of the bookmarks file, or an empty array if it is missing.
     *
     * @implNote Exists so callers can keep the read order: the bookmarks file must be read <b>before</b> the changelog. Reading
     *     it afterwards could show a just-moved bookmark as pointing to an unknown node, so it would briefly disappear.
     */
    public static byte[] readText(Path file) throws IOException {
        try {
            return Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            return new byte[0];
        }
    }

    /** Parses bytes read earlier with {@link #readText}, using the same rules as {@link #load}. */
    public static Loaded parse(byte[] text, Revlog changelog, Charset fallback) {
        return parse(text, changelog, fallback, ".hg/bookmarks", w -> { });
    }

    /** Like {@link #parse(byte[], Revlog, Charset)} but with the file name shown in warnings and a warning sink. */
    public static Loaded parse(byte[] text, Revlog changelog, Charset fallback, String shownName, Consumer<String> warnings) {
        if (text.length == 0) {
            return new Loaded(List.of(), false);
        }
        boolean normalized = false;
        TreeMap<byte[], byte[]> byName = new TreeMap<>(Arrays::compareUnsigned);
        int pos = 0;
        while (pos < text.length) {
            int end = pos;
            while (end < text.length && text[end] != '\n') {
                end++;
            }
            byte[] line = Whitespace.trim(Arrays.copyOfRange(text, pos, end));
            pos = end + 1;
            int sp = indexOfSpace(line);
            if (line.length == 0) {
                continue;
            }
            byte[] node = sp == 40 ? decode(line, 40) : null;
            if (node == null) {
                warnings.accept("malformed line in " + shownName + ": " + quoted(line)); // warn and skip
                continue;
            }
            byte[] name = Arrays.copyOfRange(line, sp + 1, line.length); // the line is already trimmed; spaces after the node stay in the name, as in observed Mercurial 7.2
            byte[] canon = TextDecoding.decode(name, fallback).getBytes(StandardCharsets.UTF_8);
            normalized |= !Arrays.equals(canon, name);
            name = canon;
            if (!isZero(node) && changelog.find(node) < 0) {
                continue; // unknown nodes are dropped silently, so they do not shadow an earlier line of the same name
            }
            normalized |= byName.put(name, node) != null;
        }
        List<Entry> out = new ArrayList<>();
        for (var e : byName.entrySet()) {
            out.add(new Entry(e.getKey(), e.getValue()));
        }
        return new Loaded(out, normalized);
    }

    /**
     * Quotes a line for a warning, as observed in Mercurial 7.2: single quotes, or double quotes if the line has single quotes
     * but no double quotes. A backslash and the enclosing quote get a leading backslash, tab, newline and CR become two-character
     * escapes, and other non-printable-ASCII bytes become {@code \\xhh}.
     */
    private static String quoted(byte[] line) {
        boolean single = false;
        boolean dbl = false;
        for (byte b : line) {
            single |= b == '\'';
            dbl |= b == '"';
        }
        char q = single && !dbl ? '"' : '\'';
        StringBuilder out = new StringBuilder(line.length + 2).append(q);
        for (byte raw : line) {
            int c = raw & 0xff;
            if (c == '\\' || c == q) {
                out.append('\\').append((char) c);
            } else if (c == '\t') {
                out.append("\\t");
            } else if (c == '\n') {
                out.append("\\n");
            } else if (c == '\r') {
                out.append("\\r");
            } else if (c < 0x20 || c >= 0x7f) {
                out.append("\\x").append(HexFormat.of().toHexDigits((byte) c));
            } else {
                out.append((char) c);
            }
        }
        return out.append(q).toString();
    }

    private static int indexOfSpace(byte[] line) {
        for (int i = 0; i < line.length; i++) {
            if (line[i] == ' ') {
                return i;
            }
        }
        return -1;
    }

    private static byte[] decode(byte[] line, int len) {
        for (int i = 0; i < len; i++) {
            if (!HexFormat.isHexDigit((char) (line[i] & 0xff))) {
                return null;
            }
        }
        return HexFormat.of().parseHex(new String(line, 0, len, java.nio.charset.StandardCharsets.ISO_8859_1));
    }

    private static boolean isZero(byte[] node) {
        for (byte b : node) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }
}
