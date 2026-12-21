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

import io.github.search5.hg4j.internal.format.ExtraEntry;
import io.github.search5.hg4j.internal.revlog.Revlog;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Groups the changesets a server shows into "topic" groups and finds the head of each group.
 *
 * <p>A member is a changeset that is shown (not secret, not hidden) and not obsolete, or obsolete but a head of the shown set.
 * The group of a member is (branch, topic) when the member is draft and its {@code topic} extra is not empty, and (branch, no
 * name) otherwise. The heads of a group are its members with no descendant in the same group (a descendant may be reached
 * through changesets of other groups). Groups are ordered by their smallest member revision.
 *
 * @apiNote The server reads only the {@code branch} and {@code topic} keys of a changeset's extra and never checks a topic name.
 */
public final class TopicHeads {
    private TopicHeads() {}

    /** The data the grouping needs; arrays are indexed by revision number and are not copied. */
    public static final class Data {
        final int n;
        final int[] p1;
        final int[] p2;
        final byte[] phase;
        final BitSet member;
        final byte[][] branch;
        final byte[][] topic;

        /**
         * Creates the data.
         *
         * @param n number of revisions
         * @param p1 first parent per revision, -1 for none
         * @param p2 second parent per revision, -1 for none
         * @param phase phase per revision (0 public, 1 draft, 2 and above not shown)
         * @param member the revisions that are members (see the type)
         * @param branch branch name bytes per member; {@code null} for a non-member
         * @param topic topic name bytes per member; {@code null} for none
         */
        public Data(int n, int[] p1, int[] p2, byte[] phase, BitSet member, byte[][] branch, byte[][] topic) {
            this.n = n;
            this.p1 = p1;
            this.p2 = p2;
            this.phase = phase;
            this.member = member;
            this.branch = branch;
            this.topic = topic;
        }

        /**
         * Returns the phase per revision the data was read with.
         *
         * @return the phases; not a copy
         */
        public byte[] phase() {
            return phase;
        }

        /**
         * Returns the members.
         *
         * @return the members; not a copy
         */
        public BitSet members() {
            return member;
        }

        /**
         * Returns the same data with other members.
         *
         * @param members the new members
         * @return the data
         */
        public Data withMembers(BitSet members) {
            return new Data(n, p1, p2, phase, members, branch, topic);
        }

        /**
         * Returns the branch name bytes of a revision whose branch was read.
         *
         * @param rev the revision
         * @return the bytes
         */
        public byte[] branchBytes(int rev) {
            return branch[rev];
        }
    }

    /**
     * One group.
     *
     * @param branch the branch name bytes
     * @param topic the topic name bytes, or {@code null} for the group without a name
     * @param firstMember the smallest revision of the group's members
     * @param heads the heads, revision numbers ascending
     */
    public record Group(byte[] branch, byte @Nullable [] topic, int firstMember, int[] heads) {}

    /** The collecting stopped because the number of heads and lines passed the limit. */
    public static final class LimitExceeded extends RuntimeException {
        private static final long serialVersionUID = 1L;

        LimitExceeded() {
            super("too many topic entries", null, false, false);
        }
    }

    /**
     * Finds the members: shown, and not obsolete unless it is a head of the shown set.
     *
     * @param n number of revisions
     * @param p1 first parents
     * @param p2 second parents
     * @param shown the shown revisions (not secret, not hidden)
     * @param obsolete the obsolete revisions
     * @return the members
     */
    public static BitSet members(int n, int[] p1, int[] p2, BitSet shown, BitSet obsolete) {
        BitSet hasShownChild = new BitSet(n);
        for (int r = shown.nextSetBit(0); r >= 0 && r < n; r = shown.nextSetBit(r + 1)) {
            if (p1[r] >= 0) {
                hasShownChild.set(p1[r]);
            }
            if (p2[r] >= 0) {
                hasShownChild.set(p2[r]);
            }
        }
        BitSet out = new BitSet(n);
        for (int r = shown.nextSetBit(0); r >= 0 && r < n; r = shown.nextSetBit(r + 1)) {
            if (!obsolete.get(r) || !hasShownChild.get(r)) {
                out.set(r);
            }
        }
        return out;
    }

