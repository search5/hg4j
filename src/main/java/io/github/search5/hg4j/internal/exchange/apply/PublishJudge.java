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

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.internal.query.TopicHeads;
import io.github.search5.hg4j.server.Decision;
import io.github.search5.hg4j.server.PublishPolicy;
import io.github.search5.hg4j.server.PublishSummary;
import io.github.search5.hg4j.server.RequestContext;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * The checks of a push that makes drafts public on a server that does not publish: the built-in refusal
 * when the heads without a topic grow, and the application's {@link PublishPolicy}.
 *
 * @implNote One pass over the changesets builds the data, and the heads are computed three times with {@link TopicHeads}: after
 *     the changegroups and before the phases move (B), with the moved changesets public (A), and at the start of the
 *     transaction (to find the new heads). Memory is proportional to the number of changesets.
 */
final class PublishJudge {
    private static final HexFormat HEX = HexFormat.of();
    /** The most new heads named in the refusal text. */
    private static final int MAX_NAMED = 100;

    private final ChangeApplier a;
    private final PushLogic pl;

    PublishJudge(ChangeApplier a, PushLogic pl) {
        this.a = a;
        this.pl = pl;
    }

    /**
     * Judges the request.
     *
     * @param after the phase of every revision once the request is applied
     * @param builtIn whether the built-in check is on
     * @param policy the application's callback, or {@code null}
     * @param ctx the request
     * @param viaHeads whether a {@code phase-heads} part publishes
     * @param viaKey whether a pushkey publishes
     * @return a refusal text, or {@code null} to go on
     */
    @Nullable String judge(byte[] after, boolean builtIn, @Nullable PublishPolicy policy, RequestContext ctx, boolean viaHeads,
            boolean viaKey) throws IOException {
        Dag dag = a.ctx.dag;
        int n = dag.count();
        int old = dag.oldCount();
        byte[] before = new byte[n];
        System.arraycopy(a.ctx.phases, 0, before, 0, old);
        java.util.Arrays.fill(before, old, n, (byte) 1); // a non-publishing server: new changesets are draft until the phases move
        BitSet moved = new BitSet(n);
        for (int r = 0; r < n; r++) {
            if (before[r] == 1 && after[r] == 0 && pl.served(r)) {
                moved.set(r);
            }
        }
        if (moved.isEmpty() || !builtIn && policy == null) {
            return null;
        }
        TopicHeads.Data d = data(n, old, before, moved);
        byte[] afterM = before.clone();
        for (int r = moved.nextSetBit(0); r >= 0; r = moved.nextSetBit(r + 1)) {
            afterM[r] = 0;
        }
        Map<String, int[]> headsB = unnamed(TopicHeads.groups(d, before, 0));
        Map<String, int[]> headsA = unnamed(TopicHeads.groups(d, afterM, 0));
        BitSet startMembers = (BitSet) d.members().clone();
        startMembers.clear(old, n);
        Map<String, int[]> headsStart = unnamed(TopicHeads.groups(d.withMembers(startMembers), before, 0));
        TreeMap<Integer, PublishSummary.BranchChange> byFirst = new TreeMap<>();
        Map<String, List<Integer>> movedBy = new TreeMap<>();
        for (int r = moved.nextSetBit(0); r >= 0; r = moved.nextSetBit(r + 1)) {
            movedBy.computeIfAbsent(branchOf(d, r), k -> new ArrayList<>()).add(r);
        }
        String refusedBranch = null;
        int refusedFirst = Integer.MAX_VALUE;
        List<Integer> refusedNew = List.of();
        for (Map.Entry<String, List<Integer>> e : movedBy.entrySet()) {
            String b = e.getKey();
            int[] hb = headsB.getOrDefault(b, new int[0]);
            int[] ha = headsA.getOrDefault(b, new int[0]);
            int[] hs = headsStart.getOrDefault(b, new int[0]);
            List<Integer> fresh = new ArrayList<>();
            for (int h : ha) {
                if (java.util.Arrays.binarySearch(hs, h) < 0) {
                    fresh.add(h);
                }
            }
            if (fresh.isEmpty() && ha.length > hb.length) {
                for (int h : ha) {
                    if (java.util.Arrays.binarySearch(hb, h) < 0) {
                        fresh.add(h);
                    }
                }
            }
            if (builtIn && ha.length > hb.length) {
                int first = fresh.isEmpty() ? Integer.MAX_VALUE : fresh.get(0);
                if (first < refusedFirst || refusedBranch == null) {
                    refusedBranch = b;
                    refusedFirst = first;
                    refusedNew = fresh;
                }
            }
            List<NodeId> movedIds = new ArrayList<>();
            for (int r : e.getValue()) {
                movedIds.add(NodeId.fromBytes(dag.node(r)));
            }
            List<NodeId> freshIds = new ArrayList<>();
            for (int r : fresh) {
                freshIds.add(NodeId.fromBytes(dag.node(r)));
            }
            byFirst.put(e.getValue().get(0), new PublishSummary.BranchChange(b, movedIds, hb.length, ha.length, freshIds));
        }
        if (refusedBranch != null) {
            StringBuilder sb = new StringBuilder("push creates new heads on branch '").append(refusedBranch).append("':");
            int shown = 0;
            for (int r : refusedNew) {
                if (shown++ == MAX_NAMED) {
                    break;
                }
                sb.append(' ').append(HEX.formatHex(dag.node(r), 0, 6));
            }
            return sb.toString();
        }
        if (policy != null) {
            Decision dec = policy.checkPublish(new PublishSummary(List.copyOf(byFirst.values()), viaHeads, viaKey), ctx);
            if (!dec.allowed()) {
                return dec.reason() == null ? "publishing refused" : dec.reason();
            }
        }
        return null;
    }

