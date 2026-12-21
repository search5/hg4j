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
package io.github.search5.hg4j.internal.txn;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.hooks.HookResult;
import io.github.search5.hg4j.internal.hooks.TransactionHooks;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * One write transaction on a repository store.
 *
 * <p>Opening takes both repository locks, refuses a leftover transaction or an interrupted rollback, and creates
 * {@code journal} (file lengths before the change) and {@code journal.backupfiles} (copies of files that are replaced as a
 * whole). Callers register what they will change through {@link #track}, {@link #backup} and the publication methods; nothing
 * is made visible before {@link #commit()}. Commit runs the pre-close callbacks, publishes the new content in a fixed order,
 * renames the {@code journal} to {@code undo} (the commit point) and releases the locks. {@link #close()} rolls the transaction
 * back when {@code commit()} was not called.
 *
 * @apiNote Must be closed, ideally with try-with-resources. Not thread safe: {@code track}, {@code trackAppend} and {@code backup} have no
 *     synchronization of their own. The parallel receive path, which opens a segment with {@link #setLineOrder}, serializes
 *     these calls in the caller by holding the store writer's lock around them. The locks are held from {@code open}
 *     until {@code commit} or {@code abort} ends. After the commit point, failures of later steps are logged and do not change
 *     the result. An abort also runs when the thread is interrupted or an {@code Error} occurs.
 * @implNote Publication order is fixed: {@code fncache} first, then phase roots and {@code requires}, then the changelog
 *     index, then a switched (split) revlog index, and bookmarks last. A reader that sees a new changelog entry therefore
 *     never sees an older {@code fncache} or phase state. With parallel writers {@link #setLineOrder} makes the order of
 *     the lines in the {@code undo} file deterministic.
 */
public final class Transaction implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger("io.github.search5.hg4j.txn");
    /** Publication order of {@code fncache}, the first one; {@code fncache} and phase roots are published no later than the changelog index, and bookmarks after it. */
    public static final int ORDER_FNCACHE = 0;
    /** Publication order of the phase roots. */
    public static final int ORDER_PHASE = 1;
    /** Publication of a write that changes {@code requires} (adding lfs or largefiles): no later than the changelog index. */
    public static final int ORDER_REQUIREMENTS = ORDER_PHASE;
    /** Publication order of the changelog index. */
    public static final int ORDER_CHANGELOG = 2;
    /** Replacing a revlog that was switched from inline to split with its new {@code .i}: after the changelog, before the commit point. */
    public static final int ORDER_SPLIT = 3;
    /** Publication order of the bookmarks, the last one. */
    public static final int ORDER_BOOKMARKS = 4;

    /** An action run at close time, such as a publication. */
    @FunctionalInterface
    public interface Action {
        /**
         * Runs the action.
         *
         * @throws IOException on I/O failure; it aborts the transaction
         */
        void run() throws IOException;
    }

    /** A callback run before close, after close, or on abort; the hook layer attaches hooks through it. */
    @FunctionalInterface
    public interface Callback {
        /**
         * Runs the callback.
         *
         * @param tx the transaction
         * @throws IOException on I/O failure; for a pre-close callback it aborts the transaction
         */
        void run(Transaction tx) throws IOException;
    }

    private record Publication(int order, Action publish, @Nullable Action pending) {}

    private final RepoLayout layout;
    private final TxnPaths paths;
    private final String name;
    private final StoreLocks locks;
    private final Path journalFile;
    private final Path backupFile;
    private final Path journalDesc;
    private final OutputStream journalOut;
    private final OutputStream backupOut;
    private final Set<String> journaled = new HashSet<>();
    private final Set<String> backedUp = new HashSet<>();
    private final List<String> backupLines = new ArrayList<>();
    /** Ranks of the journal and backup list lines (segment number and order inside the segment); with parallel segments the undo is written in this order. */
    private final LineRanks journalRanks = new LineRanks();
    private final LineRanks backupRanks = new LineRanks();
    private java.util.function.@Nullable LongSupplier lineOrder;
    private long segment;
    private final List<Publication> publications = new ArrayList<>();
    private final List<Path> tempFiles = new ArrayList<>();
    private final List<Callback> earlyPreClose = new ArrayList<>();
    private final List<Callback> earlyPostClose = new ArrayList<>();
    private final List<Callback> preClose = new ArrayList<>();
    private final List<Callback> postClose = new ArrayList<>();
    private final List<Callback> lockedPostCommit = new ArrayList<>();
    private final List<Callback> onAbort = new ArrayList<>();
    private final List<Callback> afterRestore = new ArrayList<>();
    private final @Nullable CreateModes createModes;
    private final List<Path> createdFiles = new ArrayList<>();
    private final Set<Path> createdDirs = new LinkedHashSet<>();
    private boolean changed;
    private boolean done;
    private final @Nullable FlatNameGuard flatNames;

    private Transaction(RepoLayout layout, String name, StoreLocks locks, Path journalFile, Path backupFile,
            Path journalDesc, OutputStream journalOut, OutputStream backupOut) {
        this.layout = layout;
        this.paths = new TxnPaths(layout);
        this.name = name;
        this.locks = locks;
        this.journalFile = journalFile;
        this.backupFile = backupFile;
        this.journalDesc = journalDesc;
        this.journalOut = journalOut;
        this.backupOut = backupOut;
        this.createModes = CreateModes.of(layout.storeDir());
        this.flatNames = layout.storeLayout().hasStore() ? null : new FlatNameGuard(layout);
    }

    /**
     * Opens a transaction without hooks.
     *
     * @param layout the repository
     * @param name the transaction name (for example {@code commit}), recorded in {@code undo.desc}
     * @param extraDescLines further lines for the description file
     * @param lockWaitMillis the longest wait for each lock in milliseconds; negative waits without limit
     * @return the open transaction; the caller must close it
     * @throws TxnException of kind {@code ABANDONED}, {@code ROLLBACK_INCOMPLETE}, {@code LOCKED}, {@code CANCELLED}, or
     *     {@code IO}; the locks taken are released and the repository is unchanged
     * @throws IOException on other I/O failure
     */
    public static Transaction open(RepoLayout layout, String name, List<String> extraDescLines, long lockWaitMillis)
            throws IOException {
        return open(layout, name, extraDescLines, lockWaitMillis, null);
    }

    /**
     * Opens a transaction with hooks.
     *
     * <p>The order is: {@code prewlock}, the working-directory lock, {@code prelock}, the store lock, the check for a leftover
     * transaction or an interrupted rollback, {@code pretxnopen}, creation of the journal. The leftover check rejects only after
     * the lock hooks have run. Just before closing, {@code pretxnclose} runs (a rejection cancels the transaction); after
     * closing, {@code txnclose} runs; on abort, {@code txnabort} runs. After-the-fact hooks run only once the change is
     * published or cancelled.
     *
     * @param layout the repository
     * @param name the transaction name, recorded in {@code undo.desc}
     * @param extraDescLines further lines for the description file
     * @param lockWaitMillis the longest wait for each lock in milliseconds; negative waits without limit
     * @return the open transaction; the caller must close it
     * @throws IOException as for the overload without hooks
     * @param hooks the hook set, or {@code null} for none
     * @throws TxnException of kind {@code HOOK} when a hook rejects; nothing is written and the locks are released
     * @implNote Stale work files are removed under the locks. A leftover {@code journal.backupfiles} and {@code journal} are
     *     deleted and created anew rather than appended to. If creating the journal fails (for example on a full disk), the
     *     partial backup list is deleted so that no half-made list stays behind. Any failure after the locks were taken
     *     releases them.
     */
    public static Transaction open(RepoLayout layout, String name, List<String> extraDescLines, long lockWaitMillis,
            @Nullable TxnHooks hooks) throws IOException {
        return open(layout, name, extraDescLines, lockWaitMillis, hooks, false);
    }

    /**
     * Opens a transaction with hooks and chooses the lock scope.
     *
     * @param layout the repository
     * @param name the transaction name, recorded in {@code undo.desc}
     * @param extraDescLines further lines for the description file
     * @param lockWaitMillis the longest wait for each lock in milliseconds; negative waits without limit
     * @param hooks the hook set, or {@code null} for none
     * @param storeLockOnly {@code true} to take only the store lock and run only the {@code prelock} hook (a transaction that
     *     writes store files only, such as a local phase move, as Mercurial 7.2 does); {@code false} for both locks and both lock hooks
     * @return the open transaction; the caller must close it
     * @throws IOException as for the other overloads
     */
    public static Transaction open(RepoLayout layout, String name, List<String> extraDescLines, long lockWaitMillis,
            @Nullable TxnHooks hooks, boolean storeLockOnly) throws IOException {
        StoreLocks locks = storeLockOnly ? StoreLocks.acquireStoreOnly(layout, lockWaitMillis, hooks)
                : StoreLocks.acquire(layout, lockWaitMillis, hooks);
        try {
            WriteGuard.check(layout, locks.brokeStale());
            Recovery.removeStaleWork(layout);
            TransactionHooks th = null;
            if (hooks != null) {
                th = new TransactionHooks(hooks.runner(), new Info(TransactionHooks.newId(), name, layout.root()),
                        hooks.common(), hooks.out());
                fireRejectable(th, "pretxnopen");
            }
            Path journal = Recovery.journalFile(layout);
            Path backups = Recovery.journalBackupFile(layout);
            Path desc = layout.hgDir().resolve("journal.desc");
            int count = changelogCount(layout);
            StringBuilder d = new StringBuilder().append(count).append('\n').append(name).append('\n');
            for (String l : extraDescLines) {
                d.append(l).append('\n');
            }
            Files.write(desc, d.toString().getBytes(StandardCharsets.UTF_8));
            // create the lists anew instead of appending to leftovers
            Files.deleteIfExists(backups);
            Files.deleteIfExists(journal);
            OutputStream bo;
            OutputStream jo;
            try {
                bo = Files.newOutputStream(backups);
                bo.write("2\n".getBytes(StandardCharsets.US_ASCII));
                bo.flush();
                jo = Files.newOutputStream(journal);
            } catch (IOException | RuntimeException | Error e) {
                // nothing was changed yet; do not leave a half-made list (full disk)
                deleteSuppressing(backups, e);
                throw e;
            }
            Transaction t = new Transaction(layout, name, locks, journal, backups, desc, jo, bo);
            t.noteCreated(journal);
            t.noteCreated(backups);
            t.noteCreated(desc);
            t.applyCreateModes();
            if (th != null) {
                t.attachHooks(th);
            }
            return t;
        } catch (IOException | RuntimeException | Error e) {
            locks.close();
            throw e;
        }
    }

    /** Deletes a file, attaching a failure to {@code cause} as a suppressed exception. */
    private static void deleteSuppressing(Path f, Throwable cause) {
        try {
            Files.deleteIfExists(f);
        } catch (IOException e) {
            cause.addSuppressed(e);
        }
    }

    /** Transaction description given to the hook layer. */
    private record Info(String id, String name, Path repoRoot) implements TransactionHooks.Transaction {}

    private @Nullable TransactionHooks hooks;
    private final List<Callback> beforePretxnclose = new ArrayList<>();
    private final List<Callback> afterPretxnclose = new ArrayList<>();
    private final List<Callback> beforeTxnclose = new ArrayList<>();

    /**
     * Registers a callback run right before the {@code pretxnclose} hook (for example {@code pretxnclose-bookmark}, {@code pretxnclose-phase}). Runs only in a transaction that has hooks.
     *
     * @param c the callback
     */
    public void beforePretxnclose(Callback c) {
        beforePretxnclose.add(c);
    }

    /**
     * Registers a callback run right after the {@code pretxnclose} hook and before publication (for example the {@code tag} hook of a tag commit).
     *
     * @param c the callback
     */
    public void afterPretxnclose(Callback c) {
        afterPretxnclose.add(c);
    }

    /**
     * Registers a callback run after closing, right before the {@code txnclose} hook (for example {@code txnclose-bookmark}, {@code txnclose-phase}).
     *
     * @param c the callback
     */
    public void beforeTxnclose(Callback c) {
        beforeTxnclose.add(c);
    }

    /**
     * Wires the transaction hooks into the close callbacks: before closing the pending files are written and
     * {@code pretxnclose} may reject; after closing {@code txnclose} runs without being able to reject; on abort
     * {@code txnabort} runs.
     */
    private void attachHooks(TransactionHooks th) {
        this.hooks = th;
        onPreClose(tx -> {
            tx.writePendingFiles();
            for (Callback c : beforePretxnclose) {
                c.run(tx);
            }
            fireRejectable(th, "pretxnclose");
            for (Callback c : afterPretxnclose) {
                c.run(tx);
            }
        });
        onPostClose(tx -> {
            for (Callback c : beforeTxnclose) {
                c.run(tx);
            }
            fireQuiet(th, "txnclose");
        });
        onAbort(tx -> fireQuiet(th, "txnabort"));
    }

    /**
     * Returns the hook caller of this transaction, or {@code null} without hooks; higher-level operations use it to fire hooks such as {@code pretxnchangegroup}.
     *
     * @return the hook caller, or {@code null}
     */
    public @Nullable TransactionHooks hooks() {
        return hooks;
    }

    /** Fires a hook whose rejection aborts the operation; a rejection or an invalid hook configuration becomes a {@code HOOK} error. */
    private static void fireRejectable(TransactionHooks th, String type) throws IOException {
        HookResult r;
        try {
            r = th.fire(type, Map.of(), null);
        } catch (RepoFormatException e) {
            throw new TxnException(HgErrorKind.HOOK, "invalid hook configuration", null, e);
        }
        if (r.rejected()) {
            throw new TxnException(HgErrorKind.HOOK, String.valueOf(r.message()), null, r.cause());
        }
    }

    /** Fires a hook whose result is ignored (it cannot reject); only an invalid hook configuration is an error. */
    private static void fireQuiet(TransactionHooks th, String type) throws IOException {
        try {
            th.fire(type, Map.of(), null);
        } catch (RepoFormatException e) {
            throw new TxnException(HgErrorKind.HOOK, "invalid hook configuration", null, e);
        }
    }

    /** Returns the number of changelog revisions, zero when there is no changelog yet. */
    static int changelogCount(RepoLayout layout) throws IOException {
        Path idx = layout.storeDir().resolve("00changelog.i");
        if (!Files.exists(idx)) {
            return 0;
        }
        return Revlog.open(idx, layout.storeDir().resolve("00changelog.d")).count();
    }

    /**
     * Returns the repository layout.
     *
     * @return the layout
     */
    public RepoLayout layout() {
        return layout;
    }

    /**
     * Returns the transaction name.
     *
     * @return the name
     */
    public String name() {
        return name;
    }

    /**
     * Returns the real file of a logical store path (not yet encoded).
     *
     * @param logical the logical store path
     * @return the real file
     * @throws IOException see {@link #file}
     */
    public Path storeFile(String logical) throws IOException {
        return file(TxnPaths.STORE, logical);
    }

    /**
     * Returns the real file of a location ({@code ""} for the store, or {@code plain}) and a logical path.
     *
     * @param location {@code ""} for the store or {@code plain}
     * @param logical the logical path
     * @return the real file
     * @throws TxnException when the path is malformed, or, in a layout without a store, when its name would clash with another
     *     spelling on this file system
     */
    public Path file(String location, String logical) throws IOException {
        Path f = paths.resolve(location, logical.getBytes(StandardCharsets.ISO_8859_1));
        if (flatNames != null && TxnPaths.STORE.equals(location)) {
            flatNames.check(logical, f);
        }
        return f;
    }

    /**
     * Replaces {@code to} with the new content {@code from} created inside this transaction, by renaming.
     *
     * <p>An existing {@code to} keeps its permissions; a new one gets the new-file permissions derived from the store
     * directory. Hard links of {@code to} are broken because the name now refers to a new file.
     *
     * @param from the new content, a file created inside this transaction
     * @param to the file to replace
     * @throws IOException if the rename fails
     */
    public void moveOnto(Path from, Path to) throws IOException {
        if (FileOps.exists(to)) {
            CreateModes.copy(to, from);
        } else if (createModes != null) {
            createModes.applyFile(from);
        }
        FileOps.move(from, to);
    }

    /**
     * Registers a store file created outside the journal lists (nodemap data) so that its permissions follow the store directory at close time.
     *
     * @param f the new file
     */
    public void noteNewFile(Path f) {
        noteCreated(f);
    }

    /** Records the file {@code f} that this transaction will create, and the parent directories that do not exist yet, so their permissions can be set at close time. Existing ones are not recorded. */
    private void noteCreated(Path f) {
        if (createModes == null) {
            return;
        }
        createdFiles.add(f);
        Path top = f.startsWith(layout.storeDir()) ? layout.storeDir() : layout.hgDir();
        for (Path d = f.getParent(); d != null && !d.equals(top) && !FileOps.exists(d); d = d.getParent()) {
            createdDirs.add(d);
        }
    }

    /** Sets the permissions of the recorded new directories and files that exist now, from the store directory permissions. */
    private void applyCreateModes() {
        if (createModes == null) {
            return;
        }
        for (Path d : createdDirs) {
            if (FileOps.exists(d)) {
                createModes.applyDir(d);
            }
        }
        for (Path f : createdFiles) {
            if (FileOps.exists(f)) {
                createModes.applyFile(f);
            }
        }
    }

    /** Throws {@link IllegalStateException} when the transaction has been committed or aborted. */
    private void checkOpen() {
        if (done) {
            throw new IllegalStateException("transaction is finished");
        }
    }

    /**
     * Opens a segment in which several threads write in parallel, or closes it when {@code order} is {@code null}.
     *
     * <p>Lines of the lists inside a segment are written immediately, before the change they protect, but in the
     * {@code undo} made at close time they are arranged by the value {@code order} returns to the thread that writes the line,
     * so the result is the same on every run.
     *
     * @param order supplies the sort key for the calling thread's lines, or {@code null} to end the segment
     * @apiNote Call it only when no other thread of the segment is writing yet or all have finished.
     */
    public void setLineOrder(java.util.function.@Nullable LongSupplier order) {
        lineOrder = order;
        segment++;
    }

    /** Returns the rank of the next list line: the segment number in the high bits and the order key below it. */
    private long rank() {
        java.util.function.LongSupplier o = lineOrder;
        return segment << 40 | (o == null ? 0 : o.getAsLong() + 1);
    }

    /** A growing list of ranks. */
    private static final class LineRanks {
        private long[] ranks = new long[16];
        private int size;
        private boolean unsorted;

        void add(long rank) {
            if (size == ranks.length) {
                ranks = java.util.Arrays.copyOf(ranks, size * 2);
            }
            unsorted |= size > 0 && rank < ranks[size - 1];
            ranks[size++] = rank;
        }

        /** Returns the lines sorted by rank (a stable sort, ties keep the written order); the input itself when already in order or when the line count does not match the rank count. */
        <T> List<T> sorted(List<T> lines) {
            if (!unsorted || lines.size() != size) {
                return lines;
            }
            Integer[] at = new Integer[size];
            for (int i = 0; i < size; i++) {
                at[i] = i;
            }
            java.util.Arrays.sort(at, java.util.Comparator.comparingLong(i -> ranks[i]));
            List<T> out = new ArrayList<>(size);
            for (int i : at) {
                out.add(lines.get(i));
            }
            return out;
        }
    }

    /** Rewrites the lines of the closed {@code journal} (soon {@code undo}) in rank order. A temporary file and a rename are used, so a crash in the middle leaves the list intact. */
    private void orderJournal() throws IOException {
        if (!journalRanks.unsorted) {
            return;
        }
        String text = new String(Files.readAllBytes(journalFile), StandardCharsets.ISO_8859_1);
        List<String> lines = new ArrayList<>(journalRanks.size);
        for (int from = 0, to; (to = text.indexOf('\n', from)) >= 0; from = to + 1) {
            lines.add(text.substring(from, to + 1));
        }
        Path temp = journalFile.resolveSibling("journal.ordered");
        Files.deleteIfExists(temp); // a leftover of a dead process may be an unwritable file
        Files.write(temp, String.join("", journalRanks.sorted(lines)).getBytes(StandardCharsets.ISO_8859_1));
        FileOps.move(temp, journalFile);
    }

    /**
     * Prepares an append-only file for change: records its length before the change as one {@code journal} line, and replaces
     * it with a private copy when it has more than one hard link.
     *
     * @throws IOException if the journal line cannot be written or the link cannot be broken
     * @param logical the logical store path
     * @return the real file path
     * @apiNote Call before every append to a revlog or similar file. A missing file counts as length zero. A file is recorded
     *     only once per transaction.
     */
    public Path trackAppend(String logical) throws IOException {
        Path f = track(logical);
        FileOps.unlinkIfShared(f);
        return f;
    }

    /**
     * First half of {@link #trackAppend}: only records the length in the journal. Used when the file will be replaced by renaming, so hard links are not copied.
     *
     * @param logical the logical store path
     * @return the real file path
     * @throws IOException if the journal line cannot be written
     */
    public Path track(String logical) throws IOException {
        checkOpen();
        Path f = storeFile(logical);
        if (journaled.add(logical)) {
            if (!FileOps.exists(f)) {
                noteCreated(f);
            }
            long len = FileOps.exists(f) ? FileOps.size(f) : 0;
            journaledLength.put(logical, len);
            JournalFiles.appendLine(journalOut, journalFile, logical.getBytes(StandardCharsets.ISO_8859_1),
                    Long.toString(len).getBytes(StandardCharsets.US_ASCII));
            journalRanks.add(rank());
            changed = true;
        }
        return f;
    }

    /** The previous lengths that {@link #track} wrote to the journal (zero for a file that did not exist). */
    private final java.util.Map<String, Long> journaledLength = new java.util.HashMap<>();

    /**
     * Tells whether {@code logical} was empty or missing when this transaction first changed it, in which case a rollback
     * truncates it to zero and no backup copy is needed. {@code false} when it has not been recorded yet.
     *
     * @param logical the logical store path
     * @return {@code true} if it was empty or missing when first recorded
     */
    public boolean journaledEmpty(String logical) {
        Long len = journaledLength.get(logical);
        return len != null && len == 0;
    }

    /** Returns the backup copy name: {@code <prefix>.<file name>.bck} in the directory of the logical path. */
    static String backupName(String logical, String prefix) {
        int slash = logical.lastIndexOf('/');
        return logical.substring(0, slash + 1) + prefix + "." + logical.substring(slash + 1) + ".bck";
    }

    /**
     * Prepares a file that will be replaced as a whole (or a {@code .i} that switches from inline to split) for change.
     *
     * <p>If the file exists, a copy is made (a hard link, or a file copy when linking fails) and listed. If it does not exist,
     * a "did not exist" entry is listed. Done once per file.
     *
     * @throws IOException if the copy or the list line cannot be written
     * @param location {@code ""} for the store or {@code plain}
     * @param logical the logical path
     * @implNote The list line is written only after the copy is complete, so a crash never leaves an entry without its copy.
     *     When writing through a share, a {@code plain} file that did not exist is listed with an empty copy, which keeps the
     *     entry usable when the undo is applied from the other repository.
     */
    public void backup(String location, String logical) throws IOException {
        checkOpen();
        if (!backedUp.add(location + "\0" + logical)) {
            return;
        }
        Path f = file(location, logical);
        boolean plain = TxnPaths.PLAIN.equals(location);
        String copy = backupName(logical, "journal.backup");
        if (!FileOps.exists(f)) {
            noteCreated(f);
        }
        if (FileOps.exists(f)) {
            Path c = FileOps.tempSibling(file(location, copy), "");
            linkOrCopy(f, c);
            addBackupLine(location, logical, copy);
        } else if (plain && layout.isShared()) {
            Path c = FileOps.tempSibling(file(location, copy), "");
            Files.createDirectories(c.getParent());
            Files.write(c, new byte[0]);
            addBackupLine(location, logical, copy);
        } else {
            addBackupLine(location, logical, "");
        }
        changed = true;
    }

    /** Makes {@code dst} a hard link to {@code src}, or a copy when linking is not possible. */
    private static void linkOrCopy(Path src, Path dst) throws IOException {
        try {
            Files.createLink(dst, src);
        } catch (IOException | UnsupportedOperationException e) {
            FileOps.copyPrefix(src, dst, Files.size(src));
        }
    }

    /** Writes one line to {@code journal.backupfiles} (the fourth field is the constant {@code 0}) and remembers it for the undo list. */
    private void addBackupLine(String location, String file, String copy) throws IOException {
        JournalFiles.appendLine(backupOut, backupFile, location.getBytes(StandardCharsets.US_ASCII),
                file.getBytes(StandardCharsets.ISO_8859_1), copy.getBytes(StandardCharsets.ISO_8859_1), new byte[] {'0'});
        backupLines.add(location + "\0" + file + "\0" + copy + "\0" + "0");
        backupRanks.add(rank());
    }

    /**
     * Tells whether the truncation list ({@code journal}) has at least one entry; entries of the backup list do not count. The caller uses it to decide whether the two-line abort notice applies.
     *
     * @return {@code true} if there is at least one entry
     */
    public boolean hasTruncationEntries() {
        return !journaled.isEmpty();
    }

    /**
     * Lists a temporary file before it is created (an abort deletes it), removes a leftover with the same name, and returns the path.
     *
     * @param location {@code ""} for the store or {@code plain}
     * @param logical the logical path of the temporary file
     * @return the path of the temporary file
     * @throws IOException if the list line or the directories cannot be written
     */
    public Path newTemp(String location, String logical) throws IOException {
        checkOpen();
        Path t = file(location, logical);
        Files.deleteIfExists(t);
        Path parent = t.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        addBackupLine(location, "", logical);
        tempFiles.add(t);
        changed = true;
        return t;
    }

    /**
     * Schedules the new content of a file that is replaced as a whole, already complete in the temporary file {@code content},
     * at publication order {@code order}. The backup copy is made now; publication is a rename.
     *
     * @param order the publication order, one of the {@code ORDER_*} constants
     * @param location {@code ""} for the store or {@code plain}
     * @param logical the logical path of the target
     * @param content the temporary file with the complete new content
     * @param pendingName when not {@code null}, the name of a pending copy of the content that pre-close hooks can read
     * @throws TxnException of kind {@code BOOKMARK} for bookmarks written through a share, see {@code guardSharedBookmarks}
     */
    public void publishReplace(int order, String location, String logical, Path content, @Nullable String pendingName)
            throws IOException {
        guardSharedBookmarks(location, logical);
        backup(location, logical);
        Path target = file(location, logical);
        Action pending = null;
        if (pendingName != null) {
            pending = () -> {
                Path p = newTemp(location, pendingName);
                FileOps.copyPrefix(content, p, Files.size(content));
            };
        }
        addPublication(new Publication(order, () -> moveOnto(content, target), pending));
    }

    /**
     * Refuses a bookmark write through a share that shares the bookmark list with its source (listed as {@code bookmarks}, not
     * {@code bookmarksinstore}, in {@code .hg/shared}).
     *
     * @apiNote This is stricter than Mercurial. An undo of that shape cannot be rolled back because the {@code plain} location
     *     cannot name a file of the source repository (observed in Mercurial 7.2: such a bookmark write goes to the source repository and {@code hg rollback} does not restore it).
     * @implNote The error is thrown inside the transaction so that the whole request is rolled back.
     */
    private void guardSharedBookmarks(String location, String logical) throws IOException {
        if ("bookmarks".equals(logical) && "plain".equals(location) && layout.sharesBookmarksWithSource()) {
            throw new TxnException(HgErrorKind.BOOKMARK,
                    "cannot write bookmarks through a share that shares bookmarks with its source (use the source repository)");
        }
    }

    /**
     * Short form of the method above: writes the bytes to a temporary file and schedules that.
     *
     * @param order the publication order
     * @param location {@code ""} for the store or {@code plain}
     * @param logical the logical path of the target
     * @param content the new content
     * @param pendingName the name of a pending copy for pre-close hooks, or {@code null}
     * @throws IOException if the temporary file cannot be written
     */
    public void publishReplace(int order, String location, String logical, byte[] content, @Nullable String pendingName)
            throws IOException {
        guardSharedBookmarks(location, logical);
        Path t = newTemp(location, logical + ".tmp");
        Files.write(t, content);
        // the name of the temporary entry is the content file; publishing moves it away
        publishReplace(order, location, logical, t, pendingName);
    }

    /**
     * Schedules a write that changes {@code requires}, no later than the new changelog index, so a reader never sees an lfs or
     * largefiles revision without the matching requirement.
     *
     * @param publish the action that writes the new {@code requires}
     * @apiNote The caller must have made the backup of {@code requires} with {@link #backup} first.
     */
    public void addRequirementPublication(Action publish) {
        addPublication(ORDER_REQUIREMENTS, publish, null);
    }

    /**
     * Schedules a custom publication (for example the changelog index) at the given order; {@code pending}, when not {@code null}, creates the files that pre-close hooks read.
     *
     * @param order the publication order, one of the {@code ORDER_*} constants
     * @param publish the action that makes the change visible
     * @param pending creates the pending file for pre-close hooks, or {@code null}
     */
    public void addPublication(int order, Action publish, @Nullable Action pending) {
        checkOpen();
        publications.add(new Publication(order, publish, pending));
    }

    /** Adds a publication without checking whether the transaction is open. */
    private void addPublication(Publication p) {
        publications.add(p);
    }

    /**
     * Appends bytes to an append-only file such as {@code obsstore}, recording its length first; missing directories are created.
     *
     * @param logical the logical store path
     * @param data the bytes to append
     * @throws IOException if the length cannot be recorded or the bytes cannot be written
     */
    public void append(String logical, byte[] data) throws IOException {
        Path f = trackAppend(logical);
        Files.createDirectories(f.getParent());
        try (OutputStream o = Files.newOutputStream(f, java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND)) {
            o.write(data);
        }
    }

    /**
     * Registers a pre-close callback that runs before {@code pretxnclose} (for the typed hooks {@code pretxnclose-phase} and {@code pretxnclose-bookmark}).
     *
     * @param c the callback
     */
    public void onPreCloseEarly(Callback c) {
        earlyPreClose.add(c);
    }

    /**
     * Registers a post-close callback that runs before {@code txnclose} (for {@code txnclose-phase} and {@code txnclose-bookmark}).
     *
     * @param c the callback
     */
    public void onPostCloseEarly(Callback c) {
        earlyPostClose.add(c);
    }

    /**
     * Registers a callback run before the publications at commit; an exception aborts the transaction.
     *
     * @param c the callback
     */
    public void onPreClose(Callback c) {
        preClose.add(c);
    }

    /**
     * Registers a finishing step run after the commit point, only if the repository changed, and before the locks are released
     * (for example refreshing the branch cache). A failure is only logged and does not change the command result.
     *
     * @param c the callback
     */
    public void onCommittedLocked(Callback c) {
        lockedPostCommit.add(c);
    }

    /**
     * Registers a callback run after commit and after the locks are released; a failure is only logged.
     *
     * @param c the callback
     */
    public void onPostClose(Callback c) {
        postClose.add(c);
    }

    /**
     * Registers a callback run when the transaction is aborted, before the files are restored.
     *
     * @param c the callback
     */
    public void onAbort(Callback c) {
        onAbort.add(c);
    }

    /**
     * Registers an abort callback that runs before those of {@link #onAbort}, for output that must precede the {@code txnabort} hook (such as the line {@code transaction abort!}).
     *
     * @param c the callback
     */
    public void onAbortFirst(Callback c) {
        onAbort.add(0, c);
    }

    /**
     * Registers a callback run on abort <b>after</b> the lists have been applied, for example to remove directories that are
     * empty only once the restore has deleted their files. An abort goes on even if the restore did not finish or the callback
     * fails.
     *
     * @param c the callback
     */
    public void onAbortRestored(Callback c) {
        afterRestore.add(c);
    }

    /**
     * Creates the pending files (new changesets, phases, bookmarks) that pre-close hooks read through the pending-changes mechanism.
     *
     * @throws IOException if a pending file cannot be written
     */
    public void writePendingFiles() throws IOException {
        for (Publication p : publications) {
            if (p.pending != null) {
                p.pending.run();
                if (hooks != null) {
                    hooks.pendingWritten();
                }
            }
        }
    }

    /**
     * Commits: runs the pre-close callbacks, publishes in order, closes the lists, makes the undo (the commit point), cleans up,
     * releases the locks, and runs the post-close callbacks.
     *
     * @throws IOException if anything before the commit point fails; the transaction is then rolled back and the failure is
     *     rethrown (a failure of the rollback itself is attached as suppressed)
     * @apiNote After the commit point nothing is thrown: later failures, including out-of-memory, are logged and each step is
     *     skipped on its own. A transaction that changed nothing deletes its lists instead of leaving an undo.
     * @implNote Pending files are written before the early pre-close callbacks so that hooks of typed changes see the state
     *     before closing. The journal is reordered and the permissions of new files are applied before the undo is made.
     */
    public void commit() throws IOException {
        checkOpen();
        try {
            io.github.search5.hg4j.internal.query.HeapInjection.point("txn.commit");
            if (hooks != null && !earlyPreClose.isEmpty()) {
                writePendingFiles(); // lets a hg run by the pretxnclose-bookmark or -phase hook see the state before closing
            }
            for (Callback c : earlyPreClose) {
                c.run(this);
            }
            for (Callback c : preClose) {
                c.run(this);
            }
            List<Publication> order = new ArrayList<>(publications);
            order.sort((a, b) -> Integer.compare(a.order, b.order));
            for (Publication p : order) {
                p.publish.run();
            }
            journalOut.close();
            backupOut.close();
            orderJournal();
            applyCreateModes();
            if (changed) {
                Undo.makeUndo(layout, journalFile, backupFile, journalDesc, backupRanks.sorted(backupLines));
                if (createModes != null) {
                    createModes.applyFile(Undo.backupFiles(layout)); // a file created at this moment
                }
            } else {
                Files.deleteIfExists(backupFile);
                Files.deleteIfExists(journalFile);
                Files.deleteIfExists(journalDesc);
            }
        } catch (IOException | RuntimeException | Error e) {
            abortAfter(e);
            throw e;
        }
        done = true;
        // past the commit point: later failures (including low memory) must not turn the published result into a failure; skip them one by one
        if (changed) {
            for (Callback c : lockedPostCommit) {
                committedStep(() -> c.run(this));
            }
        }
        committedStep(locks::close);
        committedStep(() -> io.github.search5.hg4j.internal.query.HeapInjection.point("txn.postclose"));
        for (Callback c : earlyPostClose) {
            committedStep(() -> c.run(this));
        }
        for (Callback c : postClose) {
            committedStep(() -> c.run(this));
        }
    }

    /** One finishing step after the commit point. */
    @FunctionalInterface
    public interface Step {
        /**
         * Runs the step.
         *
         * @throws IOException on I/O failure; it is logged and ignored by {@link #committedStep}
         */
        void run() throws IOException;
    }

    /**
     * Runs a finishing step after the change is already published: a failure, even out-of-memory, is only logged and never reported to the caller.
     *
     * @param step the step to run
     */
    public static void committedStep(Step step) {
        try {
            step.run();
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "a step after the commit failed", e);
        } catch (OutOfMemoryError e) {
            LOG.log(System.Logger.Level.WARNING, "a step after the commit failed: not enough memory");
        }
    }

    /** Aborts after a failed commit; a failure of the abort is attached to {@code cause} as suppressed. */
    private void abortAfter(Throwable cause) {
        try {
            abort();
        } catch (IOException | RuntimeException | Error e) {
            if (e != cause) {
                cause.addSuppressed(e);
            }
        }
    }

    /**
     * Aborts: applies the lists to restore the previous state, removes temporary files, and releases the locks. Does nothing if
     * the transaction is already finished.
     *
     * @throws TxnException of kind {@code ROLLBACK_INCOMPLETE} when the restore failed (run {@code recover}); the locks are
     *     released anyway
     * @throws Error an {@code Error} (such as out-of-memory) raised by a callback is rethrown after the restore, with a restore
     *     failure attached as suppressed
     * @implNote The abort always runs to the end: the interrupt flag is cleared while it runs and set again afterwards, and no
     *     callback failure prevents the restore. The order is: abort callbacks, close the list streams, apply the lists, delete
     *     the description, run the after-restore callbacks, release the locks.
     */
    public void abort() throws IOException {
        if (done) {
            return;
        }
        done = true;
        boolean interrupted = Thread.interrupted();
        IOException failure = null;
        Error error = null;
        try {
            try {
                for (Callback c : onAbort) {
                    try {
                        c.run(this);
                    } catch (IOException | RuntimeException e) {
                        // a failing abort callback must not prevent the restore
                    } catch (Error e) {
                        error = e; // even low memory must not prevent the restore; rethrown after it
                    }
                }
                closeQuietly(journalOut);
                closeQuietly(backupOut);
                TxnApply.apply(paths, journalFile, backupFile);
                Files.deleteIfExists(journalDesc);
                for (Callback c : afterRestore) {
                    try {
                        c.run(this);
                    } catch (IOException | RuntimeException e) {
                        // a failing cleanup does not change the restored result
                    } catch (Error e) {
                        error = e;
                    }
                }
            } catch (IOException | RuntimeException e) {
                failure = new TxnException(HgErrorKind.ROLLBACK_INCOMPLETE,
                        "transaction abort failed; run recover to clean up", null, e);
            }
        } finally {
            locks.close();
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        if (error != null) {
            if (failure != null) {
                error.addSuppressed(failure);
            }
            throw error;
        }
        if (failure != null) {
            throw failure;
        }
    }

    private static void closeQuietly(OutputStream o) {
        try {
            o.close();
        } catch (IOException e) {
            // already closed or cannot be closed
        }
    }

    /** Aborts the transaction unless it has been committed or aborted. */
    @Override
    public void close() throws IOException {
        if (!done) {
            abort();
        }
    }
}
