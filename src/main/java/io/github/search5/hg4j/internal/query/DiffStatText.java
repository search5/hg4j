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

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Formats the {@code hg diff --stat} text: one line {@code " name |  count +++---"} per file and a final line
 * {@code " N files changed, X insertions(+), Y deletions(-)"}.
 *
 * <p>The total width is {@value #WIDTH} columns. The name column is measured in display cells (East Asian Wide and Fullwidth
 * characters take two cells). Binary files show {@code Bin} in the count column. The bar is scaled down proportionally so the
 * largest count fits the bar column (a non-zero count always gets at least one cell). The bar column is the width minus the
 * name column, the count column and 6 cells of decoration, and is never narrower than 10 cells.
 */
public final class DiffStatText {
    private DiffStatText() {}

    /**
     * Statistics of one file.
     *
     * @param name repository path bytes (for a copy or rename, the bytes of {@code "source => new path"})
     * @param added number of added lines
     * @param removed number of removed lines
     * @param binary {@code true} if the file is binary, in which case the counts are not shown
     */
    public record Entry(byte[] name, long added, long removed, boolean binary) {}

    /** Code point ranges of East Asian Wide and Fullwidth characters as (start, end) pairs, sorted; generated from Unicode 16.0 data. */
    private static final int[] WIDE = {
            0x1100, 0x115F, 0x231A, 0x231B, 0x2329, 0x232A, 0x23E9, 0x23EC, 0x23F0, 0x23F0, 0x23F3, 0x23F3,
            0x25FD, 0x25FE, 0x2614, 0x2615, 0x2630, 0x2637, 0x2648, 0x2653, 0x267F, 0x267F, 0x268A, 0x268F,
            0x2693, 0x2693, 0x26A1, 0x26A1, 0x26AA, 0x26AB, 0x26BD, 0x26BE, 0x26C4, 0x26C5, 0x26CE, 0x26CE,
            0x26D4, 0x26D4, 0x26EA, 0x26EA, 0x26F2, 0x26F3, 0x26F5, 0x26F5, 0x26FA, 0x26FA, 0x26FD, 0x26FD,
            0x2705, 0x2705, 0x270A, 0x270B, 0x2728, 0x2728, 0x274C, 0x274C, 0x274E, 0x274E, 0x2753, 0x2755,
            0x2757, 0x2757, 0x2795, 0x2797, 0x27B0, 0x27B0, 0x27BF, 0x27BF, 0x2B1B, 0x2B1C, 0x2B50, 0x2B50,
            0x2B55, 0x2B55, 0x2E80, 0x2E99, 0x2E9B, 0x2EF3, 0x2F00, 0x2FD5, 0x2FF0, 0x303E, 0x3041, 0x3096,
            0x3099, 0x30FF, 0x3105, 0x312F, 0x3131, 0x318E, 0x3190, 0x31E5, 0x31EF, 0x321E, 0x3220, 0x3247,
            0x3250, 0xA48C, 0xA490, 0xA4C6, 0xA960, 0xA97C, 0xAC00, 0xD7A3, 0xF900, 0xFAFF, 0xFE10, 0xFE19,
            0xFE30, 0xFE52, 0xFE54, 0xFE66, 0xFE68, 0xFE6B, 0xFF01, 0xFF60, 0xFFE0, 0xFFE6, 0x16FE0, 0x16FE4,
            0x16FF0, 0x16FF1, 0x17000, 0x187F7, 0x18800, 0x18CD5, 0x18CFF, 0x18D08, 0x1AFF0, 0x1AFF3, 0x1AFF5, 0x1AFFB,
            0x1AFFD, 0x1AFFE, 0x1B000, 0x1B122, 0x1B132, 0x1B132, 0x1B150, 0x1B152, 0x1B155, 0x1B155, 0x1B164, 0x1B167,
            0x1B170, 0x1B2FB, 0x1D300, 0x1D356, 0x1D360, 0x1D376, 0x1F004, 0x1F004, 0x1F0CF, 0x1F0CF, 0x1F18E, 0x1F18E,
            0x1F191, 0x1F19A, 0x1F200, 0x1F202, 0x1F210, 0x1F23B, 0x1F240, 0x1F248, 0x1F250, 0x1F251, 0x1F260, 0x1F265,
            0x1F300, 0x1F320, 0x1F32D, 0x1F335, 0x1F337, 0x1F37C, 0x1F37E, 0x1F393, 0x1F3A0, 0x1F3CA, 0x1F3CF, 0x1F3D3,
            0x1F3E0, 0x1F3F0, 0x1F3F4, 0x1F3F4, 0x1F3F8, 0x1F43E, 0x1F440, 0x1F440, 0x1F442, 0x1F4FC, 0x1F4FF, 0x1F53D,
            0x1F54B, 0x1F54E, 0x1F550, 0x1F567, 0x1F57A, 0x1F57A, 0x1F595, 0x1F596, 0x1F5A4, 0x1F5A4, 0x1F5FB, 0x1F64F,
            0x1F680, 0x1F6C5, 0x1F6CC, 0x1F6CC, 0x1F6D0, 0x1F6D2, 0x1F6D5, 0x1F6D7, 0x1F6DC, 0x1F6DF, 0x1F6EB, 0x1F6EC,
            0x1F6F4, 0x1F6FC, 0x1F7E0, 0x1F7EB, 0x1F7F0, 0x1F7F0, 0x1F90C, 0x1F93A, 0x1F93C, 0x1F945, 0x1F947, 0x1F9FF,
            0x1FA70, 0x1FA7C, 0x1FA80, 0x1FA89, 0x1FA8F, 0x1FAC6, 0x1FACE, 0x1FADC, 0x1FADF, 0x1FAE9, 0x1FAF0, 0x1FAF8,
            0x20000, 0x2FFFD, 0x30000, 0x3FFFD
    };

