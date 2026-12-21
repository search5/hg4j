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

import io.github.search5.hg4j.internal.common.NodeTable;
import java.util.Arrays;

/**
 * Index of texts that were pushed out to a temporary file: finds (start offset in the file, length) by node.
 *
 * @implNote About 50 bytes of heap per text.
 */
final class SpillIndex {
    private final NodeTable nodes = new NodeTable();
    private long[] offset = new long[16];
    private int[] length = new int[16];

    /** Returns whether the node is indexed. */
    boolean contains(byte[] node) {
        return nodes.find(node) >= 0;
    }

    /** Records where the text for {@code node} sits in the file. */
    void put(byte[] node, long at, int len) {
        int i = nodes.add(node);
        if (i == offset.length) {
            offset = Arrays.copyOf(offset, i * 2);
            length = Arrays.copyOf(length, i * 2);
        }
        offset[i] = at;
        length[i] = len;
    }

    /** Returns the ledger number of a node, or -1 when it is absent. */
    int find(byte[] node) {
        return nodes.find(node);
    }

    /** Returns the start offset of entry {@code i}. */
    long offset(int i) {
        return offset[i];
    }

    /** Returns the length of entry {@code i}. */
    int length(int i) {
        return length[i];
    }
}
