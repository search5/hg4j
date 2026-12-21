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
package io.github.search5.hg4j.internal.write;

import io.github.search5.hg4j.internal.common.NodeTable;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Ledger of the revisions that the current transaction has added to one revlog: node, stored size, full-text size, base column,
 * delta chain length and chain size sum.
 *
 * @implNote To keep the heap small when hundreds of thousands of revisions arrive in one transaction, no object is created per
 *     revision; the values live in flat arrays. One revision costs about 50 bytes (node and table about 30, two ints 8, chain
 *     length 2, chain sum 4). Not thread safe; owned by one transaction.
 */
final class NewRevs {
    private final NodeTable nodes = new NodeTable();
    private int[] full = new int[16];
    private int[] baseCol = new int[16];
    private char[] chainCount = new char[16];
    private int[] chainSum = new int[16];
    /** Chain sums that do not fit an int (rare: large streamed texts); the {@code chainSum} slot then holds {@code -1}. */
    private Map<Integer, Long> bigSums;

    /** Returns the number of revisions in the ledger. */
    int size() {
        return nodes.size();
    }

    /** Appends a revision with its stored length, full length, base column, chain length and chain size sum. */
    void add(byte[] node, int storedLen, int fullLen, int base, int count, long sum) {
        int i = nodes.add(node);
        if (i == full.length) {
            int cap = i + (i >> 1) + 16;
            full = Arrays.copyOf(full, cap);
            baseCol = Arrays.copyOf(baseCol, cap);
            chainCount = Arrays.copyOf(chainCount, cap);
            chainSum = Arrays.copyOf(chainSum, cap);
        }
        full[i] = fullLen;
        baseCol[i] = base;
        chainCount[i] = (char) Math.max(0, Math.min(count, Character.MAX_VALUE)); // the chain length is always small: deltas beyond 1000 are not accepted
        if (sum >= 0 && sum < Integer.MAX_VALUE) {
            chainSum[i] = (int) sum;
        } else {
            chainSum[i] = -1;
            if (bigSums == null) {
                bigSums = new HashMap<>();
            }
            bigSums.put(i, sum);
        }
    }

    /** Returns the position of the node in this ledger, or -1. */
    int find(byte[] node) {
        return nodes.find(node);
    }

    byte[] node(int i) {
        return nodes.node(i);
    }

    int full(int i) {
        return full[i];
    }

    int baseCol(int i) {
        return baseCol[i];
    }

    int chainCount(int i) {
        return chainCount[i];
    }

    long chainSum(int i) {
        int v = chainSum[i];
        return v >= 0 ? v : bigSums.get(i);
    }

    /** Returns the node list; read only, and a copy is made on every call. */
    List<byte[]> nodeList() {
        return nodes.asList();
    }
}