    /** Total line width in display cells. */
    public static final int WIDTH = 80;

    /** Display width of the text: two cells per wide character, one for the rest. */
    static int columns(String s) {
        int w = 0;
        for (int i = 0; i < s.length();) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            w += wide(cp) ? 2 : 1;
        }
        return w;
    }

    private static boolean wide(int cp) {
        if (cp < 0x1100) {
            return false;
        }
        int lo = 0;
        int hi = WIDE.length / 2 - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (cp < WIDE[2 * mid]) {
                hi = mid - 1;
            } else if (cp > WIDE[2 * mid + 1]) {
                lo = mid + 1;
            } else {
                return true;
            }
        }
        return false;
    }

    /** Cells taken by a name: display width if it decodes as UTF-8, otherwise one cell per byte. */
    private static int nameCells(byte[] name) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(name)).toString();
            return columns(text);
        } catch (CharacterCodingException e) {
            return name.length;
        }
    }

    /** Column layout: name cells, number cells, largest added+removed sum, and cells available for the bar. */
    private record Layout(int nameCells, int numberCells, long largestSum, long barCells) {}

    /** Computes the column layout; the number column is at least 3 cells wide when any file is binary ({@code Bin}). */
    private static Layout layout(List<Entry> entries) {
        int nameCells = 0;
        long largestSum = 0;
        boolean anyBinary = false;
        for (Entry e : entries) {
            nameCells = Math.max(nameCells, nameCells(e.name()));
            largestSum = Math.max(largestSum, e.added() + e.removed());
            anyBinary |= e.binary();
        }
        int numberCells = Long.toString(largestSum).length();
        if (anyBinary) {
            numberCells = Math.max(numberCells, 3);
        }
        long bar = Math.max(10, WIDTH - nameCells - numberCells - 6);
        return new Layout(nameCells, numberCells, largestSum, bar);
    }

    /** Bar length: unchanged if the largest sum fits; otherwise scaled down per side (rounded down), at least 1 for a non-zero side. */
    private static long barLength(long lines, Layout layout) {
        if (layout.largestSum() <= layout.barCells()) {
            return lines;
        }
        long cells = lines * layout.barCells() / layout.largestSum();
        return lines > 0 && cells == 0 ? 1 : cells;
    }

    /**
     * Renders the statistics text.
     *
     * @param entries per-file statistics in output order
     * @param fallback unused; kept so the signature stays stable
     * @return the text, or an empty array if there are no entries (Mercurial prints nothing)
     * @implNote A name's cell count is its display width when the name is valid UTF-8, otherwise its byte count.
     */
    public static byte[] format(List<Entry> entries, Charset fallback) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (entries.isEmpty()) {
            return out.toByteArray();
        }
        Layout layout = layout(entries);
        long totalAdded = 0;
        long totalRemoved = 0;
        for (Entry e : entries) {
            totalAdded += e.added();
            totalRemoved += e.removed();
            out.write(' ');
            out.writeBytes(e.name());
            out.writeBytes(" ".repeat(layout.nameCells() - nameCells(e.name())).getBytes(StandardCharsets.US_ASCII));
            String number = e.binary() ? "Bin" : Long.toString(e.added() + e.removed());
            String bar = e.binary() ? ""
                    : "+".repeat((int) barLength(e.added(), layout)) + "-".repeat((int) barLength(e.removed(), layout));
            String tail = " |  " + " ".repeat(layout.numberCells() - number.length()) + number + " " + bar + "\n";
            out.writeBytes(tail.getBytes(StandardCharsets.US_ASCII));
        }
        String last = " " + entries.size() + " files changed, " + totalAdded + " insertions(+), "
                + totalRemoved + " deletions(-)\n";
        out.writeBytes(last.getBytes(StandardCharsets.US_ASCII));
        return out.toByteArray();
    }
}
