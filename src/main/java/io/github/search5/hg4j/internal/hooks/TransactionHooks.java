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
package io.github.search5.hg4j.internal.hooks;

import io.github.search5.hg4j.hooks.HookContext;
import java.io.IOException;
import org.jspecify.annotations.Nullable;
import java.io.OutputStream;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Calls the hooks of one transaction.
 *
 * <p>The transaction implementation tells it the id, the name, and the repository root through {@link Transaction} and calls
 * {@link #fire} at each point. This class adds to every hook the same {@code HG_TXNID} and {@code HG_TXNNAME}, the common
 * values ({@code HG_SOURCE}, {@code HG_URL}, {@code HG_BUNDLE2}, and so on), {@code HG_PENDING} for hooks that run before the
 * close (the real path of the repository root), and the event flags {@code HG_BOOKMARK_MOVED} and {@code HG_PHASES_MOVED}.
 *
 * @apiNote If the output sink is a {@link LimitedOutput} that exceeded its limit, a rejectable hook type is rejected with the
 *     text {@code <type> hook output exceeds the limit} and the transaction is cancelled. Not thread-safe.
 * @implNote {@code HG_PENDING} is added for {@code pretxnchangegroup}, {@code pretxncommit}, {@code pretxnclose},
 *     {@code pretxnclose-bookmark}, and {@code pretxnclose-phase}, but for the last three only after
 *     {@link #pendingWritten()} (the table has it in parentheses: nothing changed, nothing pending). {@code pretxncommit}
 *     gets no transaction variables, as in Mercurial 7.2 and its Rust build: only {@code HG_NODE}, {@code HG_PARENT1},
 *     {@code HG_PARENT2}, and {@code HG_PENDING}, also for commits that move a bookmark or make a secret changeset.
 *     {@code HG_BOOKMARK_MOVED} is withheld from {@code prechangegroup}, {@code pretxnchangegroup}, {@code pushkey},
 *     {@code changegroup}, and {@code incoming}; {@code HG_PHASES_MOVED} from the changegroup family. {@code prepushkey}
 *     does receive {@code HG_BOOKMARK_MOVED} when an earlier part changed a bookmark. {@code incoming} never gets
 *     {@code HG_NODE_LAST}. Values passed in {@code extra} override all of these.
 */
public final class TransactionHooks {
    /** Pre-close hooks that receive {@code HG_PENDING}. */
    private static final Set<String> PENDING = Set.of("pretxnchangegroup", "pretxncommit", "pretxnclose", "pretxnclose-bookmark",
            "pretxnclose-phase");
    /** Pre-close hooks that receive {@code HG_PENDING} only if the pending files were actually written. */
    private static final Set<String> PENDING_IF_WRITTEN = Set.of("pretxnclose", "pretxnclose-bookmark", "pretxnclose-phase");
    /** Hooks that never get {@code HG_BOOKMARK_MOVED}. */
    private static final Set<String> NO_BOOKMARK_MOVED = Set.of("prechangegroup", "pretxnchangegroup", "pushkey",
            "changegroup", "incoming");
    /** Hooks without {@code HG_PHASES_MOVED} in the table. */
    private static final Set<String> NO_PHASES_MOVED = Set.of("prechangegroup", "pretxnchangegroup", "changegroup", "incoming");
    private static final SecureRandom RANDOM = new SecureRandom();

    /** What the transaction implementation must tell. */
    public interface Transaction {
        /**
         * Returns the transaction id: {@code TXN:} plus 40 hex digits; the same for all hooks of one transaction.
         *
         * @return the transaction id
         */
        String id();

        /**
         * Returns the transaction name ({@code serve}, {@code unbundle}, {@code pull}, {@code bookmarks}, ...).
         *
         * @return the transaction name
         */
        String name();

        /**
         * Returns the repository root.
         *
         * @return the repository root
         */
        Path repoRoot();
    }

    private final HookRunner runner;
    private final Transaction txn;
    private final Map<String, String> common;
    private final OutputStream out;
    private boolean bookmarkMoved;
    private boolean phasesMoved;
    private boolean pendingWritten;

    /**
     * Creates the caller of the hooks of one transaction.
     *
     * @param runner hook runner
     * @param txn the transaction
     * @param common values added to every hook ({@code HG_SOURCE}, {@code HG_URL}, {@code HG_BUNDLE2}, and so on)
     * @param out where hook output goes
     */
    public TransactionHooks(HookRunner runner, Transaction txn, Map<String, String> common, OutputStream out) {
        this.runner = runner;
        this.txn = txn;
        this.common = new LinkedHashMap<>(common);
        this.out = out;
    }

    /**
     * Returns a new transaction id: {@code TXN:} plus 40 random hex digits.
     *
     * @return a new id
     */
    public static String newId() {
        byte[] b = new byte[20];
        RANDOM.nextBytes(b);
        return "TXN:" + HexFormat.of().formatHex(b);
    }

    /**
     * Adds a common value that is only known after the transaction was opened. {@code pretxnopen} runs before the transaction
     * is open and therefore has no {@code HG_SOURCE} and no {@code HG_URL} (its source is an empty text); every later hook has
     * them.
     * @param key variable name
     * @param value variable value
     */
    public void putCommon(String key, String value) {
        common.put(key, value);
    }

    /** The pending files were written: from now on the environment of pre-close hooks gets {@code HG_PENDING}. */
    public void pendingWritten() {
        pendingWritten = true;
    }

    /** A bookmark changed in this transaction: later hooks get {@code HG_BOOKMARK_MOVED=1} where the table allows it. */
    public void bookmarkMoved() {
        bookmarkMoved = true;
    }

    /** A phase changed in this transaction: later hooks get {@code HG_PHASES_MOVED=1} where the table allows it. */
    public void phasesMoved() {
        phasesMoved = true;
    }

    /**
     * Runs the hooks of one type; values in {@code extra} override earlier ones.
     *
     * @param type hook type
     * @param extra values that override earlier ones
     * @param javaContext context for Java hooks, or {@code null}
     * @return the outcome, including rejection and warnings
     * @throws IOException if a hook cannot be run
     */
    public HookResult fire(String type, Map<String, String> extra, @Nullable HookContext javaContext) throws IOException {
        return fire(type, extra, javaContext, true);
    }

    /**
     * Same, but if {@code runJava} is false only shell hooks run (the Java hooks were already called separately at this point).
     *
     * @param type hook type
     * @param extra values that override earlier ones
     * @param javaContext context for Java hooks, or {@code null}
     * @param runJava false to run shell hooks only
     * @return the outcome, including rejection and warnings
     * @throws IOException if a hook cannot be run
     */
    public HookResult fire(String type, Map<String, String> extra, @Nullable HookContext javaContext, boolean runJava)
            throws IOException {
        Map<String, String> env = new LinkedHashMap<>(common);
        // pretxncommit of Mercurial 7.2 and of its Rust build has no transaction environment (HG_TXNID, HG_TXNNAME,
        // HG_BOOKMARK_MOVED, HG_PHASES_MOVED): only HG_NODE, HG_PARENT1, HG_PARENT2, HG_PENDING, as observed
        boolean txnless = type.equals("pretxncommit");
        if (!txnless) {
            env.put("HG_TXNID", txn.id());
            env.put("HG_TXNNAME", txn.name());
        }
        if (PENDING.contains(type) && (!PENDING_IF_WRITTEN.contains(type) || pendingWritten)) {
            env.put("HG_PENDING", HookValues.pending(txn.repoRoot()));
        }
        if (bookmarkMoved && !txnless && !NO_BOOKMARK_MOVED.contains(type)) {
            env.put("HG_BOOKMARK_MOVED", "1");
        }
        if (phasesMoved && !txnless && !NO_PHASES_MOVED.contains(type)) {
            env.put("HG_PHASES_MOVED", "1");
        }
        if (type.equals("incoming")) {
            env.remove("HG_NODE_LAST"); // incoming gets only the NODE of one changeset (see the table)
        }
        env.putAll(extra);
        HookResult r = runner.run(type, env, javaContext, out, runJava);
        if (!r.rejected() && out instanceof LimitedOutput l && l.exceeded() && HookKinds.rejectable(type)) {
            // hook output beyond the limit rejects the request before the close (the transaction is cancelled)
            return new HookResult(true, type + " hook output exceeds the limit", null, null, r.warnings(), r.ran(), false);
        }
        return r;
    }
}
