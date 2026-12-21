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
import io.github.search5.hg4j.internal.common.Whitespace;
import io.github.search5.hg4j.internal.dirstate.Dirstate;
import io.github.search5.hg4j.internal.query.Bookmarks;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.Query;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.Transaction;
import io.github.search5.hg4j.internal.txn.TxnException;
import io.github.search5.hg4j.internal.txn.TxnHooks;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * Local bookmark operations: place, delete, rename. One transaction named {@code bookmark} replaces the whole {@code bookmarks}
 * file.
 *
 * @apiNote The active bookmark file ({@code bookmarks.current}) lives outside the transaction, so a rollback does not restore it;
 *     it is updated after the commit, and a failure of that step does not turn the finished operation into a failure. An
 *     operation that changes nothing still leaves a transaction behind, as Mercurial does. Names are trimmed of surrounding
 *     whitespace and checked by {@link #checkName}. The {@code pretxnclose-bookmark} and {@code txnclose-bookmark} hooks run once
 *     per changed bookmark.
 */
public final class BookmarkWriter {
    private static final HexFormat HEX = HexFormat.of();

    private BookmarkWriter() {}

    /**
     * One changed bookmark.
     *
     * @param name bookmark name
     * @param oldNode node before, or {@code null} when the bookmark was created
     * @param newNode node after, or {@code null} when the bookmark was deleted
     */
    public record Move(byte[] name, byte @Nullable [] oldNode, byte @Nullable [] newNode) {}

    /**
     * Expected current value, for optimistic concurrency: the operation proceeds only if the bookmark currently points at this
     * node, or only if it does not exist. It is compared under the lock; a mismatch fails with {@link HgErrorKind#CONCURRENT}.
     *
     * @param target node the bookmark must point at, or {@code null} for no such requirement
     * @param absent whether the bookmark must not exist
     */
    public record Expect(byte @Nullable [] target, boolean absent) {}

    /**
     * Result of an operation.
     *
     * @param moves every change, in order, including the removal of divergent names
     * @param removedDivergent divergent bookmark names that were removed along with the main change
     */
    public record Result(List<Move> moves, List<byte[]> removedDivergent) {}

    // ---- name rules ----

    private static TxnException bad(String message) {
        return new TxnException(HgErrorKind.BOOKMARK, message);
    }

    /**
     * Tells whether a name is divergent: it contains {@code @} and does not end with it.
     *
     * @param name non-empty bookmark name bytes
     * @return {@code true} for a divergent name
     */
    public static boolean divergent(byte[] name) {
        boolean has = false;
        for (byte b : name) {
            has |= b == '@';
        }
        return has && name[name.length - 1] != '@';
    }

    /**
     * Returns the body of a divergent name: {@code @} if the name starts with it, otherwise the part before the first {@code @}.
     *
     * @param name bookmark name bytes
     * @return the body; the name itself when it has no {@code @}
     */
    public static byte[] body(byte[] name) {
        if (name.length > 0 && name[0] == '@') {
            return new byte[] {'@'};
        }
        for (int i = 0; i < name.length; i++) {
            if (name[i] == '@') {
                return Arrays.copyOf(name, i);
            }
        }
        return name;
    }

    /**
     * Tells whether a name is excluded from exchange: the whole name, or for a divergent name its body, matches the predicate.
     * The definition of a divergent name lives only in {@link #divergent} and {@link #body}.
     *
     * @param predicate exclusion test on a name
     * @param name bookmark name
     * @return {@code true} if the bookmark is excluded
     */
    public static boolean excluded(java.util.function.Predicate<String> predicate, String name) {
        if (predicate.test(name)) {
            return true;
        }
        byte[] raw = name.getBytes(StandardCharsets.UTF_8);
        return raw.length > 0 && divergent(raw) && predicate.test(new String(body(raw), StandardCharsets.UTF_8));
    }

    /**
     * Trims a name and validates it.
     *
     * @param raw name as given
     * @param branches existing branch names that a bookmark must not take, or {@code null} to skip that check (used with force)
     * @return the trimmed name
     * @throws TxnException of kind {@link HgErrorKind#BOOKMARK} for a forbidden character ({@code :}, NUL, line break), a
     *     reserved name ({@code tip}, {@code .}, {@code null}), an all-whitespace name, an integer-like name, or a branch name
     * @implNote Forbidden characters are reported in the order {@code :}, NUL, {@code \n}, {@code \r} when several occur,
     *     matching Mercurial 7.2.
     */
    public static byte[] checkName(byte[] raw, @Nullable Set<String> branches) throws TxnException {
        byte[] name = Whitespace.trim(raw);
        String text = new String(name, StandardCharsets.UTF_8);
        for (char forbidden : new char[] {':', 0, '\n', '\r'}) { // when several occur, report in this order (Mercurial 7.2)
            if (text.indexOf(forbidden) >= 0) {
                String shown = forbidden == '\n' ? "\\n" : forbidden == '\r' ? "\\r" : forbidden == 0 ? "\\x00" : ":";
                throw bad("'" + shown + "' cannot be used in a name");
            }
        }
        if (text.equals("tip") || text.equals(".") || text.equals("null")) {
            throw bad("the name '" + text + "' is reserved");
        }
        if (name.length == 0) {
            throw bad("bookmark names cannot consist entirely of whitespace");
        }
        if (looksLikeInteger(text)) {
            throw bad("cannot use an integer as a name");
        }
        if (branches != null && branches.contains(text)) {
            throw bad("a bookmark cannot have the name of an existing branch");
        }
        return name;
    }

    /**
     * Tells whether a name could be read as a revision specifier: it contains {@code :}, is a reserved name, or looks like an
     * integer. Such a bookmark cannot be created or moved over the wire.
     *
     * @param name bookmark name
     * @return {@code true} if the name reads as a revision
     */
    public static boolean readsAsRevision(String name) {
        return name.indexOf(':') >= 0 || name.equals("tip") || name.equals(".") || name.equals("null") || looksLikeInteger(name);
    }

    /**
     * Tells whether a name looks like an integer: an optional sign and one or more ASCII digits, nothing else. Observed in
     * Mercurial 7.2: {@code 007} and {@code +5} are rejected, while {@code 1_0}, {@code 1e3}, {@code 0x10}, Unicode digits and
     * {@code +_1} are accepted as bookmark names.
     */
    private static boolean looksLikeInteger(String s) {
        int i = !s.isEmpty() && (s.charAt(0) == '+' || s.charAt(0) == '-') ? 1 : 0;
        if (i >= s.length()) {
            return false;
        }
        for (; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    // ---- operations ----

    /**
     * Places a bookmark at a changeset (create or move).
     *
     * @param repo open repository
     * @param hooks transaction hooks, or {@code null}
     * @param lockWaitMillis how long to wait for the repository lock, in milliseconds
     * @param includeSecret whether secret changesets may be the target
     * @param name bookmark name
     * @param target 20-byte node; all zeros means the null revision
     * @param force whether to move a bookmark to a non-descendant and skip the branch-name check
     * @return the changes made
     * @throws IOException with {@link HgErrorKind#BOOKMARK} for an invalid name or an existing bookmark that cannot move
     *     without {@code force}, or if the target cannot be resolved or writing fails
     * @apiNote Without {@code force}, an existing bookmark moves only forward (to a descendant of its node). Moving forward, or
     *     placing it onto the node of a divergent sibling, also removes the divergent siblings whose node is the new target or
     *     its ancestor.
     */
    public static Result place(OpenRepo repo, @Nullable TxnHooks hooks, long lockWaitMillis, boolean includeSecret,
            byte[] name, byte[] target, boolean force) throws IOException {
        return place(repo, hooks, lockWaitMillis, includeSecret, name, target, force, null);
    }

    /**
     * Same as {@link #place(OpenRepo, TxnHooks, long, boolean, byte[], byte[], boolean)} with an expected current value.
     *
     * @param repo open repository
     * @param hooks transaction hooks, or {@code null}
     * @param lockWaitMillis how long to wait for the repository lock, in milliseconds
     * @param includeSecret whether secret changesets may be the target
     * @param name bookmark name
     * @param target 20-byte node
     * @param force whether to force the move
     * @param expect expected current value checked under the lock, or {@code null}
     * @return the changes made
     * @throws IOException as for the shorter form, and {@link HgErrorKind#CONCURRENT} if the expectation does not hold
     */
    public static Result place(OpenRepo repo, @Nullable TxnHooks hooks, long lockWaitMillis, boolean includeSecret,
            byte[] name, byte[] target, boolean force, @Nullable Expect expect) throws IOException {
        return run(repo, hooks, lockWaitMillis, name, expect, (st, marks) -> {
            int rev = PhaseWriter.isZero(target) ? -1 : PhaseWriter.resolve(st, target, includeSecret);
            Revlog cl = st.revlog();
            byte[] n = checkName(name, force ? Set.of() : branchNames(st));
            byte[] old = marks.get(n);
            List<Move> moves = new ArrayList<>();
            List<byte[]> removed = new ArrayList<>();
            BitSet anc = rev < 0 ? new BitSet() : Query.ancestors(cl, rev);
            if (old == null) {
                marks.put(n, target);
                moves.add(new Move(n, null, target));
            } else if (force) {
                if (!Arrays.equals(old, target)) {
                    marks.put(n, target);
                    moves.add(new Move(n, old, target));
                }
            } else {
                List<byte[]> div = divergentOf(marks, n);
                boolean forward = !Arrays.equals(old, target) && (PhaseWriter.isZero(old) || isAncestor(cl, anc, old));
                if (forward) {
                    marks.put(n, target);
                    moves.add(new Move(n, old, target));
                    for (byte[] d : div) {
                        byte[] dn = marks.get(d);
                        if (PhaseWriter.isZero(dn) ? false : Arrays.equals(dn, target) || isAncestor(cl, anc, dn)) {
                            remove(marks, d, moves, removed);
                        }
                    }
                } else if (Arrays.equals(old, target)) {
                    for (byte[] d : div) {
                        if (Arrays.equals(marks.get(d), target)) {
                            remove(marks, d, moves, removed);
                        }
                    }
                } else {
                    boolean any = false;
                    for (byte[] d : div) {
                        any |= Arrays.equals(marks.get(d), target);
                    }
                    if (!any) {
                        throw bad("bookmark '" + new String(n, StandardCharsets.UTF_8) + "' already exists (use -f to force)");
                    }
                    marks.put(n, target);
                    moves.add(new Move(n, old, target));
                    for (byte[] d : div) {
                        if (Arrays.equals(marks.get(d), target)) {
                            remove(marks, d, moves, removed);
                        }
                    }
                }
            }
            return new Plan(moves, removed, new String(n, StandardCharsets.UTF_8), target);
        });
    }

    /**
     * Deletes bookmarks.
     *
     * @param repo open repository
     * @param hooks transaction hooks, or {@code null}
     * @param lockWaitMillis how long to wait for the repository lock, in milliseconds
     * @param names names to delete
     * @return the changes made
     * @throws IOException with {@link HgErrorKind#BOOKMARK} if any name does not exist (then nothing is deleted), or if writing
     *     fails
     */
    public static Result delete(OpenRepo repo, @Nullable TxnHooks hooks, long lockWaitMillis, List<byte[]> names)
            throws IOException {
        return delete(repo, hooks, lockWaitMillis, names, null);
    }

    /**
     * Same as {@link #delete(OpenRepo, TxnHooks, long, List)} with an expected current value that applies to the first name.
     *
     * @param repo open repository
     * @param hooks transaction hooks, or {@code null}
     * @param lockWaitMillis how long to wait for the repository lock, in milliseconds
     * @param names names to delete
     * @param expect expected current value checked under the lock, or {@code null}
     * @return the changes made
     * @throws IOException as for the shorter form, and {@link HgErrorKind#CONCURRENT} if the expectation does not hold
     */
    public static Result delete(OpenRepo repo, @Nullable TxnHooks hooks, long lockWaitMillis, List<byte[]> names,
            @Nullable Expect expect) throws IOException {
        return run(repo, hooks, lockWaitMillis, names.isEmpty() ? new byte[0] : names.get(0), expect, (st, marks) -> {
            List<Move> moves = new ArrayList<>();
            for (byte[] raw : names) {
                byte[] n = Whitespace.trim(raw);
                byte[] old = marks.get(n);
                if (old == null) {
                    throw bad("bookmark '" + new String(n, StandardCharsets.UTF_8) + "' does not exist");
                }
                marks.remove(n);
                moves.add(new Move(n, old, null));
            }
            return new Plan(moves, List.of(), null, null);
        });
    }

    /**
     * Renames a bookmark.
     *
     * @param repo open repository
     * @param hooks transaction hooks, or {@code null}
     * @param lockWaitMillis how long to wait for the repository lock, in milliseconds
     * @param oldName current name
     * @param newName new name
     * @param force whether an existing bookmark of the new name may be replaced
     * @return the changes made
     * @throws IOException with {@link HgErrorKind#BOOKMARK} if the old name does not exist, the new name is invalid or exists
     *     without {@code force}, or the active bookmark would be renamed onto itself; or if writing fails
     * @apiNote When the active bookmark is renamed, the active marker follows the new name.
     */
    public static Result rename(OpenRepo repo, @Nullable TxnHooks hooks, long lockWaitMillis, byte[] oldName, byte[] newName,
            boolean force) throws IOException {
        return rename(repo, hooks, lockWaitMillis, oldName, newName, force, null);
    }

    /**
     * Same as {@link #rename(OpenRepo, TxnHooks, long, byte[], byte[], boolean)} with an expected current value that applies to
     * the old name.
     *
     * @param repo open repository
     * @param hooks transaction hooks, or {@code null}
     * @param lockWaitMillis how long to wait for the repository lock, in milliseconds
     * @param oldName current name
     * @param newName new name
     * @param force whether an existing bookmark of the new name may be replaced
     * @param expect expected current value checked under the lock, or {@code null}
     * @return the changes made
     * @throws IOException as for the shorter form, and {@link HgErrorKind#CONCURRENT} if the expectation does not hold
     */
    public static Result rename(OpenRepo repo, @Nullable TxnHooks hooks, long lockWaitMillis, byte[] oldName, byte[] newName,
            boolean force, @Nullable Expect expect) throws IOException {
        return run(repo, hooks, lockWaitMillis, oldName, expect, (st, marks) -> {
            byte[] nn = checkName(newName, force ? Set.of() : branchNames(st));
            byte[] on = Whitespace.trim(oldName);
            byte[] node = marks.get(on);
            if (node == null) {
                throw bad("bookmark '" + new String(on, StandardCharsets.UTF_8) + "' does not exist");
            }
            byte[] existing = marks.get(nn);
            if (existing != null && !force) {
                throw bad("bookmark '" + new String(nn, StandardCharsets.UTF_8) + "' already exists (use -f to force)");
            }
            List<Move> moves = new ArrayList<>();
            if (Arrays.equals(on, nn)) {
                if (currentName(repo.layout()) != null && Arrays.equals(currentName(repo.layout()), on)) {
                    throw bad("cannot rename the active bookmark onto itself");
                }
                marks.remove(on);
                moves.add(new Move(on, node, null));
            } else {
                marks.remove(on);
                marks.put(nn, node);
                moves.add(new Move(on, node, null));
                moves.add(new Move(nn, existing, node));
            }
            return new Plan(moves, List.of(), null, null, on, nn);
        });
    }

    // ---- common frame ----

    private record Plan(List<Move> moves, List<byte[]> removed, @Nullable String placed, byte @Nullable [] placedTarget,
            byte @Nullable [] renamedFrom, byte @Nullable [] renamedTo) {
        Plan(List<Move> moves, List<byte[]> removed, @Nullable String placed, byte @Nullable [] placedTarget) {
            this(moves, removed, placed, placedTarget, null, null);
        }
    }

    @FunctionalInterface
    private interface Op {
        Plan apply(RepoState st, TreeMap<byte[], byte[]> marks) throws IOException;
    }

    /**
     * Common frame of the operations: opens the transaction, reads the bookmarks again under the lock, checks the expectation,
     * applies the operation, publishes the new file with the hooks, commits, and then updates the active bookmark.
     */
    private static Result run(OpenRepo repo, @Nullable TxnHooks hooks, long lockWaitMillis, byte[] expectName,
            @Nullable Expect expect, Op op) throws IOException {
        RepoLayout layout = repo.layout();
        try (Transaction tx = Transaction.open(layout, "bookmark", List.of(), lockWaitMillis, hooks)) {
            tx.onCommittedLocked(t -> io.github.search5.hg4j.internal.query.BranchCache.refresh(repo));
            RepoState st = RepoState.of(repo); // read again after the lock is taken
            TreeMap<byte[], byte[]> marks = new TreeMap<>(Arrays::compareUnsigned);
            Path file = RepoState.bookmarksFile(layout);
            for (Bookmarks.Entry e : Bookmarks.load(file, st.revlog(), io.github.search5.hg4j.internal.common.TextDecoding.fallbackCharset(
                    repo.config().get("ui", "fallbackencoding"), w -> { }), Bookmarks.warningsOf(repo)).entries()) {
                marks.put(e.name(), e.node());
            }
            if (expect != null) {
                byte[] cur = marks.get(Whitespace.trim(expectName));
                if (expect.absent() && cur != null || expect.target() != null && !Arrays.equals(cur, expect.target())) {
                    throw new TxnException(HgErrorKind.CONCURRENT, "bookmark changed concurrently");
                }
            }
            Plan plan = op.apply(st, marks);
            String location = layout.has("bookmarksinstore") ? "" : "plain";
            if (plan.moves().isEmpty()) {
                tx.backup(location, "bookmarks");
            } else {
                tx.publishReplace(Transaction.ORDER_BOOKMARKS, location, "bookmarks", file(marks), "bookmarks.pending");
                if (tx.hooks() != null) {
                    var th = tx.hooks();
                    th.bookmarkMoved();
                    tx.onPreCloseEarly(t -> {
                        for (Move m : plan.moves()) {
                            WriteSupport.fireRejectable(th, "pretxnclose-bookmark", env(m));
                        }
                    });
                    tx.onPostCloseEarly(t -> {
                        for (Move m : plan.moves()) {
                            WriteSupport.fireQuiet(th, "txnclose-bookmark", env(m));
                        }
                    });
                }
            }
            tx.commit();
            repo.markWritten(io.github.search5.hg4j.OperationKind.BOOKMARK);
            // already committed: a failure on the active bookmark file does not turn the operation into a failure
            Transaction.committedStep(() -> updateCurrent(layout, plan));
            List<Move> moves = plan.moves();
            return new Result(moves, plan.removed());
        }
    }

    static Map<String, String> env(Move m) {
        return Map.of("HG_BOOKMARK", new String(m.name(), StandardCharsets.UTF_8), "HG_NODE",
                m.newNode() == null ? "" : HEX.formatHex(m.newNode()), "HG_OLDNODE", m.oldNode() == null ? "" : HEX.formatHex(m.oldNode()));
    }

    private static byte[] file(TreeMap<byte[], byte[]> marks) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Map.Entry<byte[], byte[]> e : marks.entrySet()) {
            out.writeBytes(HEX.formatHex(e.getValue()).getBytes(StandardCharsets.US_ASCII));
            out.write(' ');
            out.writeBytes(e.getKey());
            out.write('\n');
        }
        return out.toByteArray();
    }

    private static boolean isAncestor(Revlog cl, BitSet ancestorsOfTarget, byte[] node) {
        int r = cl.find(node);
        return r >= 0 && ancestorsOfTarget.get(r);
    }

    private static List<byte[]> divergentOf(TreeMap<byte[], byte[]> marks, byte[] name) {
        byte[] body = body(name);
        List<byte[]> out = new ArrayList<>();
        for (byte[] k : marks.keySet()) {
            if (!Arrays.equals(k, name) && divergent(k) && Arrays.equals(body(k), body)) {
                out.add(k);
            }
        }
        return out;
    }

    private static void remove(TreeMap<byte[], byte[]> marks, byte[] name, List<Move> moves, List<byte[]> removed) {
        byte[] old = marks.remove(name);
        moves.add(new Move(name, old, null));
        removed.add(name);
    }

    private static Set<String> branchNames(RepoState st) throws IOException {
        return st.changelog().branchHeads().keySet();
    }

    // ---- active bookmark ----

    private static byte @Nullable [] currentName(RepoLayout layout) throws IOException {
        try {
            byte[] b = Files.readAllBytes(layout.hgDir().resolve("bookmarks.current"));
            // first line only (observed in Mercurial 7.2): up to \n or \r; surrounding whitespace is kept
            int end = 0;
            while (end < b.length && b[end] != '\n' && b[end] != '\r') {
                end++;
            }
            return Arrays.copyOf(b, end);
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    /** Updates the active bookmark after the commit; the file is outside the transaction, so a rollback does not restore it. */
    private static void updateCurrent(RepoLayout layout, Plan plan) throws IOException {
        byte[] cur = currentName(layout);
        if (cur == null) {
            return;
        }
        Path file = layout.hgDir().resolve("bookmarks.current");
        if (plan.renamedFrom() != null) {
            byte[] from = plan.renamedFrom();
            byte[] to = plan.renamedTo();
            if (Arrays.equals(cur, from) && !Arrays.equals(from, to)) {
                Files.write(file, to);
            } else if (Arrays.equals(cur, to) || Arrays.equals(cur, from)) {
                Files.deleteIfExists(file);
            }
            return;
        }
        for (Move m : plan.moves()) {
            if (Arrays.equals(m.name(), cur) && m.newNode() == null) {
                Files.deleteIfExists(file); // deleting the active bookmark clears the active marker
                return;
            }
        }
        if (plan.placed() != null && Arrays.equals(cur, plan.placed().getBytes(StandardCharsets.UTF_8))) {
            byte[][] parents = Dirstate.readParents(layout);
            if (parents.length == 0 || !Arrays.equals(parents[0], plan.placedTarget())) {
                Files.deleteIfExists(file); // after placing onto a target, the bookmark stays active only if the target is the working directory parent
            }
        }
    }
}
