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
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.write.StoreWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import org.jspecify.annotations.Nullable;

/**
 * Parent relations of the changelog being applied: the revisions that were already in the repository (a read-only
 * {@link Revlog}) plus the revisions added by this apply.
 *
 * <p>The changelog index is published only when the transaction closes, so revisions added now are known only here.
 *
 * @implNote Memory per added revision is two {@code int} entries plus one node; when a changelog writer is attached, the node
 *     itself is read from that writer instead, so no second node table is kept. Not thread safe.
 */
final class Dag {
    private static final String CHANGELOG = "00changelog.i";
    private final Revlog old;
    private final int oldCount;
    private int[] p1 = new int[16];
    private int[] p2 = new int[16];
    private final NodeTable nodes = new NodeTable();
    private int added;
    /** When set, nodes of the added revisions are looked up in the changelog writer, so the same node is not held twice. */
    private @Nullable StoreWriter writer;

    Dag(Revlog old) {
        this.old = old;
        this.oldCount = old.count();
    }

    int oldCount() {
        return oldCount;
    }

    /**
     * Makes the nodes of new changesets be read from the changelog writer instead of an own table. Call it before anything is
     * added, or when every added revision is already in that writer. It saves one node table: {@code NodeTable} keeps 20 bytes
     * per node plus a power-of-two {@code int} hash table of at least twice the entry count (8 to 16 bytes per node), so about
     * 30 MB for a million revisions.
     */
    void attach(StoreWriter w) {
        if (writer == null && nodes.size() == 0) {
            writer = w;
        }
    }

    int count() {
        return oldCount + added;
    }

    byte[] node(int rev) {
        if (rev < oldCount) {
            return old.node(rev);
        }
        StoreWriter w = writer;
        if (w == null) {
            return nodes.node(rev - oldCount);
        }
        try {
            return w.node(CHANGELOG, rev);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    int p1(int rev) {
        return rev < oldCount ? old.p1(rev) : p1[rev - oldCount];
    }

    int p2(int rev) {
        return rev < oldCount ? old.p2(rev) : p2[rev - oldCount];
    }

    /** Returns the revision number of a node, or -1 when it is unknown. */
    int find(byte[] node) {
        int r = old.find(node);
        if (r >= 0) {
            return r;
        }
        StoreWriter w = writer;
        if (w != null) {
            try {
                return w.find(CHANGELOG, node);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        int n = nodes.find(node);
        return n < 0 ? -1 : n + oldCount;
    }

    int add(byte[] node, int parent1, int parent2) {
        int i = added++;
        if (i == p1.length) {
            int cap = i + (i >> 1) + 16;
            p1 = Arrays.copyOf(p1, cap);
            p2 = Arrays.copyOf(p2, cap);
        }
        p1[i] = parent1;
        p2[i] = parent2;
        if (writer == null) {
            nodes.add(node);
        }
        return oldCount + i;
    }

    /** Returns whether {@code anc} is an ancestor of {@code desc}; a revision is its own ancestor. */
    boolean isAncestor(int anc, int desc) {
        if (anc == desc) {
            return true;
        }
        if (anc > desc || anc < 0) {
            return false;
        }
        java.util.BitSet seen = new java.util.BitSet(desc - anc + 1);
        java.util.ArrayDeque<Integer> work = new java.util.ArrayDeque<>();
        work.add(desc);
        while (!work.isEmpty()) {
            int r = work.poll();
            for (int p : new int[] {p1(r), p2(r)}) {
                if (p == anc) {
                    return true;
                }
                if (p > anc && !seen.get(p - anc)) {
                    seen.set(p - anc);
                    work.add(p);
                }
            }
        }
        return false;
    }

}
