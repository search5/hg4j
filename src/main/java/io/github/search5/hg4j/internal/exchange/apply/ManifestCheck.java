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
package io.github.search5.hg4j.internal.exchange.apply;

import io.github.search5.hg4j.internal.common.DeltaCodec;
import java.util.Arrays;
import org.jspecify.annotations.Nullable;

/**
 * Shape and path check for received manifest texts. Every line must be {@code path\0 40-character node [flag]\n} and the
 * path must obey the repository path rules. A line whose shape is wrong is reported before any line whose path is wrong.
 *
 * <p>The strict variant ({@link #ManifestCheck(Sink)}, used by pull and unbundle) also requires: a lowercase hexadecimal node
 * followed by an optional {@code l} or {@code x} flag, a final newline on the last line, paths in strictly increasing byte order
 * (an order violation or a duplicate is rejected), and no file path that is a parent directory of another file path (two files
 * that differ only in case are accepted). Each changed entry (path, node) is passed to the {@link Sink} so that the caller can
 * later verify that a file revision exists for every entry that differs from the parent.
 *
 * @implNote With 300,000 revisions of 300 entries each the path check would run 90 million times, so lines are scanned once
 *     without being turned into objects, and a path that already passed (compared byte for byte) is not checked again, which
 *     is valid because the path check depends only on the path. When the base text is the same object that just passed this
 *     check, only the lines changed by the delta are checked (same result and same error), extended to whole lines even when
 *     a line spans delta chunk boundaries. In strict mode the order of a changed line and its neighbours is checked, and the
 *     conflict test uses a binary search over the text per changed line (unchanged lines were checked with the base). The
 *     instance remembers the last four checked texts and is not thread safe (one manifest lane uses one instance).
 */
final class ManifestCheck {
    /** A failed check: wrong shape ({@code malformed} true) or wrong path (false). The strict variant refines this in {@link #kind}. */
    static final class Problem extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final boolean malformed;
        /** The kind of failure. */
        final Kind kind;

        enum Kind { MALFORMED, PATH, ORDER, CONFLICT }

        Problem(boolean malformed) {
            this(malformed ? Kind.MALFORMED : Kind.PATH);
        }