    /**
     * Reads the grouping data of a repository state.
     *
     * @param st the state
     * @return the data
     * @throws IOException if a changeset cannot be read
     */
    public static Data of(RepoState st) throws IOException {
        Revlog cl = st.revlog();
        int n = cl.count();
        int[] p1 = new int[n];
        int[] p2 = new int[n];
        BitSet shown = new BitSet(n);
        BitSet obs = new BitSet(n);
        for (int r = 0; r < n; r++) {
            p1[r] = cl.p1(r);
            p2[r] = cl.p2(r);
            if (st.isServed(r)) {
                shown.set(r);
                if (st.isObsolete(r)) {
                    obs.set(r);
                }
            }
        }
        BitSet member = members(n, p1, p2, shown, obs);
        byte[][] branch = new byte[n][];
        byte[][] topic = new byte[n][];
        Revlog.TextCache cache = new Revlog.TextCache(1, 0);
        try {
            for (int r = member.nextSetBit(0); r >= 0 && r < n; r = member.nextSetBit(r + 1)) {
                byte[][] bt = branchAndTopic(st.changelog().readHead(r, cache).extra());
                branch[r] = bt[0];
                topic[r] = bt[1];
            }
        } finally {
            cache.close();
        }
        return new Data(n, p1, p2, st.phases(), member, branch, topic);
    }

    /**
     * Picks the {@code branch} and {@code topic} values out of an extra.
     *
     * @param extra the extra entries
     * @return a pair: the branch bytes ({@code default} when the extra has none) and the topic bytes ({@code null} when there is none)
     */
    public static byte[][] branchAndTopic(List<ExtraEntry> extra) {
        byte[] b = "default".getBytes(StandardCharsets.US_ASCII);
        byte[] t = null;
        for (ExtraEntry e : extra) {
            String k = new String(e.key(), StandardCharsets.ISO_8859_1);
            if (k.equals("branch")) {
                b = e.value();
            } else if (k.equals("topic")) {
                t = e.value();
            }
        }
        return new byte[][] {b, t};
    }

    private record Key(String branch, String topic) {}

    /**
     * Builds the groups.
     *
     * @param d the data
     * @param phase the phase per revision to group by; usually {@code d.phase}
     * @param maxEntries the largest sum of group lines and heads; 0 or less for no limit
     * @return the groups ordered by their first member
     * @throws LimitExceeded as soon as the sum passes {@code maxEntries}
     */
    public static List<Group> groups(Data d, byte[] phase, long maxEntries) {
        int n = d.n;
        int[] gid = new int[n];
        Arrays.fill(gid, -1);
        Map<Key, Integer> ids = new HashMap<>();
        List<byte[]> gBranch = new ArrayList<>();
        List<byte[]> gTopic = new ArrayList<>();
        List<Integer> gFirst = new ArrayList<>();
        for (int r = d.member.nextSetBit(0); r >= 0 && r < n; r = d.member.nextSetBit(r + 1)) {
            byte[] t = d.topic[r];
            boolean named = phase[r] == 1 && t != null && t.length > 0;
            Key k = new Key(new String(d.branch[r], StandardCharsets.ISO_8859_1),
                    named ? new String(t, StandardCharsets.ISO_8859_1) : null);
            Integer id = ids.get(k);
            if (id == null) {
                id = ids.size();
                ids.put(k, id);
                gBranch.add(d.branch[r]);
                gTopic.add(named ? t : null);
                gFirst.add(r);
            }
            gid[r] = id;
        }
        int g = ids.size();
        boolean[] isTopic = new boolean[g];
        for (int i = 0; i < g; i++) {
            isTopic[i] = gTopic.get(i) != null;
        }
        List<List<Integer>> heads = new ArrayList<>(Collections.nCopies(g, (List<Integer>) null));
        int[][] strict = new int[n][];
        long entries = 0;
        for (int r = n - 1; r >= 0; r--) {
            int[] below = strict[r];
            strict[r] = null;
            int id = gid[r];
            int[] up = below;
            if (id >= 0 && (below == null || Arrays.binarySearch(below, id) < 0)) {
                if (heads.get(id) == null) {
                    heads.set(id, new ArrayList<>());
                    entries++;
                }
                heads.get(id).add(r);
                entries++;
                if (maxEntries > 0 && entries > maxEntries) {
                    throw new LimitExceeded();
                }
                up = insert(below, id);
            }
            if (up == null) {
                continue;
            }
            int[] parents = {d.p1[r], d.p2[r]};
            for (int p : parents) {
                if (p < 0) {
                    continue;
                }
                // a topic group has only draft members, so a public changeset cannot lie between two of them
                int[] u = phase[p] == 0 ? withoutTopics(up, isTopic) : up;
                strict[p] = union(strict[p], u);
            }
        }
        List<Group> out = new ArrayList<>();
        for (int i = 0; i < g; i++) {
            List<Integer> hs = heads.get(i);
            if (hs == null) {
                continue; // cannot happen: the first member of a group is a head or has a descendant in it
            }
            int[] arr = new int[hs.size()];
            for (int j = 0; j < arr.length; j++) {
                arr[j] = hs.get(hs.size() - 1 - j); // collected descending
            }
            out.add(new Group(gBranch.get(i), gTopic.get(i), gFirst.get(i), arr));
        }
        return out;
    }

