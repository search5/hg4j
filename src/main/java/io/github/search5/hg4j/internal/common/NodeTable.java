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
package io.github.search5.hg4j.internal.common;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.RandomAccess;

/**
 * Compact table that stores 20-byte nodes in insertion order (0, 1, 2, ...) and finds the position of a node.
 *
 * <p>Meant for reading hundreds of thousands to millions of revisions without one object per revision: the nodes live in one
 * flat array and lookup uses an open-addressing hash table of ints, about 30 bytes per node (20 for the node plus 8 to 16
 * for the table). Adding the same node twice stores both, and {@link #find} returns the first. Not thread-safe.
 */
public final class NodeTable {
    private static final int NODE_LEN = 20;

    private byte[] nodes = new byte[NODE_LEN * 16];
    private int[] table = new int[64]; // position + 1; 0 marks an empty slot
    private int size;

    /**
     * Returns the number of nodes.
     *
     * @return the number of nodes added
     */
    public int size() {
        return size;
    }

    /**
     * Adds a node.
     *
     * @param node exactly 20 bytes
     * @return its position, which is the number of nodes before it
     * @throws IllegalArgumentException if {@code node} is not 20 bytes long
     */
    public int add(byte[] node) {
        if (node.length != NODE_LEN) {
            throw new IllegalArgumentException("node length " + node.length);
        }
        if ((size + 1) * NODE_LEN > nodes.length) {
            int cap = size + (size >> 1) + 16; // grow by 1.5x to limit the spare slots at millions of entries
            nodes = Arrays.copyOf(nodes, cap * NODE_LEN);
        }
        System.arraycopy(node, 0, nodes, size * NODE_LEN, NODE_LEN);
        size++;
        if (size * 2 > table.length) {
            int[] t = new int[table.length * 2];
            for (int i = 0; i < size; i++) {
                insert(t, i);
            }
            table = t;
        } else {
            insert(table, size - 1);
        }
        return size - 1;
    }

    private static int slot(int h, int length) {
        return (h * 0x9E3779B1) >>> 7 & (length - 1);
    }

    private int hashAt(int idx) {
        int o = idx * NODE_LEN;
        return (nodes[o] & 0xff) | (nodes[o + 1] & 0xff) << 8 | (nodes[o + 2] & 0xff) << 16 | (nodes[o + 3] & 0xff) << 24;
    }

    private void insert(int[] t, int idx) {
        int s = slot(hashAt(idx), t.length);
        while (t[s] != 0) {
            s = (s + 1) & (t.length - 1);
        }
        t[s] = idx + 1;
    }

    /**
     * Finds a node.
     *
     * @param node the node
     * @return its position, or -1 if it is absent or not 20 bytes long
     */
    public int find(byte[] node) {
        if (node.length != NODE_LEN || size == 0) {
            return -1;
        }
        int h = (node[0] & 0xff) | (node[1] & 0xff) << 8 | (node[2] & 0xff) << 16 | (node[3] & 0xff) << 24;
        int s = slot(h, table.length);
        while (table[s] != 0) {
            int idx = table[s] - 1;
            if (Arrays.equals(nodes, idx * NODE_LEN, idx * NODE_LEN + NODE_LEN, node, 0, NODE_LEN)) {
                return idx;
            }
            s = (s + 1) & (table.length - 1);
        }
        return -1;
    }

    /**
     * Returns a copy of a node.
     *
     * @param i position
     * @return the 20 node bytes
     * @throws IndexOutOfBoundsException if {@code i} is out of range
     */
    public byte[] node(int i) {
        if (i < 0 || i >= size) {
            throw new IndexOutOfBoundsException(i);
        }
        return Arrays.copyOfRange(nodes, i * NODE_LEN, i * NODE_LEN + NODE_LEN);
    }

    /**
     * Returns a read-only list view of the nodes; each read makes a copy.
     *
     * @return the view
     */
    public List<byte[]> asList() {
        return new View();
    }

    private final class View extends AbstractList<byte[]> implements RandomAccess {
        @Override
        public byte[] get(int index) {
            return node(index);
        }

        @Override
        public int size() {
            return size;
        }
    }
}
