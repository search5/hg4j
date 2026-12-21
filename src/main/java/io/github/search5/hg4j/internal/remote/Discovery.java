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

import io.github.search5.hg4j.errors.HgErrorKind;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Finds the changesets that the local repository and a remote have in common.
 *
 * <p>What the remote knows is closed towards ancestors: an ancestor of a known changeset is known, and a descendant of an
 * unknown changeset is unknown. The modern algorithm therefore grows two sets from the answers of {@code known} and repeatedly
 * asks about a sample of about 200 changesets that are still undecided. Servers without {@code getbundle} are probed with the
 * legacy {@code branches} and {@code between} commands.
 *
 * @implNote The state is two bits per revision (a known set and an unknown set), so memory is proportional to the number of
 *     revisions in the {@link Graph}. Both algorithms stop with a {@code TRANSPORT} error after 2000 round trips, so a remote
 *     that never converges cannot keep the client looping. The watchdog is checked before every round trip.
 */
final class Discovery {
    static final int SAMPLE = 200;
    /** Upper bound on the discovery round trips; prevents looping forever against a remote that does not converge. */
    private static final int MAX_ROUNDS = 2000;

    private Discovery() {}

    /** Result of the modern algorithm: the heads of the common changesets and how many changesets are known to the remote. */
    record Common(List<byte[]> heads, int knownCount) {}

    /** Returns the sample for the first {@code known} question: the heads of the graph, thinned out evenly if there are more than 200. */
    static List<byte[]> initialSample(Graph g) {
        int n = g.size();
        BitSet hasChild = new BitSet(n);
        for (int r = 0; r < n; r++) {
            if (g.p1(r) >= 0) {
                hasChild.set(g.p1(r));
            }
            if (g.p2(r) >= 0) {
                hasChild.set(g.p2(r));
            }
        }
        List<Integer> heads = new ArrayList<>();
        for (int r = 0; r < n; r++) {
            if (!hasChild.get(r)) {
                heads.add(r);
            }
        }
        return nodesOf(g, evenly(heads, SAMPLE));
    }

