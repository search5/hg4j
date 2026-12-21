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
package io.github.search5.hg4j.internal.changelog;

import io.github.search5.hg4j.internal.format.ChangesetCodec;
import io.github.search5.hg4j.internal.format.ChangesetData;
import io.github.search5.hg4j.internal.format.ExtraEntry;
import io.github.search5.hg4j.internal.revlog.Revlog;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Parses changelog entries and computes heads and branch heads without any cache. The {@code .hg/cache} directory is neither
 * read nor written; everything is computed from the repository data itself. Topological heads look only at the parents in
 * the revlog index; branch heads read the {@code extra} field of each changeset once.
 *
 * @implNote Thread safety is that of the wrapped {@link Revlog}; this class holds no other state. Heap use of
 *     {@link #branchHeads()} is proportional to the number of revisions (candidate sets plus one {@code BitSet}); changesets
 *     are parsed only as far as the header ({@code extra} included) and not kept.
 */
public final class Changelog {
    private final Revlog revlog;

    /**
     * Wraps a changelog revlog.
     *
     * @param revlog the changelog revlog
     */
    public Changelog(Revlog revlog) {
        this.revlog = revlog;
    }

    /**
     * Returns the wrapped revlog.
     *
     * @return the changelog revlog
     */
    public Revlog revlog() {
        return revlog;
    }

    /**
     * Reads and fully parses one changeset.
     *
     * @param rev revision number
     * @return the parsed changeset
     * @throws IOException when the revision cannot be read or parsed
     */
    public ChangesetData read(int rev) throws IOException {
        return ChangesetCodec.parse(revlog.rawText(rev));
    }

    /**
     * Parses only the header of a changeset, up to and including {@code extra}; the changed files and the description are left
     * empty. Meant for scans that only look at branch and close markers.
     *
     * @param rev revision number
     * @return the partly parsed changeset
     * @throws IOException when the revision cannot be read or parsed
     */
    public ChangesetData readHead(int rev) throws IOException {
        return ChangesetCodec.parseHead(revlog.rawText(rev));
    }

    /**
     * Same as {@link #readHead(int)} but reuses the data channel kept in a cache, so the data file is not opened and closed
     * for every revision.
     *
     * @param rev revision number
     * @param cache text cache; it is used by one thread only
     * @return the partly parsed changeset
     * @throws IOException when the revision cannot be read or parsed
     * @apiNote A changelog stores each revision as a full text, so there is nothing to cache besides the channel; use
     *     {@code new TextCache(1, 0)}.
     */
    public ChangesetData readHead(int rev, Revlog.TextCache cache) throws IOException {
        return ChangesetCodec.parseHead(revlog.rawTextCached(rev, cache));
    }

    /**
     * Returns the branch name of a changeset.
     *
     * @param d a parsed changeset (at least up to {@code extra})
     * @return the {@code branch} value of {@code extra} decoded as UTF-8, or {@code default} when absent
     */
    public static String branchOf(ChangesetData d) {
        for (ExtraEntry e : d.extra()) {
            if (Arrays.equals(e.key(), "branch".getBytes(StandardCharsets.US_ASCII))) {
                return new String(e.value(), StandardCharsets.UTF_8);
            }
        }
        return "default";
    }

    /**
     * Tells whether a changeset closes its branch.
     *
     * @param d a parsed changeset (at least up to {@code extra})
     * @return {@code true} when {@code extra} has a {@code close} key (normally {@code close:1}; the value is not checked)
     */
    public static boolean closes(ChangesetData d) {
        for (ExtraEntry e : d.extra()) {
            if (Arrays.equals(e.key(), "close".getBytes(StandardCharsets.US_ASCII))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Finds the topological heads: revisions without children, using only the parents in the index.
     *
     * @return head revision numbers in ascending order
     */
    public int[] heads() {
        int n = revlog.count();
        BitSet hasChild = new BitSet(n);
        for (int r = 0; r < n; r++) {
            int p1 = revlog.p1(r);
            int p2 = revlog.p2(r);
            if (p1 >= 0 && p1 < r) {
                hasChild.set(p1);
            }
            if (p2 >= 0 && p2 < r) {
                hasChild.set(p2);
            }
        }
        return java.util.stream.IntStream.range(0, n).filter(r -> !hasChild.get(r)).toArray();
    }

    /**
     * Heads of one branch, split into open and closed.
     *
     * @param open revisions of the branch that have no descendant in the same branch and do not close it, in ascending order
     * @param closed such revisions that close the branch, in ascending order
     */
    public record BranchHeads(List<Integer> open, List<Integer> closed) {}

    /**
     * Computes the heads of every branch: the revisions of a branch that have no descendant in the same branch (a revision
     * continued only on another branch is still a head of its own branch). A revision that closes the branch is a closed head.
     *
     * @return branch name to heads, ordered by branch name
     * @throws IOException when a changeset cannot be read
     * @implNote Reads the header of every changeset once, in revision order. Candidates are kept per branch and a candidate is
     *     dropped when one of its parents is a candidate of the same branch; ancestors that are further away are removed
     *     afterwards.
     */
    public Map<String, BranchHeads> branchHeads() throws IOException {
        Map<String, TreeSet<Integer>> cand = new TreeMap<>();
        Set<Integer> closedRevs = new HashSet<>();
        for (int r = 0; r < revlog.count(); r++) {
            ChangesetData d = readHead(r);
            TreeSet<Integer> set = cand.computeIfAbsent(branchOf(d), k -> new TreeSet<>());
            set.remove(revlog.p1(r));
            set.remove(revlog.p2(r));
            set.add(r);
            if (closes(d)) {
                closedRevs.add(r);
            }
        }
        Map<String, BranchHeads> out = new TreeMap<>();
        for (Map.Entry<String, TreeSet<Integer>> e : cand.entrySet()) {
            TreeSet<Integer> set = e.getValue();
            if (set.size() > 1) {
                removeAncestors(set);
            }
            List<Integer> open = new ArrayList<>();
            List<Integer> closed = new ArrayList<>();
            for (int r : set) {
                (closedRevs.contains(r) ? closed : open).add(r);
            }
            out.put(e.getKey(), new BranchHeads(open, closed));
        }
        return out;
    }

    /** Removes candidates that are ancestors of other candidates, with one downward pass from the largest candidate to the smallest, propagating reachability through parents. */
    private void removeAncestors(TreeSet<Integer> cand) {
        int min = cand.first();
        BitSet reach = new BitSet();
        for (int r = cand.last(); r >= min; r--) {
            boolean isCand = cand.contains(r);
            boolean anc = reach.get(r);
            if (isCand && anc) {
                cand.remove(r);
            }
            if (isCand || anc) {
                for (int p : new int[] {revlog.p1(r), revlog.p2(r)}) {
                    if (p >= min) {
                        reach.set(p);
                    }
                }
            }
        }
    }
}
