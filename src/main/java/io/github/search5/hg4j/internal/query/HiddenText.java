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

import io.github.search5.hg4j.errors.HgErrorKind;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Builds the two-line message returned when a hidden changeset is addressed by name.
 *
 * <p>The first line says why the revision is hidden ("is pruned", "was rewritten as: ...", "was split as: ...", "has diverged"),
 * the second is the hint to use {@code --hidden}. The wording follows Mercurial 7.2.
 *
 * @implNote The result is computed from its definition: build the graph reachable from the addressed node through marker
 *     successors, find its strongly connected components with the successors first, and then build the replacement lists of each
 *     node exactly once in that order. All work uses explicit work lists, so the call stack does not grow with long chains, and
 *     intermediate results that are no longer needed are dropped at once. A node whose list of alternatives would exceed
 *     {@code LIST_LIMIT} (64) is answered as "has diverged" instead of combining further, which bounds the cost for markers
 *     whose combinations grow exponentially.
 */
public final class HiddenText {
    private static final String HINT = "\n(use --hidden to access hidden revisions)";
    private static final int PHASE_SECRET = 2;
    /** From this phase number on (archived 32, internal 96) a revision is hidden for a reason other than obsolescence, so no reason text is appended. */
    private static final int PHASE_ARCHIVED = 32;
    /** Upper bound on the replacement lists of one node; beyond it the answer is "diverged" (limits exponential growth of combinations). */
    private static final int LIST_LIMIT = 64;

    private HiddenText() {}

    /**
     * Builds the message {@code <text>\n(<hint>)}.
     *
     * @param st repository state
     * @param rev revision number of the hidden changeset
     * @param given the name exactly as the application gave it
     * @param includeSecret whether secret changesets are visible in the query scope
     * @return the message
     * @throws IOException if the obsolescence markers cannot be read
     * @implNote A secret changeset that is visible in the scope gets "is pruned" without any phase or replacement information.
     *     Archived and internal changesets get no reason text. In the default scope, secret and higher phases are removed before
     *     a replacement is judged, so they never appear as replacements.
     */
    public static String message(RepoState st, int rev, String given, boolean includeSecret) throws IOException {
        String head = "hidden revision '" + given + "'";
        if (!includeSecret && !st.isHidden(rev)) {
            return head + " is pruned" + HINT; // visible secret: neither the phase nor replacements are disclosed
        }
        if (st.phases()[rev] >= PHASE_ARCHIVED) {
            return head + HINT;
        }
        return head + new Search(st, includeSecret).tail(st.revlog().node(rev)) + HINT;
    }

    /**
     * Builds a {@code HIDDEN} error whose message is {@link #message}.
     *
     * @throws IOException if the obsolescence markers cannot be read
     */
    public static QueryException error(RepoState st, int rev, String given, boolean includeSecret) throws IOException {
        return new QueryException(HgErrorKind.HIDDEN, message(st, rev, given, includeSecret));
    }

    /** One replacement list: vertex ids in output order, and the same ids sorted for set comparison. */
    private record Replacement(int[] order, int[] sorted) {
        static final Replacement EMPTY = new Replacement(new int[0], new int[0]);

        static Replacement of(int id) {
            int[] one = {id};
            return new Replacement(one, one);
        }

        /** Appends {@code next} to this list, leaving out nodes that are already present. */
        Replacement followedBy(Replacement next) {
            if (order.length == 0) {
                return next;
            }
            int[] added = new int[next.order.length];
            int n = 0;
            for (int id : next.order) {
                if (Arrays.binarySearch(sorted, id) < 0) {
                    added[n++] = id;
                }
            }
            if (n == 0) {
                return this;
            }
            int[] joined = Arrays.copyOf(order, order.length + n);
            System.arraycopy(added, 0, joined, order.length, n);
            int[] set = Arrays.copyOf(sorted, sorted.length + n);
            System.arraycopy(added, 0, set, sorted.length, n);
            Arrays.sort(set);
            return new Replacement(joined, set);
        }