    private static List<Integer> evenly(List<Integer> all, int limit) {
        if (all.size() <= limit) {
            return all;
        }
        List<Integer> out = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            out.add(all.get((int) ((long) i * (all.size() - 1) / (limit - 1))));
        }
        return out;
    }

    private static List<byte[]> nodesOf(Graph g, List<Integer> revs) {
        List<byte[]> out = new ArrayList<>(revs.size());
        for (int r : revs) {
            out.add(g.node(r));
        }
        return out;
    }

    /**
     * Finds the common changesets with the {@code known} command.
     *
     * @param g the local graph, including virtual changesets
     * @param wc wire client of the connection
     * @param wd watchdog checked before each round trip
     * @param firstSample the sample used for the first question
     * @param firstFlags the answer to the first question
     * @param remoteHeads remote heads; those present in the graph count as known to the remote
     * @return the common heads and the number of known changesets
     * @throws IOException on a transport failure, or {@code TRANSPORT} if discovery does not converge
     */
    static Common modern(Graph g, WireClient wc, Watchdog wd, List<byte[]> firstSample, boolean[] firstFlags,
            List<byte[]> remoteHeads) throws IOException {
        int n = g.size();
        BitSet known = new BitSet(n);
        BitSet unknown = new BitSet(n);
        for (int i = 0; i < firstSample.size(); i++) {
            mark(g, known, unknown, firstSample.get(i), firstFlags[i]);
        }
        for (byte[] h : remoteHeads) {
            int r = g.find(h);
            if (r >= 0) {
                known.set(r);
            }
        }
        for (int round = 0; ; round++) {
            propagate(g, known, unknown);
            List<Integer> undecided = undecided(g, known, unknown);
            if (undecided.isEmpty()) {
                break;
            }
            if (round >= MAX_ROUNDS) {
                throw new RemoteException(HgErrorKind.TRANSPORT, "discovery did not converge");
            }
            wd.check();
            List<Integer> pick = pick(g, undecided);
            List<byte[]> nodes = nodesOf(g, pick);
            boolean[] flags = wc.known(nodes);
            for (int i = 0; i < nodes.size(); i++) {
                mark(g, known, unknown, nodes.get(i), flags[i]);
            }
        }
        BitSet hasKnownChild = new BitSet(n);
        for (int r = known.nextSetBit(0); r >= 0; r = known.nextSetBit(r + 1)) {
            if (g.p1(r) >= 0) {
                hasKnownChild.set(g.p1(r));
            }
            if (g.p2(r) >= 0) {
                hasKnownChild.set(g.p2(r));
            }
        }
        List<byte[]> heads = new ArrayList<>();
        for (int r = known.nextSetBit(0); r >= 0; r = known.nextSetBit(r + 1)) {
            if (!hasKnownChild.get(r)) {
                heads.add(g.node(r));
            }
        }
        return new Common(heads, known.cardinality());
    }

    private static void mark(Graph g, BitSet known, BitSet unknown, byte[] node, boolean isKnown) {
        int r = g.find(node);
        if (r >= 0) {
            (isKnown ? known : unknown).set(r);
        }
    }

    private static void propagate(Graph g, BitSet known, BitSet unknown) {
        int n = g.size();
        for (int r = n - 1; r >= 0; r--) {
            if (known.get(r)) {
                if (g.p1(r) >= 0) {
                    known.set(g.p1(r));
                }
                if (g.p2(r) >= 0) {
                    known.set(g.p2(r));
                }
            }
        }
        for (int r = 0; r < n; r++) {
            if (!unknown.get(r) && (g.p1(r) >= 0 && unknown.get(g.p1(r)) || g.p2(r) >= 0 && unknown.get(g.p2(r)))) {
                unknown.set(r);
            }
        }
    }

    private static List<Integer> undecided(Graph g, BitSet known, BitSet unknown) {
        List<Integer> out = new ArrayList<>();
        for (int r = 0; r < g.size(); r++) {
            if (!known.get(r) && !unknown.get(r)) {
                out.add(r);
            }
        }
        return out;
    }

    private static List<Integer> pick(Graph g, List<Integer> undecided) {
        BitSet in = new BitSet(g.size());
        undecided.forEach(in::set);
        BitSet hasChild = new BitSet(g.size());
        for (int r : undecided) {
            if (g.p1(r) >= 0 && in.get(g.p1(r))) {
                hasChild.set(g.p1(r));
            }
            if (g.p2(r) >= 0 && in.get(g.p2(r))) {
                hasChild.set(g.p2(r));
            }
        }
        LinkedHashSet<Integer> out = new LinkedHashSet<>();
        List<Integer> heads = new ArrayList<>();
        for (int r : undecided) {
            if (!hasChild.get(r)) {
                heads.add(r);
            }
        }
        out.addAll(evenly(heads, SAMPLE / 2));
        out.addAll(evenly(undecided, SAMPLE - out.size()));
        return new ArrayList<>(out).subList(0, Math.min(SAMPLE, out.size()));
    }

    // ---- legacy servers ----

    /** Result of the legacy algorithm: the edge changesets the remote knows ({@code bases}) and the first changesets to receive ({@code roots}). */
    record Classic(List<byte[]> bases, List<byte[]> roots) {}

    /**
     * Finds the common changesets with the legacy {@code branches} and {@code between} commands, for servers without
     * {@code getbundle}.
     *
     * @param g the local graph
     * @param wc wire client of the connection
     * @param wd watchdog checked before each round trip
     * @param remoteHeads remote heads
     * @return the bases and roots; an empty local graph yields the null node as the only root
     * @throws IOException on a transport failure, or {@code TRANSPORT} if discovery does not converge
     * @implNote Unknown heads are queried in batches of ten. A segment whose top is unknown and whose bottom is local is then
     *     bisected with {@code between}, which samples nodes at distance 1, 2, 4, ... from the top.
     */
    static Classic classic(Graph g, WireClient wc, Watchdog wd, List<byte[]> remoteHeads) throws IOException {
        Set<ByteBuffer> bases = new LinkedHashSet<>();
        Set<ByteBuffer> roots = new LinkedHashSet<>();
        List<byte[]> queue = new ArrayList<>();
        for (byte[] h : remoteHeads) {
            if (g.find(h) < 0) {
                queue.add(h);
            } else {
                bases.add(ByteBuffer.wrap(h));
            }
        }
        if (queue.isEmpty()) {
            return new Classic(unwrap(bases), List.of());
        }
        if (g.size() == 0) {
            return new Classic(List.of(), List.of(new byte[20]));
        }
        Set<ByteBuffer> seen = new LinkedHashSet<>();
        List<byte[][]> pending = new ArrayList<>(); // segments whose top is unknown and whose bottom is known
        int guard = 0;
        while (!queue.isEmpty()) {
            wd.check();
            if (++guard > MAX_ROUNDS) {
                throw new RemoteException(HgErrorKind.TRANSPORT, "discovery did not converge");
            }
            List<byte[]> batch = new ArrayList<>();
            while (!queue.isEmpty() && batch.size() < 10) {
                byte[] n = queue.remove(0);
                if (seen.add(ByteBuffer.wrap(n))) {
                    batch.add(n);
                }
            }
            if (batch.isEmpty()) {
                continue;
            }
            for (WireClient.Branch b : wc.branches(batch)) {
                if (g.find(b.ancestor()) >= 0) {
                    pending.add(new byte[][] {b.node(), b.ancestor()});
                    continue;
                }
                boolean rooted = true;
                for (byte[] p : new byte[][] {b.p1(), b.p2()}) {
                    if (Graph.isNull(p)) {
                        continue;
                    }
                    rooted = false;
                    if (g.find(p) >= 0) {
                        bases.add(ByteBuffer.wrap(p));
                        roots.add(ByteBuffer.wrap(b.ancestor()));
                    } else {
                        queue.add(p);
                    }
                }
                if (rooted) {
                    roots.add(ByteBuffer.wrap(b.ancestor()));
                }
            }
        }
        for (byte[][] seg : pending) {
            bisect(g, wc, wd, seg[0], seg[1], bases, roots);
        }
        return new Classic(unwrap(bases), unwrap(roots));
    }

    private static void bisect(Graph g, WireClient wc, Watchdog wd, byte[] topNode, byte[] bottomNode, Set<ByteBuffer> bases,
            Set<ByteBuffer> roots) throws IOException {
        byte[] top = topNode;
        byte[] bottom = bottomNode;
        for (int i = 0; i < MAX_ROUNDS; i++) {
            wd.check();
            List<byte[]> samples = wc.between(List.<byte[][]>of(new byte[][] {top, bottom})).get(0);
            if (samples.isEmpty()) {
                bases.add(ByteBuffer.wrap(bottom));
                roots.add(ByteBuffer.wrap(top));
                return;
            }
            byte[] prev = top;
            byte[] found = null;
            for (byte[] s : samples) {
                if (g.find(s) >= 0) {
                    found = s;
                    break;
                }
                prev = s;
            }
            if (found == null) {
                top = prev;
            } else {
                top = prev;
                bottom = found;
            }
        }
        throw new RemoteException(HgErrorKind.TRANSPORT, "discovery did not converge");
    }

    private static List<byte[]> unwrap(Set<ByteBuffer> s) {
        List<byte[]> out = new ArrayList<>();
        for (ByteBuffer b : s) {
            out.add(b.array());
        }
        return out;
    }
}