    private static String branchOf(TopicHeads.Data d, int r) {
        return new String(d.branchBytes(r), StandardCharsets.UTF_8);
    }

    private static Map<String, int[]> unnamed(List<TopicHeads.Group> groups) {
        Map<String, int[]> out = new TreeMap<>();
        for (TopicHeads.Group g : groups) {
            if (g.topic() == null) {
                out.put(new String(g.branch(), StandardCharsets.UTF_8), g.heads());
            }
        }
        return out;
    }

    /** Builds the grouping data of the old and new changesets: shown, not secret, not obsolete unless a head. */
    private TopicHeads.Data data(int n, int old, byte[] before, BitSet moved) throws IOException {
        Dag dag = a.ctx.dag;
        int[] p1 = new int[n];
        int[] p2 = new int[n];
        BitSet shown = new BitSet(n);
        BitSet obs = new BitSet(n);
        for (int r = 0; r < n; r++) {
            p1[r] = dag.p1(r);
            p2[r] = dag.p2(r);
            if (pl.served(r) && before[r] < 2) {
                shown.set(r);
                if (r < old && a.ctx.st.isObsolete(r)) {
                    obs.set(r);
                }
            }
        }
        BitSet member = TopicHeads.members(n, p1, p2, shown, obs);
        byte[][] branch = new byte[n][];
        byte[][] topic = new byte[n][];
        io.github.search5.hg4j.internal.revlog.Revlog.TextCache cache = new io.github.search5.hg4j.internal.revlog.Revlog.TextCache(1, 0);
        try {
            for (int r = 0; r < n; r++) {
                if (!member.get(r) && !moved.get(r)) {
                    continue;
                }
                byte[][] bt = r >= old ? pl.newBranchAndTopic(r)
                        : TopicHeads.branchAndTopic(a.ctx.st.changelog().readHead(r, cache).extra());
                branch[r] = bt[0];
                topic[r] = bt[1];
            }
        } finally {
            cache.close();
        }
        return new TopicHeads.Data(n, p1, p2, before, member, branch, topic);
    }
}
