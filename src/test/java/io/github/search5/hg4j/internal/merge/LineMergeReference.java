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
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Test-only reference implementation (LineMerge exactly as it was before the memory layout change): it serves only as the
 * expected result of the differential test. Original description: line merge (S13 section 8). The pairing between the base
 * and each side is done by Bdiff; a run of consecutive base lines present in the pairings of both sides (a stable run) is
 * emitted as is, and each chunk between stable runs is decided by T-4. The input is held as a byte array per file (M-5: within the 128 MiB limit).
 */
final class LineMergeReference {
    private LineMergeReference() {}

    public record Result(byte[] text, boolean conflict) {}

    /** Line start offsets (the last slot is the length). */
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

    /** A stable run: base lines [b1, b2), the start in ours, and the start in theirs. */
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

    /**
     * @param union when true, a conflicting chunk is written without markers as ours followed by theirs (H-3, H-5); the conflict flag of the result is false
     */
    public static Result merge(byte[] base, byte[] ours, byte[] theirs, byte[] labelOurs, byte[] labelTheirs, boolean union) {
        int[] zs = starts(base);
        int[] as = starts(ours);
        int[] bs = starts(theirs);
        List<Stable> st = stable(nonEmpty(Bdiff.blocks(base, ours)), nonEmpty(Bdiff.blocks(base, theirs)));
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(16, ours.length));
        // end of the marker lines: the line ending of the first line of ours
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
        return new Result(out.toByteArray(), conflict);
    }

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

    private static boolean hunk(ByteArrayOutputStream out, byte[] z, int[] zs, int z1, int z2, byte[] a, int[] as, int a1, int a2,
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

    private static void marker(ByteArrayOutputStream out, char c, byte[] label, byte[] eol) {
        marker(out, c, label, eol, true);
    }

    private static void marker(ByteArrayOutputStream out, char c, byte[] label, byte[] eol, boolean withLabel) {
        int n = c == '=' ? 7 : 7;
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