        boolean within(Replacement other) {
            if (sorted.length > other.sorted.length) {
                return false;
            }
            int j = 0;
            for (int id : sorted) {
                while (j < other.sorted.length && other.sorted[j] < id) {
                    j++;
                }
                if (j == other.sorted.length || other.sorted[j] != id) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * Keeps only lists that are not contained in another list. For equal sets, {@code laterWins} decides whether the later or
     * the earlier one stays: the later one for combinations inside one marker (choosing from the first successor on), the earlier
     * one between markers.
     */
    private static void keepMaximal(List<Replacement> kept, Replacement candidate, boolean laterWins) {
        for (Replacement k : kept) {
            if (candidate.within(k) && !(laterWins && k.within(candidate))) {
                return;
            }
        }
        kept.removeIf(k -> k.within(candidate));
        kept.add(candidate);
    }

    private static final class Vertex {
        final byte[] node;
        /** Per marker whose precursor is this node: successor vertex ids (-1 until followed). Markers are ordered by the unsigned bytes of their successor nodes, which decides between equal sets. */
        int[][] markers;
        /** Successor nodes in the same order as {@link #markers}. */
        List<List<byte[]>> targets;
        int visit = -1;
        int low;
        boolean open;
        boolean cyclic;
        /** Number of references that have not yet read this node's result; at zero the result is dropped. */
        int readers;
        List<Replacement> result;
        int nextMarker;
        int nextSuccessor;

        Vertex(byte[] node) {
            this.node = node;
        }
    }

    /** The replacement lists of a node: the non-empty lists in output order, or {@code overflow} if there were too many. */
    record Final(List<List<byte[]>> sets, boolean overflow, boolean hasMarkers) {}

    static final class Search {
        private final RepoState st;
        private final io.github.search5.hg4j.HgScope scope;
        private final Map<ByteBuffer, List<List<byte[]>>> byPrecursor;
        private final boolean sortMarkers;
        private final int visitLimit;
        private final Map<ByteBuffer, Integer> ids = new HashMap<>();
        private final List<Vertex> vertices = new ArrayList<>();

        Search(RepoState st, boolean includeSecret) {
            this(st, includeSecret ? io.github.search5.hg4j.HgScope.INCLUDING_SECRET : io.github.search5.hg4j.HgScope.VISIBLE,
                    scanAll(st), true, Integer.MAX_VALUE);
        }

        /**
         * @param byPrecursor successor lists per precursor, in obsstore order (a pruned marker has an empty list)
         * @param sortMarkers {@code true} to order the markers of a node by their successor bytes (as the error text does),
         *     {@code false} to keep the obsstore order
         * @param visitLimit the most nodes the search may create before it fails with {@code RESOURCE}
         */
        Search(RepoState st, io.github.search5.hg4j.HgScope scope, Map<ByteBuffer, List<List<byte[]>>> byPrecursor,
                boolean sortMarkers, int visitLimit) {
            this.st = st;
            this.scope = scope;
            this.byPrecursor = byPrecursor;
            this.sortMarkers = sortMarkers;
            this.visitLimit = visitLimit;
        }

        /** Keeps only precursor and successors of each marker; metadata is not used for this message. */
        private static Map<ByteBuffer, List<List<byte[]>>> scanAll(RepoState st) {
            Map<ByteBuffer, List<List<byte[]>>> map = new HashMap<>();
            try {
                ObsStore.scan(st.repo().layout().storeDir().resolve("obsstore"),
                        m -> map.computeIfAbsent(ByteBuffer.wrap(m.precursor()), k -> new ArrayList<>(1)).add(m.successors()));
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            return map;
        }

        /** Final replacement lists of {@code start} (S10 B-67f), for the successor lookup. */
        Final finalSets(byte[] start) {
            int root = idOf(start);
            if (vertices.get(root).markers.length == 0) {
                return new Final(List.of(), false, false);
            }
            List<Replacement> lists = evaluate(successorsFirst(root), root);
            if (lists == null) {
                return new Final(List.of(), true, true);
            }
            List<List<byte[]>> out = new ArrayList<>();
            for (Replacement r : lists) {
                if (r.order.length > 0) {
                    List<byte[]> one = new ArrayList<>(r.order.length);
                    for (int id : r.order) {
                        one.add(vertices.get(id).node);
                    }
                    out.add(one);
                }
            }
            return new Final(out, false, true);
        }

        String tail(byte[] start) {
            int root = idOf(start);
            if (vertices.get(root).markers.length == 0) {
                return " is pruned";
            }
            List<Replacement> lists = evaluate(successorsFirst(root), root);
            if (lists == null || lists.size() > 1) {
                return " has diverged";
            }
            int[] only = lists.get(0).order;
            return switch (only.length) {
                case 0 -> " is pruned";
                case 1 -> " was rewritten as: " + shortHex(only[0]);
                case 2 -> " was split as: " + shortHex(only[0]) + ", " + shortHex(only[1]);
                default -> " was split as: " + shortHex(only[0]) + ", " + shortHex(only[1]) + " and " + (only.length - 2) + " more";
            };
        }

        private String shortHex(int id) {
            return HexFormat.of().formatHex(vertices.get(id).node, 0, 6);
        }

        private int idOf(byte[] node) {
            ByteBuffer key = ByteBuffer.wrap(node);
            Integer known = ids.get(key);
            if (known != null) {
                return known;
            }
            int id = vertices.size();
            if (id >= visitLimit) {
                throw new java.io.UncheckedIOException(new QueryException(HgErrorKind.RESOURCE,
                        "the successor lookup exceeded the visit limit of " + visitLimit));
            }
            if ((id & 1023) == 0) {
                StopCheck.poll();
            }
            ids.put(key, id);
            vertices.add(new Vertex(node));
            expand(vertices.get(id));
            return id;
        }

        /** Sorts the markers of the vertex; successor ids are assigned when first followed (-1 until then). */
        private void expand(Vertex v) {
            List<List<byte[]>> own = byPrecursor.getOrDefault(ByteBuffer.wrap(v.node), List.of());
            List<List<byte[]>> sorted = new ArrayList<>(own);
            if (sortMarkers) {
                sorted.sort(Search::compareSuccessors);
            }
            v.targets = sorted;
            v.markers = new int[sorted.size()][];
            for (int i = 0; i < sorted.size(); i++) {
                v.markers[i] = new int[sorted.get(i).size()];
                Arrays.fill(v.markers[i], -1);
            }
        }

        private static int compareSuccessors(List<byte[]> a, List<byte[]> b) {
            for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
                int c = Arrays.compareUnsigned(a.get(i), b.get(i));
                if (c != 0) {
                    return c;
                }
            }
            return Integer.compare(a.size(), b.size());
        }

        /**
         * Lists the nodes reachable from {@code root} with successors first, marks nodes on a cycle and counts references. This
         * is a strongly-connected-components search with an explicit stack.
         */
        private List<Integer> successorsFirst(int root) {
            List<Integer> order = new ArrayList<>();
            Deque<Integer> path = new ArrayDeque<>();
            Deque<Integer> component = new ArrayDeque<>();
            int clock = enter(root, 0, path, component);
            while (!path.isEmpty()) {
                int id = path.peek();
                Vertex v = vertices.get(id);
                if (v.nextMarker < v.markers.length) {
                    int[] successors = v.markers[v.nextMarker];
                    if (v.nextSuccessor == successors.length) {
                        v.nextMarker++;
                        v.nextSuccessor = 0;
                        continue;
                    }
                    int position = v.nextSuccessor++;
                    int to = idOf(v.targets.get(v.nextMarker).get(position));
                    successors[position] = to;
                    Vertex w = vertices.get(to);
                    w.readers++;
                    if (to == id) {
                        v.cyclic = true;
                    } else if (w.visit < 0) {
                        clock = enter(to, clock, path, component);
                    } else if (w.open) {
                        v.low = Math.min(v.low, w.visit);
                    }
                    continue;
                }
                path.pop();
                if (!path.isEmpty()) {
                    Vertex parent = vertices.get(path.peek());
                    parent.low = Math.min(parent.low, v.low);
                }
                if (v.low == v.visit) {
                    boolean alone = component.peek() == id;
                    int member;
                    do {
                        member = component.pop();
                        Vertex m = vertices.get(member);
                        m.open = false;
                        m.cyclic |= !alone;
                        order.add(member);
                    } while (member != id);
                }
            }
            return order;
        }

        private int enter(int id, int clock, Deque<Integer> path, Deque<Integer> component) {
            Vertex v = vertices.get(id);
            v.visit = clock;
            v.low = clock;
            v.open = true;
            path.push(id);
            component.push(id);
            return clock + 1;
        }

        /** Replacement lists of {@code root}; {@code null} if the limit is exceeded. */
        private List<Replacement> evaluate(List<Integer> order, int root) {
            for (int id : order) {
                Vertex v = vertices.get(id);
                if (v.cyclic) {
                    v.result = List.of(Replacement.EMPTY);
                } else if (v.markers.length == 0) {
                    v.result = List.of(itself(id));
                } else {
                    v.result = combine(v);
                    if (v.result == null) {
                        return null;
                    }
                }
                for (int[] successors : v.markers) {
                    for (int s : successors) {
                        Vertex w = vertices.get(s);
                        if (--w.readers == 0 && s != root) {
                            w.result = null;
                        }
                    }
                }
            }
            return vertices.get(root).result;
        }

        /**
         * Replacement list for a node without markers: the node itself if it is in the repository and may be shown in this
         * scope. Hidden nodes (archived and internal ones, which nobody points to) are treated like nodes that are not in the
         * repository, as in Mercurial, and the default scope removes secret and higher phases before judging.
         */
        private Replacement itself(int id) {
            int rev = st.revlog().find(vertices.get(id).node);
            if (rev < 0 || !st.isVisible(rev, scope)) {
                return Replacement.EMPTY;
            }
            return Replacement.of(id);
        }

        private List<Replacement> combine(Vertex v) {
            List<Replacement> all = new ArrayList<>(1);
            for (int[] successors : v.markers) {
                List<Replacement> partial = List.of(Replacement.EMPTY);
                for (int s : successors) {
                    List<Replacement> next = new ArrayList<>(1);
                    for (Replacement head : partial) {
                        for (Replacement more : vertices.get(s).result) {
                            keepMaximal(next, head.followedBy(more), true);
                            if (next.size() > LIST_LIMIT) {
                                return null;
                            }
                        }
                    }
                    partial = next;
                }
                for (Replacement whole : partial) {
                    keepMaximal(all, whole, false);
                    if (all.size() > LIST_LIMIT) {
                        return null;
                    }
                }
            }
            return all;
        }
    }
}
