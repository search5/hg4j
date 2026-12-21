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
package io.github.search5.hg4j.internal.write;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.query.HiddenText;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.QueryException;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.Transaction;
import io.github.search5.hg4j.internal.txn.TxnException;
import io.github.search5.hg4j.internal.txn.TxnHooks;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.IntUnaryOperator;
import org.jspecify.annotations.Nullable;

/**
 * Local phase moves. One transaction named {@code phase} replaces the whole {@code phaseroots} file.
 *
 * @apiNote Moving to a lower phase (for example secret to draft) spreads to the ancestors; moving to a higher phase needs
 *     {@code force} and spreads to the descendants. Targets that are unknown, secret outside the default scope, or hidden are
 *     refused before anything is written.
 */
public final class PhaseWriter {
    private static final HexFormat HEX = HexFormat.of();

    private PhaseWriter() {}

    /**
     * Outcome of a phase move.
     *
     * @param changed number of changesets whose phase changed
     * @param notMoved number of targets skipped because raising the phase was not allowed
     */
    public record Result(int changed, int notMoved) {}

    /**
     * Returns the name used in {@code HG_PHASE} and {@code HG_OLDPHASE}.
     *
     * @param number phase number
     * @return {@code public}, {@code draft}, {@code secret}, {@code archived}, {@code internal}, or the number as text
     */
    public static String phaseName(int number) {
        return switch (number) {
            case 0 -> "public";
            case 1 -> "draft";
            case 2 -> "secret";
            case 32 -> "archived";
            case 96 -> "internal";
            default -> String.valueOf(number);
        };
    }

    /**
     * Moves targets to a phase.
     *
     * @param repo open repository
     * @param hooks transaction hooks, or {@code null}
     * @param lockWaitMillis how long to wait for the repository lock, in milliseconds
     * @param includeSecret whether secret changesets may be named as targets
     * @param targets nodes to move; must not be empty
     * @param phase new phase number (0, 1, 2)
     * @param force whether raising the phase is allowed
     * @return how many changesets changed and how many targets could not be moved
     * @throws IOException with {@link HgErrorKind#EMPTY} for no target, {@link HgErrorKind#NULL} for the null revision, or the
     *     errors of {@link #resolve}; also if the lock or the write fails
     * @implNote Only the store lock is taken, and only the {@code prelock} hook runs (no working-directory lock and no
     *     {@code prewlock}), as with {@code hg phase} in Mercurial 7.2: the move writes store files only, and the store lock
     *     serializes it with every other writer. The state is read again after the lock is taken. A call that changes nothing still leaves a transaction
     *     behind (as Mercurial does) but sends no write notification. The {@code pretxnclose-phase} and {@code txnclose-phase}
     *     hooks run once per changed changeset.
     */
    public static Result move(OpenRepo repo, @Nullable TxnHooks hooks, long lockWaitMillis, boolean includeSecret,
            List<byte[]> targets, int phase, boolean force) throws IOException {
        if (targets.isEmpty()) {
            throw new TxnException(HgErrorKind.EMPTY, "empty revision set");
        }
        for (byte[] t : targets) {
            if (isZero(t)) {
                throw new TxnException(HgErrorKind.NULL, "cannot change null revision phase");
            }
        }
        RepoLayout layout = repo.layout();
        try (Transaction tx = Transaction.open(layout, "phase", List.of(), lockWaitMillis, hooks, true)) {
            tx.onCommittedLocked(t -> io.github.search5.hg4j.internal.query.BranchCache.refresh(repo));
            RepoState st = RepoState.of(repo); // read again after the lock is taken
            Revlog cl = st.revlog();
            int[] revs = new int[targets.size()];
            for (int i = 0; i < revs.length; i++) {
                revs[i] = resolve(st, targets.get(i), includeSecret);
            }
            byte[] old = st.phases();
            byte[] now = old.clone();
            int n = cl.count();
            boolean[] down = new boolean[n];
            boolean[] up = new boolean[n];
            int notMoved = 0;
            int maxDown = -1;
            int minUp = n;
            for (int r : revs) {
                if (old[r] > phase) {
                    down[r] = true;
                    maxDown = Math.max(maxDown, r);
                } else if (old[r] < phase) {
                    if (force) {
                        up[r] = true;
                        minUp = Math.min(minUp, r);
                    } else {
                        notMoved++;
                    }
                }
            }
            for (int r = maxDown; r >= 0; r--) { // lowering spreads to ancestors
                if (down[r] && old[r] > phase) {
                    now[r] = (byte) phase;
                    mark(down, cl.p1(r));
                    mark(down, cl.p2(r));
                }
            }
            for (int r = minUp; r < n; r++) { // raising spreads to descendants
                if (!up[r] && (cl.p1(r) >= 0 && up[cl.p1(r)] || cl.p2(r) >= 0 && up[cl.p2(r)])) {
                    up[r] = true;
                }
                if (up[r] && old[r] < phase) {
                    now[r] = (byte) phase;
                }
            }
            List<Integer> changed = new ArrayList<>();
            for (int r = 0; r < n; r++) {
                if (now[r] != old[r]) {
                    changed.add(r);
                }
            }
            if (changed.isEmpty()) {
                tx.backup("", "phaseroots"); // as in Mercurial, a transaction is left behind even when nothing changed
            } else {
                publish(tx, rootsFile(cl, now));
                if (tx.hooks() != null) {
                    var th = tx.hooks();
                    th.phasesMoved();
                    tx.onPreCloseEarly(t -> {
                        for (int r : changed) {
                            WriteSupport.fireRejectable(th, "pretxnclose-phase", phaseEnv(cl, r, old[r], now[r]));
                        }
                    });
                    tx.onPostCloseEarly(t -> {
                        for (int r : changed) {
                            WriteSupport.fireQuiet(th, "txnclose-phase", phaseEnv(cl, r, old[r], now[r]));
                        }
                    });
                }
            }
            tx.commit();
            if (changed.isEmpty()) {
                repo.invalidateState(); // nothing changed: no write notification either
            } else {
                repo.markWritten(io.github.search5.hg4j.OperationKind.PHASE);
            }
            return new Result(changed.size(), notMoved);
        }
    }

