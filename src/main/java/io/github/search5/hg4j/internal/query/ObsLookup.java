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

import io.github.search5.hg4j.HgScope;
import io.github.search5.hg4j.errors.HgErrorKind;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Successor and predecessor lookups over the obsolescence markers, for one scope (S18 7).
 *
 * <p>A marker is <em>filtered</em> when it mentions (as precursor, successor or recorded parent) a changeset that is secret
 * and not visible in the scope. Only the default scope filters anything. A filtered marker is never listed and never followed;
 * for the final successor sets of a chain it counts as a marker without successors (a prune), and when the target itself is the
 * precursor of a filtered marker the answer is a pruned changeset with nothing listed.
 *
 * @implNote One pass over the obsstore builds the successor lists per precursor (filtered markers as empty lists) and keeps
 *     the full markers only for the target. Chains are followed with explicit work lists, so depth is not bounded by the call
 *     stack. Both the nodes visited and the items returned are limited; neither limit counts a filtered marker.
 */
public final class ObsLookup {
    private ObsLookup() {}

    /** The fate of a changeset, as the error text of a hidden changeset classifies it. */
    public enum Fate { NONE, PRUNED, REWRITTEN, SPLIT, DIVERGED }

    /** A node of a result: effective phase number (0, 1, 2, 32 or 96) and whether the changeset is hidden. */
    public record Item(byte[] node, int phase, boolean hidden) {}

    /** Result of {@link #successors}; markers carry only the nodes visible in the scope, {@code partial} is per marker. */
    public record Successors(Fate fate, List<ObsMarker> markers, List<Boolean> partial, List<Item> immediate,
            List<List<Item>> finalSets, boolean overflow, List<Item> all) {
        static Successors empty(Fate fate) {
            return new Successors(fate, List.of(), List.of(), List.of(), List.of(), false, List.of());
        }
    }

    /** Result of {@link #predecessors}. */
    public record Predecessors(List<ObsMarker> markers, List<Item> immediate, List<Item> all) {}

    /** Flag of a marker whose nodes have 32 bytes; such markers are not read by these lookups. */
    private static final int FLAG_BIN_NODES = 2;

