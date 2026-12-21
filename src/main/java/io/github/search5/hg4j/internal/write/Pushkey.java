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
import io.github.search5.hg4j.internal.query.Bookmarks;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.QueryException;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.Transaction;
import io.github.search5.hg4j.internal.txn.TxnHooks;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * Storage-layer decisions of the wire {@code pushkey} command for bookmarks and phases. The response shape, the name decoding
 * and the hooks belong to the transport layer.
 *
 * @apiNote With {@code strict}, the server additionally refuses targets that are not visible (secret or hidden), names that would
 *     break the stored file or the listing, divergent names, and the all-{@code f} working-copy node; nothing is changed in
 *     those cases. Without {@code strict} the decision is Mercurial's.
 */
public final class Pushkey {
    private static final HexFormat HEX = HexFormat.of();

    private Pushkey() {}

    /**
     * Creates, moves or deletes a bookmark.
     *
     * @param repo open repository
     * @param hooks transaction hooks, or {@code null}
     * @param lockWaitMillis how long to wait for the repository lock, in milliseconds
     * @param strict whether the stricter server rules apply
     * @param name bookmark name as sent by the client
     * @param old expected current node as 40 hex digits, or empty for "does not exist"
     * @param neu new node as 40 hex digits, or empty to delete
     * @return {@code true} on success
     * @throws IOException if the lock cannot be taken or writing fails
     * @apiNote A divergent name is refused before anything else and no transaction is made. Any other refusal (the wire answer
     *     is 0) leaves an empty transaction behind, as Mercurial does. A new target must be visible to the served view; a
     *     bookmark that points at a changeset that is not visible now can neither be moved nor deleted ({@code strict} only).
     *     A request that creates or moves a bookmark is also refused when the name reads as a revision specifier, while a
     *     deletion is accepted. A write that leaves the value unchanged still counts as a bookmark update.
     * @implNote Stored names are read in their decoded form. When one name is stored twice with different bytes, the later line
     *     of the file wins and the next write merges them into one entry. The hooks run are {@code pretxnclose-bookmark} and
     *     {@code txnclose-bookmark} with the environment of the {@code pushkey} command.
     */
    public static boolean bookmark(OpenRepo repo, @Nullable TxnHooks hooks, long lockWaitMillis, boolean strict, byte[] name,
            String old, String neu) throws IOException {
        // a request that creates or moves also refuses names that read as a revision specifier (as the bundle part does); deletion is accepted
        if (BookmarkWriter.divergent(name) || strict && (brokenName(name) || neu.equals("f".repeat(40))
                || !neu.isEmpty() && BookmarkWriter.readsAsRevision(new String(name, StandardCharsets.ISO_8859_1)))) {
            return false;
        }
        RepoLayout layout = repo.layout();
        try (Transaction tx = Transaction.open(layout, "bookmarks", List.of(), lockWaitMillis, hooks)) {
            tx.onCommittedLocked(t -> io.github.search5.hg4j.internal.query.BranchCache.refresh(repo));
            RepoState st = RepoState.of(repo);
            Path file = RepoState.bookmarksFile(layout);
            // stored names are also read in decoded form; if the same name is stored twice with different bytes the later line wins and a write merges them
            java.nio.charset.Charset fallback = io.github.search5.hg4j.internal.common.TextDecoding.fallbackCharset(
                    repo.config().get("ui", "fallbackencoding"), w -> { });
            Bookmarks.Loaded loaded = Bookmarks.load(file, st.revlog(), fallback, Bookmarks.warningsOf(repo));
            TreeMap<byte[], byte[]> marks = new TreeMap<>(Arrays::compareUnsigned);
            for (Bookmarks.Entry e : loaded.entries()) {
                marks.put(e.name(), e.node());
            }
            byte[] canon = io.github.search5.hg4j.internal.common.TextDecoding.decode(name, fallback).getBytes(StandardCharsets.UTF_8);
            byte[] stored = marks.containsKey(canon) ? canon : null;
            byte[] found = stored; // null when absent
            byte[] writeName = canon;
            String location = layout.has("bookmarksinstore") ? "" : "plain";
            String existing = found != null ? HEX.formatHex(marks.get(found)) : "";
            byte[] oldNode = found != null ? marks.get(found) : null;
            boolean ok = existing.equals(old) || existing.equals(neu);
            if (ok && strict && found != null && !servedTarget(st, marks.get(found))) {
                ok = false; // a bookmark that points at a changeset not visible now is neither moved nor deleted
            }
            if (ok) {
                if (neu.isEmpty()) {
                    if (found != null) {
                        if (strict && !servedTarget(st, marks.get(found))) {
                            ok = false;
                        } else {
                            marks.remove(found);
                        }
                    }
                } else {
                    byte[] node = parse(neu);
                    int rev = node == null ? -1 : st.revlog().find(node);
                    if (rev < 0 || !servedTarget(st, node)) { // the new target must be visible in the served view
                        ok = false;
                    } else {
                        if (found != null) {
                            marks.remove(found);
                        }
                        marks.put(writeName, node);
                    }
                }
            }
            if (ok) { // an unchanged value still counts as a bookmark update
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                for (var e : marks.entrySet()) {
                    out.writeBytes((HEX.formatHex(e.getValue()) + " ").getBytes(StandardCharsets.US_ASCII));
                    out.writeBytes(e.getKey());
                    out.write('\n');
                }
                tx.publishReplace(Transaction.ORDER_BOOKMARKS, location, "bookmarks", out.toByteArray(), "bookmarks.pending");
                var th = tx.hooks();
                if (th != null) {
                    // pretxnclose-bookmark and txnclose-bookmark of the pushkey command, with the pushkey hook environment
                    BookmarkWriter.Move move = new BookmarkWriter.Move(name, oldNode, neu.isEmpty() ? null : HEX.parseHex(neu));
                    th.bookmarkMoved();
                    tx.onPreCloseEarly(t -> WriteSupport.fireRejectable(th, "pretxnclose-bookmark", BookmarkWriter.env(move)));
                    tx.onPostCloseEarly(t -> WriteSupport.fireQuiet(th, "txnclose-bookmark", BookmarkWriter.env(move)));
                }
            } else {
                tx.backup(location, "bookmarks");
            }
            tx.commit();
            repo.markWritten(io.github.search5.hg4j.OperationKind.PUSHKEY);
            return ok;
        }
    }