    private static int[] insert(int @Nullable [] set, int v) {
        if (set == null) {
            return new int[] {v};
        }
        int pos = Arrays.binarySearch(set, v);
        if (pos >= 0) {
            return set;
        }
        pos = -pos - 1;
        int[] out = new int[set.length + 1];
        System.arraycopy(set, 0, out, 0, pos);
        out[pos] = v;
        System.arraycopy(set, pos, out, pos + 1, set.length - pos);
        return out;
    }

    private static int @Nullable [] withoutTopics(int[] set, boolean[] isTopic) {
        int keep = 0;
        for (int v : set) {
            if (!isTopic[v]) {
                keep++;
            }
        }
        if (keep == set.length) {
            return set;
        }
        if (keep == 0) {
            return null;
        }
        int[] out = new int[keep];
        int i = 0;
        for (int v : set) {
            if (!isTopic[v]) {
                out[i++] = v;
            }
        }
        return out;
    }

    private static int @Nullable [] union(int @Nullable [] a, int @Nullable [] b) {
        if (b == null || a == b) {
            return a;
        }
        if (a == null) {
            return b;
        }
        if (Arrays.equals(a, b)) {
            return a;
        }
        int[] out = new int[a.length + b.length];
        int i = 0;
        int j = 0;
        int k = 0;
        while (i < a.length || j < b.length) {
            int v;
            if (j >= b.length || i < a.length && a[i] < b[j]) {
                v = a[i++];
            } else if (i >= a.length || b[j] < a[i]) {
                v = b[j++];
            } else {
                v = a[i];
                i++;
                j++;
            }
            out[k++] = v;
        }
        return k == out.length ? out : Arrays.copyOf(out, k);
    }

    /**
     * Encodes a name for a {@code branchmaptns} line: every byte except {@code A-Za-z0-9-._~} and {@code /} as {@code %XX} (upper
     * case hex). A {@code /} that touches another {@code /} or the start or end of the name is encoded too ({@code %2F}), so
     * that the {@code //} between branch and topic is the only one in a line.
     *
     * @param name the name bytes
     * @return the encoded text
     */
    public static String encodeName(byte[] name) {
        StringBuilder sb = new StringBuilder(name.length + 8);
        for (int i = 0; i < name.length; i++) {
            int c = name[i] & 0xff;
            boolean plain = c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '.' || c == '_'
                    || c == '~';
            if (c == '/') {
                boolean edge = i == 0 || i == name.length - 1 || name[i - 1] == '/' || name[i + 1] == '/';
                plain = !edge;
            }
            if (plain) {
                sb.append((char) c);
            } else {
                sb.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                        .append(Character.toUpperCase(Character.forDigit(c & 15, 16)));
            }
        }
        return sb.toString();
    }
}