        Problem(Kind kind) {
            super(null, null, false, false);
            this.malformed = kind != Kind.PATH && kind != Kind.CONFLICT;
            this.kind = kind;
        }
    }

    /** Receiver of changed entries (strict variant). In {@code text}, {@code [pathFrom, pathTo)} is the path and the 40 characters from {@code nodeFrom} are the node. */
    @FunctionalInterface
    interface Sink {
        void entry(byte[] text, int pathFrom, int pathTo, int nodeFrom);
    }

    /** For tests: how often a whole text was checked because the base could not be trusted. */
    static final java.util.concurrent.atomic.AtomicLong wholeChecks = new java.util.concurrent.atomic.AtomicLong();

    private final ValidPaths validPaths = new ValidPaths();
    private final byte[][] checked = new byte[4][];
    private int next;
    private final @Nullable Sink sink;
    private final boolean strict;

    /** Variant used by push: checks only the shape (at least 40 characters after the NUL) and the path; push does the other checks separately. */
    ManifestCheck() {
        this.sink = null;
        this.strict = false;
    }

    /** Strict variant (pull, unbundle): also checks flags, hex, order and path conflicts, and reports changed entries to {@code sink}. */
    ManifestCheck(Sink sink) {
        this.sink = sink;
        this.strict = true;
    }

    /** Checks {@code text}, which is {@code base} with {@code delta} applied. */
    void check(byte[] text, byte[] base, byte[] delta) {
        boolean invalid = false;
        int[] ranges;
        if (!wasChecked(base)) {
            wholeChecks.incrementAndGet();
            ranges = new int[] {0, text.length};
        } else {
            int[] r = DeltaCodec.changedRanges(base, delta);
            int[] tmp = new int[r.length];
            int cnt = 0;
            int n = text.length;
            int doneTo = 0;
            for (int i = 0; i < r.length; i += 2) {
                int from = r[i];
                int to = r[i + 1];
                while (from > 0 && text[from - 1] != '\n') {
                    from--;
                }
                if (to > 0 && to < n && text[to - 1] != '\n') {
                    while (to < n && text[to] != '\n') {
                        to++;
                    }
                    if (to < n) {
                        to++;
                    }
                }
                from = Math.max(from, doneTo);
                if (to > from) {
                    tmp[cnt++] = from;
                    tmp[cnt++] = to;
                    doneTo = to;
                }
            }
            ranges = Arrays.copyOf(tmp, cnt);
        }
        for (int i = 0; i < ranges.length; i += 2) {
            invalid |= range(text, ranges[i], ranges[i + 1]);
        }
        if (strict) {
            for (int i = 0; i < ranges.length; i += 2) {
                order(text, ranges[i], ranges[i + 1]);
            }
        }
        if (invalid) {
            throw new Problem(false); // report a bad path only when no line has a bad shape
        }
        if (strict) {
            for (int i = 0; i < ranges.length; i += 2) {
                conflicts(text, ranges[i], ranges[i + 1]);
            }
        }
        checked[next] = text;
        next = (next + 1) % checked.length;
    }

    /** Checks the whole text without trusting any base; tests compare it with the incremental check. */
    void checkFully(byte[] text) {
        boolean invalid = range(text, 0, text.length);
        if (strict) {
            order(text, 0, text.length);
        }
        if (invalid) {
            throw new Problem(false);
        }
        if (strict) {
            conflicts(text, 0, text.length);
        }
    }

    private boolean wasChecked(byte[] text) {
        for (byte[] t : checked) {
            if (t == text) {
                return true;
            }
        }
        return false;
    }

    /** Checks the lines in {@code [from, to)}: throws on a wrong shape, returns true when some path is invalid. */
    private boolean range(byte[] text, int from, int to) {
        boolean invalidPath = false;
        int p = from;
        while (p < to) {
            int nl = p;
            while (nl < to && text[nl] != '\n') {
                nl++;
            }
            int nul = p;
            while (nul < nl && text[nul] != 0) {
                nul++;
            }
            if (nul == nl || nl - nul - 1 < 40) {
                throw new Problem(true);
            }
            if (strict) {
                int tail = nl - nul - 41; // length of the flag field after the 40 hex digits
                if (nl >= text.length || tail > 1 || tail == 1 && text[nl - 1] != 'x' && text[nl - 1] != 'l' || !lowerHex(text, nul + 1)) {
                    throw new Problem(true); // last line without newline, flag other than x or l, or non-hex node
                }
                if (sink != null) {
                    sink.entry(text, p, nul, nul + 1);
                }
            }
            if (!invalidPath && !validPaths.isValid(text, p, nul)) {
                invalidPath = true;
            }
            p = nl + 1;
        }
        return invalidPath;
    }

    private static boolean lowerHex(byte[] t, int from) {
        for (int i = from; i < from + 40; i++) {
            byte b = t[i];
            if (!(b >= '0' && b <= '9' || b >= 'a' && b <= 'f')) {
                return false;
            }
        }
        return true;
    }

    /** End of the path of the line starting at {@code start} (before NUL or newline). */
    private static int pathEnd(byte[] t, int start) {
        int e = start;
        while (e < t.length && t[e] != 0 && t[e] != '\n') {
            e++;
        }
        return e;
    }

    private static int lineStartBefore(byte[] t, int pos) {
        int s = pos;
        while (s > 0 && t[s - 1] != '\n') {
            s--;
        }
        return s;
    }

    private static int nextLine(byte[] t, int start) {
        int e = start;
        while (e < t.length && t[e] != '\n') {
            e++;
        }
        return Math.min(e + 1, t.length);
    }

    /** Requires the paths of the lines in {@code [from, to)} plus one line before and one after to strictly increase in byte order; throws otherwise. */
    private static void order(byte[] t, int from, int to) {
        int p = from == 0 ? 0 : lineStartBefore(t, from - 1);
        int end = to;
        if (end < t.length) {
            end = nextLine(t, end);
        }
        int prevStart = -1;
        int prevEnd = -1;
        while (p < end) {
            int pe = pathEnd(t, p);
            if (prevStart >= 0 && Arrays.compareUnsigned(t, prevStart, prevEnd, t, p, pe) >= 0) {
                throw new Problem(Problem.Kind.ORDER);
            }
            prevStart = p;
            prevEnd = pe;
            p = nextLine(t, p);
        }
    }

    /** Start of the first line whose path is greater than or equal to {@code key}, or the text end. The text must be ordered and well formed. */
    private static int lowerBound(byte[] t, byte[] key) {
        int lo = 0;
        int hi = t.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            int s = mid;
            while (s > lo && t[s - 1] != '\n') {
                s--;
            }
            int e = pathEnd(t, s);
            if (Arrays.compareUnsigned(t, s, e, key, 0, key.length) < 0) {
                lo = nextLine(t, s);
            } else {
                hi = s;
            }
        }
        return lo;
    }

    /** For each line in {@code [from, to)}: throws when a file has the name of a parent directory or a file lies below this path. */
    private static void conflicts(byte[] t, int from, int to) {
        int p = from;
        while (p < to) {
            int pe = pathEnd(t, p);
            for (int i = p; i < pe; i++) {
                if (t[i] == '/') {
                    byte[] dir = Arrays.copyOfRange(t, p, i);
                    int at = lowerBound(t, dir);
                    if (at < t.length) {
                        int ae = pathEnd(t, at);
                        if (ae - at == dir.length && Arrays.equals(t, at, ae, dir, 0, dir.length)) {
                            throw new Problem(Problem.Kind.CONFLICT);
                        }
                    }
                }
            }
            byte[] below = Arrays.copyOfRange(t, p, pe + 1);
            below[pe - p] = '/';
            int at = lowerBound(t, below);
            if (at < t.length) {
                int ae = pathEnd(t, at);
                if (ae - at >= below.length && Arrays.equals(t, at, at + below.length, below, 0, below.length)) {
                    throw new Problem(Problem.Kind.CONFLICT);
                }
            }
            p = nextLine(t, p);
        }
    }
}
