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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Builds the content of the {@code .hg_archival.txt} metadata file for an archive.
 *
 * <p>Only changesets and global tags visible in the current query scope (secret changesets only when the query includes them)
 * are considered.
 */
public final class ArchiveMeta {
    private ArchiveMeta() {}

    /**
     * Renders the metadata file for one changeset.
     *
     * <p>If the changeset carries a non-local tag other than {@code tip}, the file lists {@code tag:} lines; otherwise it lists
     * {@code latesttag:}, {@code latesttagdistance:} and {@code changessincelatesttag:}.
     *
     * @param q query context
     * @param rev revision number of the archived changeset
     * @return UTF-8 bytes of the file
     * @throws IOException if the repository cannot be read
     * @implNote The {@code repo:} line is the node of the first visible changeset in this scope, which is not necessarily
     *     revision 0. Tag names at one changeset are sorted by unsigned UTF-8 bytes. When no changeset is visible, {@code repo:}
     *     is forty zeros.
     */
    public static byte[] text(Query q, int rev) throws IOException {
        RepoState st = q.state();
        HexFormat hex = HexFormat.of();
        StringBuilder sb = new StringBuilder();
        int[] visible = st.visibleRevs(q.scope());
        String repo = visible.length == 0 ? "0".repeat(40) : hex.formatHex(st.revlog().node(visible[0]));
        Query.Info info = q.info(rev);
        sb.append("repo: ").append(repo).append('\n');
        sb.append("node: ").append(hex.formatHex(info.node())).append('\n');
        sb.append("branch: ").append(info.branch()).append('\n');
        Map<Integer, List<String>> tagsAt = new HashMap<>();
        for (Query.TagEntry t : q.tags()) {
            if (!t.local() && !t.name().equals("tip") && t.rev() >= 0) {
                tagsAt.computeIfAbsent(t.rev(), k -> new ArrayList<>()).add(t.name());
            }
        }
        for (List<String> names : tagsAt.values()) {
            names.sort(Comparator.comparing((String s) -> s.getBytes(StandardCharsets.UTF_8), Arrays::compareUnsigned));
        }
        List<String> own = tagsAt.get(rev);
        if (own != null) {
            for (String n : own) {
                sb.append("tag: ").append(n).append('\n');
            }
            return sb.toString().getBytes(StandardCharsets.UTF_8);
        }
        // Walk ancestors in revision order, tracking the latest-tag changeset T and the distance N for each.
        var cl = st.revlog();
        BitSet anc = Query.ancestors(cl, rev);
        int[] tag = new int[rev + 1];
        int[] dist = new int[rev + 1];
        for (int r = anc.nextSetBit(0); r >= 0; r = anc.nextSetBit(r + 1)) {
            if (tagsAt.containsKey(r)) {
                tag[r] = r;
                dist[r] = 0;
                continue;
            }
            int p1 = cl.p1(r);
            int p2 = cl.p2(r);
            if (p1 < 0 && p2 < 0) {
                tag[r] = -1;
                dist[r] = 1;
            } else if (p1 >= 0 && p2 < 0 || p1 < 0) {
                int p = p1 >= 0 ? p1 : p2;
                tag[r] = tag[p];
                dist[r] = dist[p] + 1;
            } else if (tag[p1] == tag[p2]) {
                tag[r] = tag[p1];
                dist[r] = Math.max(dist[p1], dist[p2]) + 1;
            } else {
                // Parents disagree on T: prefer the parent whose T has fewer changesets since it (counted from this changeset's
                // ancestors, not the parent's), then the later T time, then p1. N is not compared.
                int c1 = since(cl, r, tag[p1]);
                int c2 = since(cl, r, tag[p2]);
                int pick;
                if (c1 != c2) {
                    pick = c1 < c2 ? p1 : p2;
                } else {
                    long t1 = tag[p1] < 0 ? 0 : q.info(tag[p1]).time();
                    long t2 = tag[p2] < 0 ? 0 : q.info(tag[p2]).time();
                    pick = t2 > t1 ? p2 : p1;
                }
                tag[r] = tag[pick];
                dist[r] = dist[pick] + 1;
            }
        }
        int t = tag[rev];
        if (t < 0) {
            sb.append("latesttag: null\n");
        } else {
            for (String n : tagsAt.get(t)) {
                sb.append("latesttag: ").append(n).append('\n');
            }
        }
        sb.append("latesttagdistance: ").append(dist[rev]).append('\n');
        sb.append("changessincelatesttag: ").append(since(cl, rev, t)).append('\n');
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Counts ancestors of {@code p} (inclusive) that are not ancestors of {@code t} (inclusive); all of them if {@code t < 0}. */
    private static int since(io.github.search5.hg4j.internal.revlog.Revlog cl, int p, int t) {
        BitSet a = Query.ancestors(cl, p);
        if (t >= 0) {
            a.andNot(Query.ancestors(cl, t));
        }
        return a.cardinality();
    }
}
