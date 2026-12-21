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
package io.github.search5.hg4j.internal.diff;

import io.github.search5.hg4j.query.DiffLine;
import io.github.search5.hg4j.query.Hunk;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Line-based unified diff of two texts. Line alignment is done by {@link Bdiff}. Whitespace options only affect the texts that
 * are compared; the lines that are printed keep their original bytes, and context lines are taken from the A side. Line content
 * is raw bytes and is never re-encoded.
 *
 * @implNote Stateless and thread-safe. Heap use is proportional to the input size plus the hunks produced; the capped
 *     {@code diff} overload stops building hunks once a size limit is exceeded, so oversized results are never held on the heap.
 *     Long runs poll {@link io.github.search5.hg4j.internal.common.StopPoint} for deadline and cancellation (a no-op outside a
 *     command that handles deadlines).
 */
public final class UnifiedDiff {
    private UnifiedDiff() {}

    /** Cancellation condition that forwards to the stop point; the stop point itself throws on deadline or cancellation. */
    private static final java.util.function.BooleanSupplier STOP = () -> {
        io.github.search5.hg4j.internal.common.StopPoint.poll();
        return false;
    };

    /**
     * Comparison options.
     *
     * @param context number of context lines around each change; negative is treated as 0
     * @param ignoreAllSpace ignore all white space (space, tab, CR) when comparing
     * @param ignoreSpaceChange treat runs of white space as one space and ignore it at the end of a line
     * @param ignoreBlankLines ignore changes that only add or remove blank lines
     * @param ignoreSpaceAtEol ignore white space (and form feed) at the end of a line
     */
    public record Options(int context, boolean ignoreAllSpace, boolean ignoreSpaceChange, boolean ignoreBlankLines,
            boolean ignoreSpaceAtEol) {
        /**
         * Creates options without any white space handling.
         *
         * @param context number of context lines
         * @return the options
         */
        public static Options plain(int context) {
            return new Options(context, false, false, false, false);
        }

        boolean normalizes() {
            return ignoreAllSpace || ignoreSpaceChange || ignoreSpaceAtEol;
        }
    }

    /**
     * Diff result.
     *
     * @param hunks the hunks in file order
     * @param added number of added lines
     * @param removed number of removed lines
     */
    public record Result(List<Hunk> hunks, int added, int removed) {}

    /**
     * Counts lines: those ending in {@code \n} plus a trailing fragment without a newline.
     *
     * @param t the text
     * @return the line count
     */
    public static int lineCount(byte[] t) {
        return Bdiff.lineStarts(t).length - 1;
    }

    /**
     * Lists the blocks of lines that match in both texts, for annotate. White space options apply only to the texts used for
     * alignment; the result is in line numbers. With {@code ignoreBlankLines}, an unmatched region that differs only in blank
     * lines is paired up non-blank line by non-blank line.
     *
     * @param a the old text
     * @param as line starts of {@code a}
     * @param b the new text
     * @param bs line starts of {@code b}
     * @param o comparison options
     * @param cancelled polled during alignment; may be {@code null}
     * @return blocks {@code {a1, a2, b1, b2}} (line numbers, end exclusive) in order, without empty blocks
     * @throws java.util.concurrent.CancellationException when {@code cancelled} returns {@code true}
     */
    public static List<int[]> matchedBlocks(byte[] a, int[] as, byte[] b, int[] bs, Options o,
            java.util.function.@org.jspecify.annotations.Nullable BooleanSupplier cancelled) {
        int na = as.length - 1;
        int nb = bs.length - 1;
        byte[] ka = a;
        byte[] kb = b;
        int[] kas = as;
        int[] kbs = bs;
        byte[] ba = a; // for blank-line detection: only -w and -b applied (before -Z)
        byte[] bb = b;
        int[] bas = as;
        int[] bbs = bs;
        if (o.normalizes()) {
            if (o.ignoreAllSpace() || o.ignoreSpaceChange()) {
                Options w = new Options(o.context(), o.ignoreAllSpace(), o.ignoreSpaceChange(), false, false);
                ba = normalize(a, as, w);
                bb = normalize(b, bs, w);
                bas = Bdiff.lineStarts(ba);
                bbs = Bdiff.lineStarts(bb);
            }
            Options z = new Options(o.context(), false, false, false, true);
            ka = o.ignoreSpaceAtEol() ? normalize(ba, bas, z) : ba;
            kb = o.ignoreSpaceAtEol() ? normalize(bb, bbs, z) : bb;
            kas = Bdiff.lineStarts(ka);
            kbs = Bdiff.lineStarts(kb);
        }
        List<int[]> out = new ArrayList<>();
        int pa = 0;
        int pb = 0;
        for (int[] bl : Bdiff.blocks(ka, kas, kb, kbs, cancelled)) {
            if ((bl[0] != pa || bl[2] != pb) && o.ignoreBlankLines() && na > 0 && nb > 0
                    && sameModuloBlanks(ka, kas, ba, bas, pa, bl[0], kb, kbs, bb, bbs, pb, bl[2])) {
                pairNonBlank(out, ba, bas, pa, bl[0], bb, bbs, pb, bl[2]);
            }
            if (bl[1] > bl[0]) {
                out.add(bl);
            }
            pa = bl[1];
            pb = bl[3];
        }
        return out;
    }

