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
package io.github.search5.hg4j.internal.query;

import io.github.search5.hg4j.internal.revlog.Revlog;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.BitSet;
import java.util.function.Consumer;

/**
 * Chooses which obsolescence markers go to a client.
 *
 * <p>First the markers that name a changeset the server does not show (secret, archived, internal) are dropped; a changeset that
 * is not in the repository at all does not drop a marker. Of the rest, a marker is a <em>seed</em> if one of its successors is in
 * the set A of changesets the client is going to have (the ancestors of the requested heads, heads included), or if it has no
 * successor (a prune) and its precursor is in A. Then every marker whose successor is the precursor of a chosen marker is chosen
 * too, repeatedly (backwards only).
 *
 * @implNote The file is read twice and never held as objects. Pass one keeps, per marker that survives the first filter, the
 *     first eight bytes of its precursor and of each successor, the ordinal in the file and a seed flag: about 40 bytes per
 *     marker. Chains are followed through a hash index of the successor keys, so a chain of ten thousand markers costs one step
 *     per marker, not one file pass per marker. Using eight-byte keys can at worst choose a marker too many; the markers that
 *     were filtered out for secrecy never come back because the first filter used whole nodes.
 */
public final class ObsRelevance {
    private ObsRelevance() {}

    /** The chosen markers. */
    public static final class Selection {
        private final Path file;
        private final BitSet ordinals;

        Selection(Path file, BitSet ordinals) {
            this.file = file;
            this.ordinals = ordinals;
        }

        /** The number of chosen markers. */
        public int count() {
            return ordinals.cardinality();
        }

        /**
         * Hands the chosen markers to {@code sink} in file order (reads the file again).
         *
         * @param sink the receiver
         * @throws IOException on read failure
         */
        public void forEach(Consumer<ObsMarker> sink) throws IOException {
            if (ordinals.isEmpty()) {
                return;
            }
            int[] i = {0};
            ObsStore.scan(file, m -> {
                if (ordinals.get(i[0]++)) {
                    sink.accept(m);
                }
            }, file.resolveSibling("journal"));
        }
    }

    /**
     * Tells whether a marker names a changeset that the server does not show.
     *
     * @param m the marker
     * @param cl the changelog
     * @param phases the phase number of every revision (2 secret, 32 archived, 96 internal)
     * @return {@code true} if the marker must not leave the server
     */
    static boolean namesUnseen(ObsMarker m, Revlog cl, byte[] phases) {
        if (unseen(m.precursor(), cl, phases)) {
            return true;
        }
        for (byte[] s : m.successors()) {
            if (unseen(s, cl, phases)) {
                return true;
            }
        }
        return false;
    }

    private static boolean unseen(byte[] node, Revlog cl, byte[] phases) {
        if (node.length != 20) {
            return false;
        }
        int r = cl.find(node);
        return r >= 0 && phases[r] >= 2;
    }

    /**
     * Chooses all markers the server may show (only markers that do not name a secret, archived or internal changeset are left out), for {@code listkeys obsolete} and similar.
     *
     * @param file the obsstore file
     * @param cl the changelog
     * @param phases the phase number of every revision
     * @param sink the receiver, in file order
     * @throws IOException on read failure
     */
    public static void visibleOnly(Path file, Revlog cl, byte[] phases, Consumer<ObsMarker> sink) throws IOException {
        ObsStore.scan(file, m -> {
            if (!namesUnseen(m, cl, phases)) {
                sink.accept(m);
            }
        }, file.resolveSibling("journal"));
    }

