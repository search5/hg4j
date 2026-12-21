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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.revlog.Revlog;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.HexFormat;

/**
 * Reads {@code <store>/phaseroots} and computes the effective phase of every revision.
 *
 * <p>A line is {@code <number> <node>} where the number is one of 0, 1, 2, 32 or 96. The effective phase of a revision is the
 * largest of its own line's number, its parents' effective phases and 0.
 */
public final class PhaseRoots {
    private PhaseRoots() {}

    /**
     * Computes the effective phase numbers.
     *
     * @param changelog changelog revlog
     * @param file the {@code phaseroots} file; a missing file means all 0
     * @return phase number (0, 1, 2, 32 or 96) per revision, in revision order
     * @throws IOException on read failure
     * @throws RepoFormatException with {@code CORRUPT} for a malformed line, a malformed or null node, or an unknown phase number
     * @implNote Nodes that are not in the changelog are ignored. When a node occurs on several lines, the largest number wins.
     */
    public static byte[] effective(Revlog changelog, Path file) throws IOException {
        int n = changelog.count();
        byte[] roots = new byte[n];
        byte[] text;
        try {
            text = Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            text = new byte[0];
        }
        int pos = 0;
        while (pos < text.length) {
            int end = pos;
            while (end < text.length && text[end] != '\n') {
                end++;
            }
            parseLine(text, pos, end, changelog, roots);
            pos = end + 1;
        }
        byte[] phase = new byte[n];
        for (int r = 0; r < n; r++) {
            int v = roots[r];
            int p1 = changelog.p1(r);
            int p2 = changelog.p2(r);
            if (p1 >= 0 && phase[p1] > v) {
                v = phase[p1];
            }
            if (p2 >= 0 && phase[p2] > v) {
                v = phase[p2];
            }
            phase[r] = (byte) v;
        }
        return phase;
    }

    /**
     * Returns the nodes of the file's lines with number {@code 1} that exist in the changelog and whose effective phase is
     * draft.
     *
     * @param changelog changelog revlog
     * @param file the {@code phaseroots} file; a missing file gives an empty list
     * @param effective effective phases from {@link #effective}
     * @return distinct nodes sorted by unsigned bytes
     * @throws IOException on read failure
     * @implNote Used so that {@code listkeys phases} reports redundant draft lines (a draft parent, or the same line twice)
     *     as they are, like Mercurial. Lines that do not parse are skipped here, unlike in {@link #effective}.
     */
    public static java.util.List<byte[]> draftNodes(Revlog changelog, Path file, byte[] effective) throws IOException {
        byte[] text;
        try {
            text = Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            return java.util.List.of();
        }
        java.util.TreeMap<byte[], byte[]> out = new java.util.TreeMap<>(java.util.Arrays::compareUnsigned);
        int pos = 0;
        while (pos < text.length) {
            int end = pos;
            while (end < text.length && text[end] != '\n') {
                end++;
            }
            String[] words = new String(text, pos, end - pos, StandardCharsets.ISO_8859_1).trim().split("[ \t]+");
            pos = end + 1;
            if (words.length == 2 && words[0].equals("1") && words[1].length() == 40 && isHex(words[1])) {
                byte[] node = HexFormat.of().parseHex(words[1]);
                int rev = changelog.find(node);
                if (rev >= 0 && effective[rev] == 1) {
                    out.put(node, node);
                }
            }
            if (pos > text.length) {
                break;
            }
        }
        return new java.util.ArrayList<>(out.values());
    }

    private static void parseLine(byte[] text, int start, int end, Revlog changelog, byte[] roots) throws IOException {
        int e = end;
        if (e > start && text[e - 1] == '\r') {
            e--;
        }
        String line = new String(text, start, e - start, StandardCharsets.ISO_8859_1);
        String[] words = line.trim().isEmpty() ? new String[0] : line.trim().split("[ \t]+");
        if (words.length != 2) {
            throw bad("malformed line in phaseroots");
        }
        // Observed Mercurial 7.2: the number is read like Python int(), so a leading "+" and leading zeros ("02", "001") are
        // accepted. A value outside 0, 1, 2, 32, 96 is an error (Mercurial dies with an exception).
        int number = phaseNumber(words[0]);
        String hex = words[1];
        if (hex.length() != 40 || !HexFormat.isHexDigit(hex.charAt(0)) || !isHex(hex)) {
            throw bad("malformed node in phaseroots");
        }
        byte[] node = HexFormat.of().parseHex(hex);
        boolean zero = true;
        for (byte b : node) {
            zero &= b == 0;
        }
        if (zero) {
            throw bad("null node in phaseroots");
        }
        int rev = changelog.find(node);
        if (rev >= 0 && roots[rev] < number) {
            roots[rev] = (byte) number;
        }
    }

    private static int phaseNumber(String word) throws RepoFormatException {
        String digits = word.startsWith("+") ? word.substring(1) : word;
        if (digits.isEmpty() || digits.length() > 9) {
            throw bad("unknown phase number in phaseroots");
        }
        int v = 0;
        for (int i = 0; i < digits.length(); i++) {
            char c = digits.charAt(i);
            if (c < '0' || c > '9') {
                throw bad("unknown phase number in phaseroots");
            }
            v = v * 10 + (c - '0');
        }
        if (v != 0 && v != 1 && v != 2 && v != 32 && v != 96) {
            throw bad("unknown phase number in phaseroots");
        }
        return v;
    }

    private static boolean isHex(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (!HexFormat.isHexDigit(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static RepoFormatException bad(String message) {
        return new RepoFormatException(HgErrorKind.CORRUPT, message);
    }
}