    /** For unmatched regions {@code [a1,a2)} and {@code [b1,b2)} that differ only in blank lines, adds blocks pairing non-blank lines in order. */
    private static void pairNonBlank(List<int[]> out, byte[] ba, int[] bas, int a1, int a2, byte[] bb, int[] bbs, int b1, int b2) {
        int j = b1;
        for (int i = a1; i < a2; i++) {
            if (blank(ba, bas, i)) {
                continue;
            }
            while (j < b2 && blank(bb, bbs, j)) {
                j++;
            }
            out.add(new int[] {i, i + 1, j, j + 1});
            j++;
        }
    }

    private static boolean blank(byte[] t, int[] st, int i) {
        return st[i + 1] - st[i] == 1 && t[st[i]] == '\n';
    }

    /**
     * Signals that hunk construction stopped because the result grew past a size cap, so at most the cap is held on the heap.
     * Created without a stack trace.
     */
    public static final class ResultCapExceeded extends RuntimeException {
        private static final long serialVersionUID = 1L;
        /** Whether the byte cap (rather than the line cap) was exceeded. */
        private final boolean bytes;

        ResultCapExceeded(boolean bytes) {
            super(bytes ? "result bytes cap" : "result lines cap", null, false, false);
            this.bytes = bytes;
        }

        /**
         * Tells which cap was exceeded.
         *
         * @return {@code true} for the byte cap, {@code false} for the line cap
         */
        public boolean bytes() {
            return bytes;
        }
    }

    /** Caps on the total bytes and the number of hunk lines ({@code Long.MAX_VALUE} for none). The byte cap is checked first. */
    private static final class Cap {
        final long maxBytes;
        final long maxLines;
        long bytes;
        long lines;

        Cap(long maxBytes, long maxLines) {
            this.maxBytes = maxBytes;
            this.maxLines = maxLines;
        }

        DiffLine charge(DiffLine l) {
            bytes += l.content().length;
            lines++;
            if (bytes > maxBytes) {
                throw new ResultCapExceeded(true);
            }
            if (lines > maxLines) {
                throw new ResultCapExceeded(false);
            }
            return l;
        }
    }

    /**
     * Computes the hunks between two texts without a size cap.
     *
     * @param a the old text
     * @param b the new text
     * @param o comparison options
     * @return the hunks and the counts of added and removed lines
     */
    public static Result diff(byte[] a, byte[] b, Options o) {
        return diff(a, b, o, Long.MAX_VALUE, Long.MAX_VALUE);
    }

