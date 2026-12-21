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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Test-only reference implementation. It transcribes the sentences of sections 3, 4 and 5 of the Bdiff spec into simple, slow code; speed is not a goal.
 * Lines are handled as strings (ISO-8859-1, one character per byte) and compared as strings. The length of each candidate is counted backwards
 * per candidate, and the equal-length comparison (4.3) walks all candidates in visiting order and checks the two conditions exactly as written. Regions are handled recursively.
 * Use it only with small inputs: every region compares all (lines x lines) pairs, so large inputs take a long time.
 */
final class BdiffReference {
    private static final int WINDOW = 30000;

    private final List<String> left;
    private final List<String> right;
    private final int popularLimit;
    private final java.util.Map<String, Boolean> popularMemo = new java.util.HashMap<>();
    private final List<int[]> found = new ArrayList<>();

    private BdiffReference(List<String> left, List<String> right) {
        this.left = left;
        this.right = right;
        int rightCount = right.size();
        this.popularLimit = rightCount < 31000 ? 1000000 / (rightCount + 1) : rightCount / 1000;
    }

    /** The signature of spec section 2: a list of {a1, a2, b1, b2}, the last one being the end marker. */
    public static List<int[]> blocks(byte[] a, byte[] b) {
        BdiffReference ref = new BdiffReference(cut(a), cut(b));
        ref.searchRegion(0, ref.left.size(), 0, ref.right.size());
        ref.found.add(new int[] {ref.left.size(), ref.left.size(), ref.right.size(), ref.right.size()});
        ref.pushDown();
        return ref.found;
    }

    /** Section 3: split at every 0x0A, each line including its trailing 0x0A. If the last byte is not 0x0A, the remaining bytes form one line. */
    private static List<String> cut(byte[] text) {
        String all = new String(text, StandardCharsets.ISO_8859_1);
        List<String> lines = new ArrayList<>();
        int from = 0;
        while (from < all.length()) {
            int nl = all.indexOf('\n', from);
            int to = nl < 0 ? all.length() : nl + 1;
            lines.add(all.substring(from, to));
            from = to;
        }
        return lines;
    }

    /** 4.1: a line is popular if it occurs in the whole right-hand text more often than the limit. */
    private boolean isPopular(String line) {
        // counting the same line again every time is slow, so the result is memoized (the value equals a count made by scanning the lines)
        Boolean known = popularMemo.get(line);
        if (known != null) {
            return known;
        }
        int times = 0;
        for (String other : right) {
            if (other.equals(line)) {
                times++;
            }
        }
        popularMemo.put(line, times > popularLimit);
        return times > popularLimit;
    }

    /** 4.2: how many equal pairs continue backwards from (x, y). The bounds are scanStart on the left and rightStart on the right. */
    private int runBackwards(int x, int y, int scanStart, int rightStart) {
        int run = 0;
        while (x - run >= scanStart && y - run >= rightStart && left.get(x - run).equals(right.get(y - run))) {
            run++;
        }
        return run;
    }

    /** The whole of section 4: picks one block in the region [leftFrom, leftTo) x [rightFrom, rightTo) and continues with the left part, the block and the right part in that order. */
    private void searchRegion(int leftFrom, int leftTo, int rightFrom, int rightTo) {
        if (leftFrom >= leftTo || rightFrom >= rightTo) {
            return;
        }
        int scanStart = leftTo - leftFrom > WINDOW ? leftTo - WINDOW : leftFrom;
        int bestX = -1;
        int bestY = -1;
        int bestRun = 0;
        for (int x = scanStart; x < leftTo; x++) {
            for (int y = rightTo - 1; y >= rightFrom; y--) {
                if (!left.get(x).equals(right.get(y)) || isPopular(left.get(x))) {
                    continue;
                }
                int run = runBackwards(x, y, scanStart, rightFrom);
                boolean replace;
                if (bestRun == 0 || run > bestRun) {
                    replace = true;
                } else if (run == bestRun) {
                    boolean laterLineInFirstHalf = x > bestX && x <= (scanStart + leftTo - 1) / 2 && y > rightFrom;
                    boolean sameLine = x == bestX && (bestY > (rightFrom + rightTo - 1) / 2 || x == scanStart);
                    replace = laterLineInFirstHalf || sameLine;
                } else {
                    replace = false;
                }
                if (replace) {
                    bestX = x;
                    bestY = y;
                    bestRun = run;
                }
            }
        }
        int startX;
        int startY;
        int size;
        if (bestRun > 0) {
            startX = bestX - bestRun + 1;
            startY = bestY - bestRun + 1;
            size = bestRun;
        } else {
            startX = leftFrom;
            startY = rightFrom;
            size = 0;
        }
        while (startX + size < leftTo && startY + size < rightTo && left.get(startX + size).equals(right.get(startY + size))) {
            size++;
        }
        if (size == 0) {
            return;
        }
        searchRegion(leftFrom, startX, rightFrom, startY);
        found.add(new int[] {startX, startX + size, startY, startY + size});
        searchRegion(startX + size, leftTo, startY + size, rightTo);
    }

    /** Section 5: from the first pair to the second-to-last, if a pair touches the pair right after it, moves lines into the earlier pair one line at a time. */
    private void pushDown() {
        int leftCount = left.size();
        int rightCount = right.size();
        for (int n = 0; n + 1 < found.size(); n++) {
            int[] first = found.get(n);
            int[] second = found.get(n + 1);
            if (first[1] != second[0] && first[3] != second[2]) {
                continue;
            }
            while (first[1] < leftCount && first[3] < rightCount
                    && second[0] < second[1] && second[2] < second[3]
                    && left.get(first[1]).equals(right.get(first[3]))) {
                first[1]++;
                first[3]++;
                second[0]++;
                second[2]++;
            }
        }
    }
}