    /**
     * Lowers the phase of a changeset and its ancestors.
     *
     * @param repo open repository
     * @param hooks transaction hooks, or {@code null}
     * @param lockWaitMillis how long to wait for the repository lock, in milliseconds
     * @param strict whether the stricter server rules apply
     * @param node changeset node
     * @param oldValue phase number the client believes the changeset has
     * @param newValue phase number to set
     * @return {@code true} on success, including the case that the changeset already has the new phase
     * @throws IOException if the node is unknown ({@link QueryException} with {@link HgErrorKind#UNKNOWN}), the lock cannot be
     *     taken, or writing fails
     * @apiNote No transaction is made when nothing changes. Every negative new value fails without a change; Mercurial's
     *     accidental answer for -1 (a Python negative index) is deliberately not reproduced. A phase number above 2 answers
     *     success without changing any file. If the phase changed while the lock was awaited, the call succeeds only when the
     *     changeset already has the new phase.
     */
    public static boolean phase(OpenRepo repo, @Nullable TxnHooks hooks, long lockWaitMillis, boolean strict, byte[] node,
            long oldValue, long newValue) throws IOException {
        long old = oldValue;
        long neu = newValue;
        RepoState st0 = RepoState.of(repo);
        int rev0 = st0.revlog().find(node);
        if (rev0 < 0) {
            throw new QueryException(HgErrorKind.UNKNOWN, "unknown revision");
        }
        if (strict && !servedTarget(st0, node)) {
            return false;
        }
        long c = st0.phases()[rev0];
        if (neu < 0) {
            return false; // every negative value (including -1) fails without a change
        }
        boolean lower = c == old && neu < c;
        if (!lower) {
            return c == neu;
        }
        if (neu > 2) {
            return true; // an invalid number changes no file
        }
        try (Transaction tx = Transaction.open(repo.layout(), "pushkey-phase", List.of(), lockWaitMillis, hooks)) {
            tx.onCommittedLocked(t -> io.github.search5.hg4j.internal.query.BranchCache.refresh(repo));
            RepoState st = RepoState.of(repo);
            Revlog cl = st.revlog();
            int rev = cl.find(node);
            byte[] cur = st.phases();
            if (rev < 0 || cur[rev] != old) {
                return rev >= 0 && cur[rev] == neu; // changed while waiting for the lock: success if it already equals the new phase
            }
            byte[] now = cur.clone();
            int n = cl.count();
            boolean[] set = new boolean[n];
            set[rev] = true;
            for (int r = rev; r >= 0; r--) {
                if (set[r] && cur[r] > neu) {
                    now[r] = (byte) neu;
                    if (cl.p1(r) >= 0) {
                        set[cl.p1(r)] = true;
                    }
                    if (cl.p2(r) >= 0) {
                        set[cl.p2(r)] = true;
                    }
                }
            }
            PhaseWriter.publish(tx, PhaseWriter.rootsFile(cl, now));
            var th = tx.hooks();
            if (th != null) {
                th.phasesMoved();
                List<Integer> changed = new java.util.ArrayList<>();
                for (int r = 0; r < n; r++) {
                    if (now[r] != cur[r]) {
                        changed.add(r);
                    }
                }
                tx.onPreCloseEarly(t -> {
                    for (int r : changed) {
                        WriteSupport.fireRejectable(th, "pretxnclose-phase", PhaseWriter.phaseEnv(cl, r, cur[r], now[r]));
                    }
                });
                tx.onPostCloseEarly(t -> {
                    for (int r : changed) {
                        WriteSupport.fireQuiet(th, "txnclose-phase", PhaseWriter.phaseEnv(cl, r, cur[r], now[r]));
                    }
                });
            }
            tx.commit();
            repo.markWritten(io.github.search5.hg4j.OperationKind.PUSHKEY);
            return true;
        }
    }

    private static boolean servedTarget(RepoState st, byte[] node) {
        int r = st.revlog().find(node);
        return r >= 0 && st.isServed(r);
    }

    /**
     * Tells whether a bookmark name would break the stored file or the listing: empty, leading or trailing whitespace, a line
     * break, a NUL, or a tab.
     *
     * @param name bookmark name bytes
     * @return {@code true} for a name that is refused in strict mode
     */
    public static boolean brokenName(byte[] name) {
        if (name.length == 0) {
            return true;
        }
        for (byte b : name) {
            if (b == '\n' || b == '\r' || b == 0 || b == '\t') { // a tab separates the fields of a listkeys line and would break reading for every client
                return true;
            }
        }
        return isSpace(name[0]) || isSpace(name[name.length - 1]);
    }

    private static boolean isSpace(byte b) {
        return b == ' ' || b == '\t' || b == '\n' || b == '\r' || b == 0x0b || b == 0x0c;
    }

    private static byte @Nullable [] parse(String hex) {
        if (hex.length() != 40) {
            return null;
        }
        try {
            return HEX.parseHex(hex);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
