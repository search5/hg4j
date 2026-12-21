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
package io.github.search5.hg4j.internal.remote;

import io.github.search5.hg4j.internal.common.NodeTable;
import io.github.search5.hg4j.internal.revlog.Revlog;
import java.util.Arrays;

/**
 * View of the receiving repository's changeset graph with "incoming" virtual changesets added (those inside a clone bundle or
 * in an already staged changegroup).
 *
 * <p>Numbering puts the repository's own revisions first and the virtual nodes after them. A parent always has a lower number
 * than its child (topological order). The graph is not thread-safe.
 */
final class Graph {
    private final Revlog base;
    private final int baseCount;
    private final NodeTable nodes = new NodeTable();
    private int[] p1 = new int[16];
    private int[] p2 = new int[16];

    Graph(Revlog base) {
        this.base = base;
        this.baseCount = base.count();
    }

    int baseCount() {
        return baseCount;
    }

    int size() {
        return baseCount + nodes.size();
    }

    int find(byte[] node) {
        int r = base.find(node);
        if (r >= 0) {
            return r;
        }
        int i = nodes.find(node);
        return i < 0 ? -1 : baseCount + i;
    }

    byte[] node(int i) {
        return i < baseCount ? base.node(i) : nodes.node(i - baseCount);
    }

    int p1(int i) {
        return i < baseCount ? base.p1(i) : p1[i - baseCount];
    }

    int p2(int i) {
        return i < baseCount ? base.p2(i) : p2[i - baseCount];
    }

    /**
     * Adds one virtual changeset; ignored if the node is already present.
     *
     * @implNote A null parent or a parent that is not in the graph is stored as {@code -1} and is treated as a root.
     */
    void add(byte[] node, byte[] parent1, byte[] parent2) {
        if (find(node) >= 0) {
            return;
        }
        int k = nodes.size();
        if (k == p1.length) {
            p1 = Arrays.copyOf(p1, k * 2);
            p2 = Arrays.copyOf(p2, k * 2);
        }
        p1[k] = isNull(parent1) ? -1 : find(parent1);
        p2[k] = isNull(parent2) ? -1 : find(parent2);
        nodes.add(node);
    }

    static boolean isNull(byte[] node) {
        for (byte b : node) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }
}