    private static void mark(boolean[] set, int rev) {
        if (rev >= 0) {
            set[rev] = true;
        }
    }

    static Map<String, String> phaseEnv(Revlog cl, int rev, int oldPhase, int newPhase) {
        return Map.of("HG_NODE", HEX.formatHex(cl.node(rev)), "HG_OLDPHASE", phaseName(oldPhase), "HG_PHASE", phaseName(newPhase));
    }

    /**
     * Builds the new {@code phaseroots} text: minimal roots only, by ascending phase number and, within a phase, by ascending
     * revision number. All-public gives an empty text.
     *
     * @param cl changelog
     * @param phase phase number per revision
     * @return the file content
     */
    public static byte[] rootsFile(Revlog cl, byte[] phase) {
        return rootsFile(cl.count(), phase, cl::p1, cl::p2, cl::node);
    }

    /**
     * Supplies the node of a revision number.
     *
     * @param <E> exception type that the lookup may throw
     */
    @FunctionalInterface
    public interface NodeSource<E extends Exception> {
        /**
         * Returns the node of a revision.
         *
         * @param rev revision number
         * @return the node
         * @throws E if the lookup fails
         */
        byte[] node(int rev) throws E;
    }

    /**
     * Same rule as {@link #rootsFile(Revlog, byte[])} for writers that do not hold the changelog as a {@link Revlog} (receiving
     * changes, landing a merge).
     *
     * @param <E> exception type of the node lookup
     * @param count number of revisions
     * @param phase phase number per revision
     * @param p1s first-parent lookup (-1 for none)
     * @param p2s second-parent lookup (-1 for none)
     * @param nodes node lookup
     * @return the file content
     * @throws E if a node lookup fails
     */
    public static <E extends Exception> byte[] rootsFile(int count, byte[] phase, IntUnaryOperator p1s, IntUnaryOperator p2s,
            NodeSource<E> nodes) throws E {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int number : new int[] {1, 2, 32, 96}) {
            for (int r = 0; r < count; r++) {
                if (phase[r] != number) {
                    continue;
                }
                int p1 = p1s.applyAsInt(r);
                int p2 = p2s.applyAsInt(r);
                if (p1 >= 0 && phase[p1] >= number || p2 >= 0 && phase[p2] >= number) {
                    continue;
                }
                out.writeBytes((number + " " + HEX.formatHex(nodes.node(r)) + "\n").getBytes(StandardCharsets.US_ASCII));
            }
        }
        return out.toByteArray();
    }

    /**
     * Publishes a new {@code phaseroots} (as {@code phaseroots.pending} until the transaction closes).
     *
     * @param tx open transaction
     * @param roots new file content
     * @throws IOException if writing fails
     */
    public static void publish(Transaction tx, byte[] roots) throws IOException {
        tx.publishReplace(Transaction.ORDER_PHASE, "", "phaseroots", roots, "phaseroots.pending");
    }

    /**
     * Resolves and checks one target.
     *
     * @param st repository state
     * @param node changeset node
     * @param includeSecret whether secret changesets are visible
     * @return the revision number
     * @throws IOException with {@link HgErrorKind#UNKNOWN} for an unknown node or a secret one outside the scope, or the hidden
     *     error for a hidden changeset
     */
    public static int resolve(RepoState st, byte[] node, boolean includeSecret) throws IOException {
        int rev = st.revlog().find(node);
        if (rev < 0 || !includeSecret && st.phases()[rev] >= 2) {
            throw new QueryException(HgErrorKind.UNKNOWN, "unknown revision '" + HEX.formatHex(node) + "'");
        }
        if (st.isHidden(rev)) {
            throw HiddenText.error(st, rev, HexFormat.of().formatHex(node), includeSecret);
        }
        return rev;
    }

    /**
     * Tells whether a node is all zeros (the null revision).
     *
     * @param node node bytes
     * @return {@code true} if every byte is 0
     */
    public static boolean isZero(byte[] node) {
        for (byte b : node) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }
}
