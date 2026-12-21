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
 * 시험 전용 기준 구현. Bdiff 명세(ref/Bdiff/spec.md)의 3절, 4절, 5절 문장을 그대로 옮긴 단순하고 느린 코드이며, 속도는 목표가 아니다.
 * 줄은 문자열(ISO-8859-1, 바이트 하나가 글자 하나)로 다루고 줄끼리는 문자열 비교로 같은지 본다. 후보의 길이는 후보마다 뒤로 거슬러
 * 세고, 같은 길이 후보 비교(4.3)는 모든 후보를 방문 순서대로 돌며 두 조건을 문장 그대로 검사한다. 영역은 재귀로 다룬다.
 * 입력이 작은 시험에서만 쓴다: 영역마다 (줄 수 x 줄 수) 쌍을 모두 비교하므로 큰 입력에서는 오래 걸린다.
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

    /** 명세 2절의 시그니처: {a1, a2, b1, b2} 목록, 마지막은 끝 표지. */
    public static List<int[]> blocks(byte[] a, byte[] b) {
        BdiffReference ref = new BdiffReference(cut(a), cut(b));
        ref.searchRegion(0, ref.left.size(), 0, ref.right.size());
        ref.found.add(new int[] {ref.left.size(), ref.left.size(), ref.right.size(), ref.right.size()});
        ref.pushDown();
        return ref.found;
    }

    /** 3절: 0x0A 마다 끊고 줄은 끝의 0x0A 를 포함한다. 마지막에 0x0A 가 없으면 남은 바이트가 한 줄. */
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

    /** 4.1: 오른쪽 글 전체에서 이 줄이 나온 횟수가 한도보다 크면 인기 줄. */
    private boolean isPopular(String line) {
        // 같은 줄을 매번 다시 세면 느려서 결과만 기억해 둔다(값은 줄을 훑어 센 것과 같다).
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

    /** 4.2: (x, y) 에서 뒤로 같은 쌍이 몇 개 이어지는가. 경계는 왼쪽 scanStart 와 오른쪽 rightStart. */
    private int runBackwards(int x, int y, int scanStart, int rightStart) {
        int run = 0;
        while (x - run >= scanStart && y - run >= rightStart && left.get(x - run).equals(right.get(y - run))) {
            run++;
        }
        return run;
    }

    /** 4절 전체: 영역 [leftFrom, leftTo) x [rightFrom, rightTo) 에서 블록 하나를 고르고 왼쪽, 블록, 오른쪽 순서로 이어 간다. */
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

    /** 5절: 첫 쌍부터 끝에서 둘째 쌍까지, 바로 뒤 쌍과 맞닿으면 줄을 한 줄씩 앞 쌍으로 옮긴다. */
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
