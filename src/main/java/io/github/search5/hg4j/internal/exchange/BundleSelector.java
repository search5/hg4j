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
package io.github.search5.hg4j.internal.exchange;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.query.QueryException;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.revlog.Revlog;
import java.io.IOException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Chooses which changesets go into a bundle: the ancestors (inclusive) of the picked revisions, or of all visible ones when none
 * are picked, minus the ancestors (inclusive) of the base.
 *
 * <p>The base is given directly or computed from what the destination repository already has; only the destination's visible
 * revisions count. It is not used on the receiving side.
 *
 * @implNote Revision numbers are in topological order, so ancestor sets are built with one backward pass over a
 *     {@link BitSet}; no recursion is needed. With {@code exact}, the base is derived from the picked revisions: everything
 *     reachable from the parents of the picked set that is outside the picked set is dropped, and the result is limited to the
 *     picked set.
 */
public final class BundleSelector {
    /** Thrown when the destination repository shares no history with the source. */
    public static final class UnrelatedException extends IOException {
        private static final long serialVersionUID = 1L;

        /** Creates the exception. */
        public UnrelatedException() {
            super("repository is unrelated");
        }
    }

    private BundleSelector() {}

    /**
     * Returns the node ids of the changesets to include, in revision order. An empty list means there is nothing to send.
     *
     * @param st the state of the source repository
     * @param visible tells which revisions may be included (default scope: no secret or hidden changesets)
     * @param picked the picked revision numbers, or {@code null} or empty for all visible revisions
     * @param base base nodes given directly (present in the repository; the caller filters out the null node)
     * @param dest the state of the destination repository, or {@code null} when there is none
     * @param exact compute the base from the picked revisions
     * @param force include everything even when the destination is unrelated
     * @return the node ids to include
     * @throws UnrelatedException if the destination has visible revisions but none in common, and {@code force} is not set
     * @throws QueryException with kind {@code UNKNOWN} if a base node is not in the repository
     * @throws IOException if reading the changelog fails
     */
    public static List<byte[]> select(RepoState st, java.util.function.IntPredicate visible, @Nullable List<Integer> picked,
            List<byte[]> base, @Nullable RepoState dest, boolean exact, boolean force) throws IOException {
        Revlog cl = st.revlog();
        int n = cl.count();
        BitSet tips = new BitSet(n);
        if (picked == null || picked.isEmpty()) {
            for (int r = 0; r < n; r++) {
                if (visible.test(r)) {
                    tips.set(r);
                }
            }
        } else {
            for (int r : picked) {
                tips.set(r);
            }
        }
        BitSet take = ancestors(cl, tips);
        BitSet unseen = (BitSet) take.clone();
        unseen.andNot(visibleSet(visible, n));
        take.and(visibleSet(visible, n));
        BitSet drop = new BitSet(n);
        if (exact && picked != null && !picked.isEmpty()) {
            BitSet roots = new BitSet(n);
            for (int r = tips.nextSetBit(0); r >= 0; r = tips.nextSetBit(r + 1)) {
                for (int p : new int[] {cl.p1(r), cl.p2(r)}) {
                    if (p >= 0 && !tips.get(p)) {
                        roots.set(p);
                    }
                }
            }
            drop = ancestors(cl, roots);
            take.andNot(drop);
            take.and(tips);
            unseen.and(tips);
        } else {
            BitSet bases = new BitSet(n);
            for (byte[] b : base) {
                int r = cl.find(b);
                if (r < 0) {
                    throw new QueryException(HgErrorKind.UNKNOWN, "unknown base revision");
                }
                bases.set(r);
            }
            if (dest != null) {
                Revlog dcl = dest.revlog();
                boolean any = false;
                for (int r = 0; r < dcl.count(); r++) {
                    if (dest.isServed(r)) {
                        any = true;
                        int local = cl.find(dcl.node(r));
                        if (local >= 0) {
                            bases.set(local);
                        }
                    }
                }
                if (any && n > 0 && bases.isEmpty() && !force && !take.isEmpty()) {
                    throw new UnrelatedException();
                }
            }
            drop = ancestors(cl, bases);
            take.andNot(drop);
            unseen.andNot(drop);
        }
        if (!unseen.isEmpty()) {
            // A bundle of a changeset whose ancestor the scope does not show would have no parent; this does not happen in an
            // ordinary repository (a visible changeset's ancestors are visible), so it is a defence against odd phase data
            throw new QueryException(HgErrorKind.USAGE, "the selection has an ancestor the scope does not show");
        }
        List<byte[]> out = new ArrayList<>();
        for (int r = take.nextSetBit(0); r >= 0; r = take.nextSetBit(r + 1)) {
            out.add(cl.node(r));
        }
        return out;
    }

    private static BitSet visibleSet(java.util.function.IntPredicate visible, int n) {
        BitSet b = new BitSet(n);
        for (int r = 0; r < n; r++) {
            if (visible.test(r)) {
                b.set(r);
            }
        }
        return b;
    }

    /** Returns {@code tips} and all their ancestors, found by one backward pass (revision numbers are topologically ordered). */
    static BitSet ancestors(Revlog cl, BitSet tips) throws IOException {
        BitSet out = (BitSet) tips.clone();
        int top = tips.length() - 1;
        for (int r = top; r >= 0; r--) {
            if (out.get(r)) {
                int p1 = cl.p1(r);
                int p2 = cl.p2(r);
                if (p1 >= 0) {
                    out.set(p1);
                }
                if (p2 >= 0) {
                    out.set(p2);
                }
            }
        }
        return out;
    }
}