    /**
     * Chooses the markers relevant to a client that is going to have the changesets {@code a}.
     *
     * @param file the obsstore file
     * @param cl the changelog
     * @param phases the phase number of every revision
     * @param a the revisions the client will have after the request: the ancestors of the requested heads, heads included
     * @return the chosen markers
     * @throws IOException on read failure
     */
    public static Selection relevantTo(Path file, Revlog cl, byte[] phases, BitSet a) throws IOException {
        Index ix = new Index();
        int[] ordinal = {0};
        ObsStore.scan(file, m -> {
            int ord = ordinal[0]++;
            if (namesUnseen(m, cl, phases)) {
                return;
            }
            boolean seed = false;
            if (m.successors().isEmpty()) {
                int r = m.precursor().length == 20 ? cl.find(m.precursor()) : -1;
                seed = r >= 0 && a.get(r);
            } else {
                for (byte[] s : m.successors()) {
                    int r = s.length == 20 ? cl.find(s) : -1;
                    if (r >= 0 && a.get(r)) {
                        seed = true;
                        break;
                    }
                }
            }
            ix.add(ord, key(m.precursor()), m.successors(), seed);
        }, file.resolveSibling("journal"));
        BitSet chosen = new BitSet();
        ix.close(chosen);
        return new Selection(file, chosen);
    }

    private static long key(byte[] node) {
        long k = 0;
        for (int i = 0; i < 8 && i < node.length; i++) {
            k = (k << 8) | (node[i] & 0xff);
        }
        return k;
    }

    /** Compact table of the markers that survived the first filter. */
    private static final class Index {
        private int n;
        private int[] ord = new int[1024];
        private long[] prec = new long[1024];
        private int[] firstEntry = new int[1025];
        private BitSet seeds = new BitSet();
        private int e;
        private long[] entryKey = new long[1024];
        private int[] entryOwner = new int[1024];

        void add(int fileOrdinal, long precKey, java.util.List<byte[]> successors, boolean seed) {
            if (n == ord.length) {
                ord = Arrays.copyOf(ord, n * 2);
                prec = Arrays.copyOf(prec, n * 2);
                firstEntry = Arrays.copyOf(firstEntry, n * 2 + 1);
            }
            ord[n] = fileOrdinal;
            prec[n] = precKey;
            firstEntry[n] = e;
            for (byte[] s : successors) {
                if (e == entryKey.length) {
                    entryKey = Arrays.copyOf(entryKey, e * 2);
                    entryOwner = Arrays.copyOf(entryOwner, e * 2);
                }
                entryKey[e] = key(s);
                entryOwner[e] = n;
                e++;
            }
            if (seed) {
                seeds.set(n);
            }
            n++;
            firstEntry[n] = e;
        }

        /** Follows the chains backwards from the seeds and marks the chosen file ordinals in {@code out}. */
        void close(BitSet out) {
            if (seeds.isEmpty()) {
                return;
            }
            int buckets = Integer.highestOneBit(Math.max(16, e) * 2 - 1) << 1;
            int[] head = new int[buckets];
            Arrays.fill(head, -1);
            int[] next = new int[e];
            for (int i = 0; i < e; i++) {
                int b = bucket(entryKey[i], buckets);
                next[i] = head[b];
                head[b] = i;
            }
            BitSet picked = new BitSet(n);
            ArrayDeque<Integer> queue = new ArrayDeque<>();
            for (int i = seeds.nextSetBit(0); i >= 0; i = seeds.nextSetBit(i + 1)) {
                picked.set(i);
                queue.add(i);
            }
            while (!queue.isEmpty()) {
                int m = queue.poll();
                long p = prec[m];
                for (int i = head[bucket(p, buckets)]; i >= 0; i = next[i]) {
                    int owner = entryOwner[i];
                    if (entryKey[i] == p && !picked.get(owner)) {
                        picked.set(owner);
                        queue.add(owner);
                    }
                }
            }
            for (int i = picked.nextSetBit(0); i >= 0; i = picked.nextSetBit(i + 1)) {
                out.set(ord[i]);
            }
        }

        private static int bucket(long k, int buckets) {
            return (int) ((k ^ (k >>> 29) ^ (k >>> 47)) & (buckets - 1));
        }
    }
}