    /**
     * Same as {@link #diff(byte[], byte[], Options)} with a cap on the result size.
     *
     * @param a the old text
     * @param b the new text
     * @param o comparison options
     * @param capBytes maximum total bytes of hunk line content
     * @param capLines maximum number of hunk lines
     * @return the hunks and the counts of added and removed lines
     * @throws ResultCapExceeded as soon as the content bytes or line count exceed a cap
     * @throws java.util.concurrent.CancellationException when the surrounding command is cancelled or past its deadline
     */
    public static Result diff(byte[] a, byte[] b, Options o, long capBytes, long capLines) {
        Cap cap = new Cap(capBytes, capLines);
        int[] as = Bdiff.lineStarts(a);
        int[] bs = Bdiff.lineStarts(b);
        int na = as.length - 1;
        int nb = bs.length - 1;
        byte[] ka = a;
        byte[] kb = b;
        int[] kas = as;
        int[] kbs = bs;
        byte[] ba = a; // for blank-line detection: only -w and -b applied (before -Z)
        byte[] bb = b;
        int[] bas = as;
        int[] bbs = bs;
        if (o.normalizes()) {
            boolean wsPass = o.ignoreAllSpace() || o.ignoreSpaceChange();
            if (wsPass) {
                ba = normalize(a, as, new Options(o.context(), o.ignoreAllSpace(), o.ignoreSpaceChange(), false, false));
                bb = normalize(b, bs, new Options(o.context(), o.ignoreAllSpace(), o.ignoreSpaceChange(), false, false));
                bas = Bdiff.lineStarts(ba);
                bbs = Bdiff.lineStarts(bb);
            }
            ka = o.ignoreSpaceAtEol() ? normalize(ba, bas, new Options(o.context(), false, false, false, true)) : ba;
            kb = o.ignoreSpaceAtEol() ? normalize(bb, bbs, new Options(o.context(), false, false, false, true)) : bb;
            kas = Bdiff.lineStarts(ka);
            kbs = Bdiff.lineStarts(kb);
        }
        int[] ida = new int[na];
        int[] idb = new int[nb];
        // Numbering and region search honor the deadline and cancellation (no effect outside a command that handles them).
        int ids = Bdiff.number(ka, kas, kb, kbs, ida, idb, STOP);
        List<int[]> blocks = Bdiff.blocksOfIds(ida, idb, ids, STOP);
        // Changed regions: the unmatched lines between blocks.
        List<int[]> regions = new ArrayList<>();
        int pa = 0;
        int pb = 0;
        for (int[] bl : blocks) {
            if (bl[0] != pa || bl[2] != pb) {
                regions.add(new int[] {pa, bl[0], pb, bl[2]});
            }
            pa = bl[1];
            pb = bl[3];
        }
        if (o.ignoreBlankLines() && na > 0 && nb > 0) {
            final byte[] fka = ka;
            final byte[] fkb = kb;
            final int[] fkas = kas;
            final int[] fkbs = kbs;
            final byte[] fba = ba;
            final byte[] fbb = bb;
            final int[] fbas = bas;
            final int[] fbbs = bbs;
            regions.removeIf(r -> sameModuloBlanks(fka, fkas, fba, fbas, r[0], r[1], fkb, fkbs, fbb, fbbs, r[2], r[3]));
        }
        List<Hunk> hunks = new ArrayList<>();
        int added = 0;
        int removed = 0;
        int c = Math.max(0, o.context());
        // Running sum of (B lines - A lines) over earlier regions; lines of discarded regions count as context (A side text).
        int[] delta = new int[regions.size() + 1];
        for (int k = 0; k < regions.size(); k++) {
            if ((k & 1023) == 1023) {
                io.github.search5.hg4j.internal.common.StopPoint.poll();
            }
            int[] r = regions.get(k);
            delta[k + 1] = delta[k] + (r[3] - r[2]) - (r[1] - r[0]);
        }
        int i = 0;
        int emittedLines = 0;
        while (i < regions.size()) {
            io.github.search5.hg4j.internal.common.StopPoint.poll(); // once per hunk: copying context lines costs more than the poll
            int j = i;
            while (j + 1 < regions.size() && regions.get(j + 1)[0] - regions.get(j)[1] <= 2L * c) {
                j++;
            }
            int[] first = regions.get(i);
            int[] last = regions.get(j);
            int lead = Math.min(c, first[0]);
            int trail = (int) Math.min(c, (long) na - last[1]);
            int aStart = first[0] - lead;
            int aEnd = last[1] + trail;
            int bStart = aStart + delta[i];
            List<DiffLine> lines = new ArrayList<>();
            int ca = aStart;
            for (int k = i; k <= j; k++) {
                int[] r = regions.get(k);
                for (; ca < r[0]; ca++) {
                    lines.add(cap.charge(line(DiffLine.Kind.CONTEXT, a, as, ca, na)));
                }
                for (int x = r[0]; x < r[1]; x++) {
                    if ((++emittedLines & 8191) == 0) {
                        io.github.search5.hg4j.internal.common.StopPoint.poll();
                    }
                    lines.add(cap.charge(line(DiffLine.Kind.REMOVED, a, as, x, na)));
                    removed++;
                }
                for (int x = r[2]; x < r[3]; x++) {
                    if ((++emittedLines & 8191) == 0) {
                        io.github.search5.hg4j.internal.common.StopPoint.poll();
                    }
                    lines.add(cap.charge(line(DiffLine.Kind.ADDED, b, bs, x, nb)));
                    added++;
                }
                ca = r[1];
            }
            for (; ca < aEnd; ca++) {
                lines.add(cap.charge(line(DiffLine.Kind.CONTEXT, a, as, ca, na)));
            }
            int aCount = aEnd - aStart;
            int bCount = aCount + (delta[j + 1] - delta[i]);
            hunks.add(new Hunk(aCount == 0 ? aStart : aStart + 1, aCount, bCount == 0 ? bStart : bStart + 1, bCount, lines));
            i = j + 1;
        }
        return new Result(hunks, added, removed);
    }