    private static boolean filtered(RepoState st, HgScope scope, ObsMarker m) {
        if (scope.includesSecret()) {
            return false;
        }
        if (unseenSecret(st, m.precursor())) {
            return true;
        }
        for (byte[] s : m.successors()) {
            if (unseenSecret(st, s)) {
                return true;
            }
        }
        if (m.parents() != null) {
            for (byte[] p : m.parents()) {
                if (unseenSecret(st, p)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean unseenSecret(RepoState st, byte[] node) {
        int rev = st.revlog().find(node);
        if (rev < 0) {
            return false;
        }
        int phase = st.phases()[rev];
        return phase >= 2 && (phase == 2 || !st.isHidden(rev));
    }

    private static boolean shown(RepoState st, HgScope scope, byte[] node) {
        int rev = st.revlog().find(node);
        return rev >= 0 && st.isVisible(rev, scope);
    }

    private static Item item(RepoState st, byte[] node) {
        int rev = st.revlog().find(node);
        return new Item(node, st.phases()[rev], st.isHidden(rev));
    }

    /** Visible items of the nodes, by ascending revision number, without repeats. */
    private static List<Item> sortedVisible(RepoState st, HgScope scope, Iterable<byte[]> nodes, int limit) {
        Map<Integer, byte[]> byRev = new java.util.TreeMap<>();
        for (byte[] n : nodes) {
            int rev = st.revlog().find(n);
            if (rev >= 0 && st.isVisible(rev, scope)) {
                byRev.put(rev, n);
            }
        }
        if (byRev.size() > limit) {
            throw limit("result limit", limit);
        }
        List<Item> out = new ArrayList<>(byRev.size());
        for (byte[] n : byRev.values()) {
            out.add(item(st, n));
        }
        return out;
    }

    private static java.io.UncheckedIOException limit(String what, int value) {
        return new java.io.UncheckedIOException(new QueryException(HgErrorKind.RESOURCE,
                "the lookup exceeded the " + what + " of " + value));
    }

    /** Copy of the marker with successors and parents reduced to the nodes visible in the scope; {@code partial[0]} tells if a successor was dropped. */
    private static ObsMarker reduce(RepoState st, HgScope scope, ObsMarker m, boolean[] partial) {
        List<byte[]> succ = new ArrayList<>(m.successors().size());
        for (byte[] s : m.successors()) {
            if (shown(st, scope, s)) {
                succ.add(s);
            }
        }
        partial[0] = succ.size() != m.successors().size();
        List<byte[]> parents = null;
        if (m.parents() != null) {
            parents = new ArrayList<>(m.parents().size());
            for (byte[] p : m.parents()) {
                if (shown(st, scope, p)) {
                    parents.add(p);
                }
            }
        }
        return new ObsMarker(m.precursor(), succ, m.flags(), m.time(), m.tzSeconds(), parents, m.metadata());
    }

    private static void checkMarkers(List<ObsMarker> markers, int limit) {
        if (markers.size() > limit) {
            throw limit("result limit", limit);
        }
        long elements = 0;
        for (ObsMarker m : markers) {
            elements += m.successors().size() + (m.parents() == null ? 0 : m.parents().size());
        }
        if (elements > 10L * limit) {
            throw limit("result limit", limit);
        }
    }

    /**
     * Looks up the successors of a changeset.
     *
     * @param st repository state
     * @param scope read scope of the handle
     * @param target 20-byte node of a changeset that is visible in the scope (or the null node)
     * @param limit largest number of items per list (and of final set members in total)
     * @param visitLimit largest number of nodes to visit
     * @return the result
     * @throws IOException on read failure or a damaged obsstore; {@link QueryException} with {@code RESOURCE} if a limit is exceeded
     */
    public static Successors successors(RepoState st, HgScope scope, byte[] target, int limit, int visitLimit) throws IOException {
        int trev = st.revlog().find(target);
        if (trev < 0) {
            return Successors.empty(Fate.NONE);
        }
        boolean isPublic = st.phases()[trev] == 0;
        Map<ByteBuffer, List<List<byte[]>>> byPrecursor = new HashMap<>();
        List<ObsMarker> own = new ArrayList<>();
        boolean[] filteredOwn = {false};
        ByteBuffer key = ByteBuffer.wrap(target);
        int[] count = {0};
        try {
            ObsStore.scan(st.repo().layout().storeDir().resolve("obsstore"), m -> {
                if ((count[0]++ & 1023) == 0) {
                    StopCheck.poll();
                }
                if ((m.flags() & FLAG_BIN_NODES) != 0) {
                    return;
                }
                boolean drop = filtered(st, scope, m);
                ByteBuffer pk = ByteBuffer.wrap(m.precursor());
                byPrecursor.computeIfAbsent(pk, k -> new ArrayList<>(1)).add(drop ? List.of() : m.successors());
                if (pk.equals(key)) {
                    if (drop) {
                        filteredOwn[0] = true;
                    } else {
                        own.add(m);
                    }
                }
            });
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        }
        if (filteredOwn[0] && !isPublic) {
            return Successors.empty(Fate.PRUNED);
        }
        if (own.isEmpty()) {
            return Successors.empty(Fate.NONE);
        }
        List<ObsMarker> markers = new ArrayList<>(own.size());
        List<Boolean> partial = new ArrayList<>(own.size());
        List<byte[]> immediateNodes = new ArrayList<>();
        boolean[] flag = {false};
        for (ObsMarker m : own) {
            ObsMarker r = reduce(st, scope, m, flag);
            markers.add(r);
            partial.add(flag[0]);
            immediateNodes.addAll(r.successors());
        }
        checkMarkers(markers, limit);
        List<Item> immediate = sortedVisible(st, scope, immediateNodes, limit);
        // transitive successors
        Set<ByteBuffer> seen = new HashSet<>();
        List<byte[]> reached = new ArrayList<>();
        ArrayDeque<byte[]> work = new ArrayDeque<>();
        work.add(target);
        seen.add(key);
        boolean selfReached = false;
        int visited = 0;
        while (!work.isEmpty()) {
            byte[] cur = work.poll();
            if ((++visited & 1023) == 0) {
                StopCheck.poll();
            }
            if (visited > visitLimit) {
                throw limit("visit limit", visitLimit);
            }
            List<List<byte[]>> next = byPrecursor.get(ByteBuffer.wrap(cur));
            if (next == null) {
                continue;
            }
            for (List<byte[]> lst : next) {
                for (byte[] s : lst) {
                    ByteBuffer sk = ByteBuffer.wrap(s);
                    if (sk.equals(key)) {
                        selfReached = true;
                    }
                    if (seen.add(sk)) {
                        work.add(s);
                        reached.add(s);
                    }
                }
            }
        }
        if (selfReached) {
            reached.add(target);
        }
        List<Item> all = sortedVisible(st, scope, reached, limit);
        if (isPublic) {
            return new Successors(Fate.NONE, markers, partial, immediate, List.of(), false, all);
        }
        HiddenText.Search search = new HiddenText.Search(st, scope, byPrecursor, false, visitLimit);
        HiddenText.Final fin;
        try {
            fin = search.finalSets(target);
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        }
        List<List<Item>> sets = new ArrayList<>();
        long members = 0;
        for (List<byte[]> one : fin.sets()) {
            List<Item> items = new ArrayList<>(one.size());
            for (byte[] n : one) {
                items.add(item(st, n));
            }
            members += items.size();
            sets.add(items);
        }
        if (members > limit) {
            throw limit("result limit", limit);
        }
        Fate fate;
        if (fin.overflow()) {
            fate = Fate.DIVERGED;
        } else if (sets.size() > 1) {
            fate = Fate.DIVERGED;
        } else if (sets.isEmpty()) {
            fate = Fate.PRUNED;
        } else {
            fate = sets.get(0).size() == 1 ? Fate.REWRITTEN : Fate.SPLIT;
        }
        return new Successors(fate, markers, partial, immediate, sets, fin.overflow(), all);
    }

    /**
     * Looks up the predecessors of a changeset.
     *
     * @param st repository state
     * @param scope read scope of the handle
     * @param target 20-byte node of a changeset that is visible in the scope (or the null node)
     * @param limit largest number of items per list
     * @param visitLimit largest number of nodes to visit
     * @return the result
     * @throws IOException on read failure or a damaged obsstore; {@link QueryException} with {@code RESOURCE} if a limit is exceeded
     */
    public static Predecessors predecessors(RepoState st, HgScope scope, byte[] target, int limit, int visitLimit) throws IOException {
        if (st.revlog().find(target) < 0) {
            return new Predecessors(List.of(), List.of(), List.of());
        }
        Map<ByteBuffer, List<byte[]>> bySuccessor = new HashMap<>();
        List<ObsMarker> own = new ArrayList<>();
        ByteBuffer key = ByteBuffer.wrap(target);
        int[] count = {0};
        try {
            ObsStore.scan(st.repo().layout().storeDir().resolve("obsstore"), m -> {
                if ((count[0]++ & 1023) == 0) {
                    StopCheck.poll();
                }
                if ((m.flags() & FLAG_BIN_NODES) != 0 || filtered(st, scope, m)) {
                    return;
                }
                boolean mine = false;
                for (byte[] s : m.successors()) {
                    ByteBuffer sk = ByteBuffer.wrap(s);
                    bySuccessor.computeIfAbsent(sk, k -> new ArrayList<>(1)).add(m.precursor());
                    mine |= sk.equals(key);
                }
                if (mine) {
                    own.add(m);
                }
            });
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        }
        List<ObsMarker> markers = new ArrayList<>();
        List<byte[]> immediateNodes = new ArrayList<>();
        boolean[] flag = {false};
        for (ObsMarker m : own) {
            if (!shown(st, scope, m.precursor())) {
                continue;
            }
            markers.add(reduce(st, scope, m, flag));
            immediateNodes.add(m.precursor());
        }
        checkMarkers(markers, limit);
        List<Item> immediate = sortedVisible(st, scope, immediateNodes, limit);
        Set<ByteBuffer> seen = new HashSet<>();
        List<byte[]> reached = new ArrayList<>();
        ArrayDeque<byte[]> work = new ArrayDeque<>();
        work.add(target);
        seen.add(key);
        boolean selfReached = false;
        int visited = 0;
        while (!work.isEmpty()) {
            byte[] cur = work.poll();
            if ((++visited & 1023) == 0) {
                StopCheck.poll();
            }
            if (visited > visitLimit) {
                throw limit("visit limit", visitLimit);
            }
            List<byte[]> prev = bySuccessor.get(ByteBuffer.wrap(cur));
            if (prev == null) {
                continue;
            }
            for (byte[] p : prev) {
                ByteBuffer pk = ByteBuffer.wrap(p);
                if (pk.equals(key)) {
                    selfReached = true;
                }
                if (seen.add(pk)) {
                    work.add(p);
                    reached.add(p);
                }
            }
        }
        if (selfReached) {
            reached.add(target);
        }
        return new Predecessors(markers, immediate, sortedVisible(st, scope, reached, limit));
    }
}
