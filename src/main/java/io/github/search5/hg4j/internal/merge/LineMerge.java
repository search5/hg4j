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
package io.github.search5.hg4j.internal.merge;

import io.github.search5.hg4j.internal.diff.Bdiff;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Three-way line merge of one file.
 *
 * <p>The base is matched against each side with {@link Bdiff}. Runs of base lines that are matched on both sides (stable
 * regions) are copied unchanged; every hunk between two stable regions is decided on its own: identical on both sides, changed
 * on one side only, or a conflict (written with markers, or as "ours then theirs" in union mode).
 *
 * @apiNote Stateless and thread safe. Inputs are whole byte arrays, one file at a time, within the merge size limit
 *     (128 MiB by default). The conflict markers are seven characters wide and use the line ending of the first line of the
 *     local text.
 * @implNote The merge is run twice over the same {@code Plan}: first into a counting sink, then into an array of exactly the
 *     counted size, so the result is neither grown by copying nor copied at the end. {@link #conflicts} runs only the first
 *     pass and allocates no result.
 */
public final class LineMerge {
    private LineMerge() {}

    /**
     * Outcome of a line merge.
     *
     * @param text merged text, including conflict markers when {@code conflict} is true
     * @param conflict whether any hunk was left as a conflict
     */
    public record Result(byte[] text, boolean conflict) {}

    /** Sink for the merged text: either a length counter or an exact-size array. */
    private abstract static class Out {
        abstract void write(int b);

        abstract void write(byte[] src, int off, int len);
    }

    /** Counts length only, giving the conflict flag and the result size without building the text. */
    private static final class Counter extends Out {
        long size;

        @Override
        void write(int b) {
            size++;
        }

        @Override
        void write(byte[] src, int off, int len) {
            size += len;
        }
    }

    /** Writes into an array of the exact, pre-counted size. */
    private static final class Exact extends Out {
        final byte[] buf;
        int at;

        Exact(int size) {
            buf = new byte[size];
        }

        @Override
        void write(int b) {
            buf[at++] = (byte) b;
        }

        @Override
        void write(byte[] src, int off, int len) {
            System.arraycopy(src, off, buf, at, len);
            at += len;
        }
    }

    /** Line start offsets; the last slot holds the text length. An unterminated final piece counts as a line. */
    private static int[] starts(byte[] t) {
        int n = 0;
        for (byte x : t) {
            if (x == '\n') {
                n++;
            }
        }
        if (t.length > 0 && t[t.length - 1] != '\n') {
            n++;
        }
        int[] s = new int[n + 1];
        int k = 1;
        for (int i = 0; i < t.length && k <= n; i++) {
            if (t[i] == '\n') {
                s[k++] = i + 1;
            }
        }
        s[n] = t.length;
        return s;
    }

    /** Stable region: base lines {@code [b1, b2)}, start line on our side, start line on their side. */
    private record Stable(int b1, int b2, int o, int t) {}

    private static List<Stable> stable(List<int[]> bo, List<int[]> bt) {
        List<Stable> out = new ArrayList<>();
        int i = 0;
        int j = 0;
        while (i < bo.size() && j < bt.size()) {
            int[] x = bo.get(i);
            int[] y = bt.get(j);
            int lo = Math.max(x[0], y[0]);
            int hi = Math.min(x[1], y[1]);
            if (hi > lo) {
                out.add(new Stable(lo, hi, x[2] + (lo - x[0]), y[2] + (lo - y[0])));
            }
            if (x[1] <= y[1]) {
                i++;
            } else {
                j++;
            }
        }
        return out;
    }

    private static List<int[]> nonEmpty(List<int[]> blocks) {
        List<int[]> r = new ArrayList<>();
        for (int[] b : blocks) {
            if (b[1] > b[0]) {
                r.add(b);
            }
        }
        return r;
    }

    private static boolean same(byte[] x, int[] xs, int i, byte[] y, int[] ys, int j) {
        return Arrays.equals(x, xs[i], xs[i + 1], y, ys[j], ys[j + 1]);
    }

    private static boolean sameRange(byte[] x, int[] xs, int xa, int xb, byte[] y, int[] ys, int ya, int yb) {
        if (xb - xa != yb - ya) {
            return false;
        }
        return Arrays.equals(x, xs[xa], xs[xb], y, ys[ya], ys[yb]);
    }

    /** Stable regions and line start tables, computed once per text triple and shared by the counting and writing passes. */
    private record Plan(int[] zs, int[] as, int[] bs, List<Stable> st) {}

    private static Plan plan(byte[] base, byte[] ours, byte[] theirs, java.util.function.@Nullable BooleanSupplier cancelled) {
        int[] zs = starts(base);
        int[] as = starts(ours);
        int[] bs = starts(theirs);
        List<Stable> st = stable(nonEmpty(Bdiff.blocks(base, zs, ours, as, cancelled)), nonEmpty(Bdiff.blocks(base, zs, theirs, bs, cancelled)));
        return new Plan(zs, as, bs, st);
    }

    /** Writes the merge to {@code out} and returns whether any hunk conflicted. */
    private static boolean run(Plan plan, Out out, byte[] base, byte[] ours, byte[] theirs, byte[] labelOurs, byte[] labelTheirs,
            boolean union) {
        int[] zs = plan.zs();
        int[] as = plan.as();
        int[] bs = plan.bs();
        List<Stable> st = plan.st();
        // marker lines end like the first line of our text
        byte[] eol = firstEol(ours, as);
        boolean conflict = false;
        int pz = 0;
        int pa = 0;
        int pb = 0;
        int nz = zs.length - 1;
        int na = as.length - 1;
        int nb = bs.length - 1;
        for (int k = 0; k <= st.size(); k++) {
            int sz = k < st.size() ? st.get(k).b1() : nz;
            int sa = k < st.size() ? st.get(k).o() : na;
            int sb = k < st.size() ? st.get(k).t() : nb;
            if (sz > pz || sa > pa || sb > pb) {
                conflict |= hunk(out, base, zs, pz, sz, ours, as, pa, sa, theirs, bs, pb, sb, eol, labelOurs, labelTheirs, union);
            }
            if (k < st.size()) {
                Stable s = st.get(k);
                out.write(base, zs[s.b1()], zs[s.b2()] - zs[s.b1()]);
                pz = s.b2();
                pa = s.o() + (s.b2() - s.b1());
                pb = s.t() + (s.b2() - s.b1());
            }
        }
        return conflict;
    }

    /**
     * Tells whether the merge conflicts, without building the merged text.
     *
     * @param base common ancestor text
     * @param ours local text
     * @param theirs other side's text
     * @param labelOurs label for the local marker (unused when no text is built)
     * @param labelTheirs label for the other side's marker (unused when no text is built)
     * @param union when true, conflicting hunks are written as ours followed by theirs without markers, so nothing conflicts
     * @return {@code true} when at least one hunk conflicts
     * @apiNote Allocates no large array beyond the three input texts.
     */
    public static boolean conflicts(byte[] base, byte[] ours, byte[] theirs, byte[] labelOurs, byte[] labelTheirs, boolean union) {
        return conflicts(base, ours, theirs, labelOurs, labelTheirs, union, null);
    }

    /**
     * Same as {@link #conflicts(byte[], byte[], byte[], byte[], byte[], boolean)} with cancellation.
     *
     * @param base common ancestor text
     * @param ours local text
     * @param theirs other side's text
     * @param labelOurs label for the local marker
     * @param labelTheirs label for the other side's marker
     * @param union when true, conflicting hunks are written without markers, so nothing conflicts
     * @param cancelled polled during the diff; may be {@code null}
     * @return {@code true} when at least one hunk conflicts
     * @throws java.util.concurrent.CancellationException when {@code cancelled} reports true during the diff
     */
    public static boolean conflicts(byte[] base, byte[] ours, byte[] theirs, byte[] labelOurs, byte[] labelTheirs, boolean union,
            java.util.function.@Nullable BooleanSupplier cancelled) {
        return run(plan(base, ours, theirs, cancelled), new Counter(), base, ours, theirs, labelOurs, labelTheirs, union);
    }

    /**
     * Merges three texts.
     *
     * @param base common ancestor text
     * @param ours local text
     * @param theirs other side's text
     * @param labelOurs label appended to the opening marker (the {@code <<<<<<<} line)
     * @param labelTheirs label appended to the closing marker (the {@code >>>>>>>} line)
     * @param union when true, conflicting hunks are written as ours followed by theirs without markers and the result is not
     *     a conflict
     * @return merged text and whether it still contains conflicts
     * @throws IllegalStateException when the merged text would not fit in one array
     */
    public static Result merge(byte[] base, byte[] ours, byte[] theirs, byte[] labelOurs, byte[] labelTheirs, boolean union) {
        return merge(base, ours, theirs, labelOurs, labelTheirs, union, null);
    }

    /**
     * Same as {@link #merge(byte[], byte[], byte[], byte[], byte[], boolean)} with cancellation.
     *
     * @param base common ancestor text
     * @param ours local text
     * @param theirs other side's text
     * @param labelOurs label appended to the opening marker
     * @param labelTheirs label appended to the closing marker
     * @param union when true, conflicting hunks are written without markers
     * @param cancelled polled during the diff; may be {@code null}
     * @return merged text and whether it still contains conflicts
     * @throws java.util.concurrent.CancellationException when {@code cancelled} reports true during the diff
     * @throws IllegalStateException when the merged text would not fit in one array
     */
    public static Result merge(byte[] base, byte[] ours, byte[] theirs, byte[] labelOurs, byte[] labelTheirs, boolean union,
            java.util.function.@Nullable BooleanSupplier cancelled) {
        Plan plan = plan(base, ours, theirs, cancelled);
        Counter counter = new Counter();
        boolean conflict = run(plan, counter, base, ours, theirs, labelOurs, labelTheirs, union);
        if (counter.size > Integer.MAX_VALUE - 8) {
            throw new IllegalStateException("merged text is too large for one array");
        }
        Exact out = new Exact((int) counter.size);
        run(plan, out, base, ours, theirs, labelOurs, labelTheirs, union);
        return new Result(out.buf, conflict);
    }

    /** Line ending of the first line of our text ({@code \r\n}, {@code \r}, else {@code \n}). */
    private static byte[] firstEol(byte[] ours, int[] as) {
        if (as.length < 2) {
            return new byte[] {'\n'};
        }
        int end = as[1];
        if (end > as[0] && ours[end - 1] == '\n') {
            if (end - 2 >= as[0] && ours[end - 2] == '\r') {
                return new byte[] {'\r', '\n'};
            }
            return new byte[] {'\n'};
        }
        if (end > as[0] && ours[end - 1] == '\r') {
            return new byte[] {'\r'};
        }
        return new byte[] {'\n'};
    }

    /**
     * Resolves one hunk between stable regions.
     *
     * @implNote Order of decisions: equal on both sides; only theirs changed (take theirs); only ours changed (take ours);
     *     otherwise a conflict. In a conflict the common leading and trailing lines of the two sides are moved outside the
     *     markers, so only the differing middle is enclosed. In union mode the two sides are concatenated, with a newline
     *     added when our last line lacks one.
     */
    private static boolean hunk(Out out, byte[] z, int[] zs, int z1, int z2, byte[] a, int[] as, int a1, int a2,
            byte[] b, int[] bs, int b1, int b2, byte[] eol, byte[] la, byte[] lb, boolean union) {
        if (sameRange(a, as, a1, a2, b, bs, b1, b2)) {
            out.write(a, as[a1], as[a2] - as[a1]);
            return false;
        }
        if (sameRange(a, as, a1, a2, z, zs, z1, z2)) {
            out.write(b, bs[b1], bs[b2] - bs[b1]);
            return false;
        }
        if (sameRange(b, bs, b1, b2, z, zs, z1, z2)) {
            out.write(a, as[a1], as[a2] - as[a1]);
            return false;
        }
        if (union) {
            out.write(a, as[a1], as[a2] - as[a1]);
            if (a2 > a1 && b2 > b1 && a[as[a2] - 1] != '\n') {
                out.write('\n');
            }
            out.write(b, bs[b1], bs[b2] - bs[b1]);
            return false;
        }
        int la1 = a2 - a1;
        int lb1 = b2 - b1;
        int pre = 0;
        while (pre < la1 && pre < lb1 && same(a, as, a1 + pre, b, bs, b1 + pre)) {
            pre++;
        }
        int suf = 0;
        while (suf < la1 && suf < lb1 && same(a, as, a2 - 1 - suf, b, bs, b2 - 1 - suf)) {
            suf++;
        }
        out.write(a, as[a1], as[a1 + pre] - as[a1]);
        marker(out, '<', la, eol);
        int ma = Math.max(a1 + pre, a2 - suf);
        out.write(a, as[a1 + pre], as[Math.max(a1 + pre, ma)] - as[a1 + pre]);
        marker(out, '=', new byte[0], eol, false);
        int mb = Math.max(b1 + pre, b2 - suf);
        out.write(b, bs[b1 + pre], bs[mb] - bs[b1 + pre]);
        marker(out, '>', lb, eol);
        out.write(a, as[a2 - suf], as[a2] - as[a2 - suf]);
        return true;
    }

    private static void marker(Out out, char c, byte[] label, byte[] eol) {
        marker(out, c, label, eol, true);
    }

    private static void marker(Out out, char c, byte[] label, byte[] eol, boolean withLabel) {
        int n = 7;
        for (int i = 0; i < n; i++) {
            out.write(c);
        }
        if (withLabel && label.length > 0) {
            out.write(' ');
            out.write(label, 0, label.length);
        }
        out.write(eol, 0, eol.length);
    }
}