    /** For the ignore-blank-lines option: whether both ranges are equal after dropping blank lines ({@code \n} only) and ignoring a missing final newline, judged on the comparison texts. */
    private static boolean sameModuloBlanks(byte[] ka, int[] kas, byte[] ba, int[] bas, int a1, int a2, byte[] kb, int[] kbs,
            byte[] bb, int[] bbs, int b1, int b2) {
        List<byte[]> x = contentLines(ka, kas, ba, bas, a1, a2);
        List<byte[]> y = contentLines(kb, kbs, bb, bbs, b1, b2);
        if (x.size() != y.size()) {
            return false;
        }
        for (int i = 0; i < x.size(); i++) {
            if (!java.util.Arrays.equals(x.get(i), y.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static List<byte[]> contentLines(byte[] t, int[] st, byte[] blankText, int[] blankSt, int from, int to) {
        List<byte[]> out = new ArrayList<>();
        for (int i = from; i < to; i++) {
            if (blankSt[i + 1] - blankSt[i] == 1 && blankText[blankSt[i]] == '\n') {
                continue;
            }
            int s = st[i];
            int e = st[i + 1];
            int end = e > s && t[e - 1] == '\n' ? e - 1 : e;
            out.add(java.util.Arrays.copyOfRange(t, s, end));
        }
        return out;
    }

    private static DiffLine line(DiffLine.Kind kind, byte[] t, int[] st, int idx, int n) {
        int s = st[idx];
        int e = st[idx + 1];
        boolean eol = e > s && t[e - 1] == '\n';
        return new DiffLine(kind, java.util.Arrays.copyOfRange(t, s, eol ? e - 1 : e), !eol);
    }

    /** Applies the white space options and returns the comparison text; line count and final-newline presence are unchanged. */
    private static byte[] normalize(byte[] t, int[] st, Options o) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(t.length);
        for (int i = 0; i + 1 < st.length; i++) {
            int s = st[i];
            int e = st[i + 1];
            boolean eol = e > s && t[e - 1] == '\n';
            int end = eol ? e - 1 : e;
            byte[] buf = new byte[end - s];
            int n = 0;
            if (o.ignoreAllSpace()) {
                for (int k = s; k < end; k++) {
                    if (!ws(t[k])) {
                        buf[n++] = t[k];
                    }
                }
            } else if (o.ignoreSpaceChange()) {
                boolean inRun = false;
                for (int k = s; k < end; k++) {
                    if (ws(t[k])) {
                        if (!inRun) {
                            buf[n++] = ' ';
                            inRun = true;
                        }
                    } else {
                        buf[n++] = t[k];
                        inRun = false;
                    }
                }
                if (eol) {
                    while (n > 0 && buf[n - 1] == ' ') {
                        n--;
                    }
                }
            } else {
                System.arraycopy(t, s, buf, 0, end - s);
                n = end - s;
            }
            if (o.ignoreSpaceAtEol() && eol) {
                while (n > 0 && (ws(buf[n - 1]) || buf[n - 1] == '\f')) {
                    n--;
                }
            }
            out.write(buf, 0, n);
            if (eol) {
                out.write('\n');
            }
        }
        return out.toByteArray();
    }

    private static boolean ws(byte b) {
        return b == ' ' || b == '\t' || b == '\r';
    }

    /**
     * Writes hunks as unified diff text. The {@code ---} and {@code +++} header lines are written by the caller first.
     *
     * @param out destination stream, not closed
     * @param hunks hunks to write
     * @throws IOException if writing fails
     */
    public static void write(OutputStream out, List<Hunk> hunks) throws IOException {
        for (Hunk h : hunks) {
            out.write(("@@ -" + h.oldStart() + "," + h.oldCount() + " +" + h.newStart() + "," + h.newCount() + " @@\n")
                    .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            for (DiffLine l : h.lines()) {
                out.write(switch (l.kind()) {
                    case CONTEXT -> ' ';
                    case REMOVED -> '-';
                    case ADDED -> '+';
                });
                out.write(l.content());
                out.write('\n');
                if (l.noNewlineAtEnd()) {
                    out.write("\\ No newline at end of file\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                }
            }
        }
    }
}
