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
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.jspecify.annotations.Nullable;

/**
 * Undoes the last committed transaction using the {@code undo} data that {@link Undo} left behind.
 *
 * @apiNote Takes both repository locks and blocks up to the given wait. A leftover {@code journal} is refused with
 *     {@code ABANDONED}; run {@link Recovery#recover} first.
 */
public final class Rollback {
    private Rollback() {}

    /**
     * The result of a rollback.
     *
     * @param applied {@code false} when there was no {@code undo} (nothing known, nothing done); {@code true} otherwise, including a dry run
     *     that found one
     * @param transactionName the name of the undone transaction from {@code undo.desc}, or empty
     * @param tipAfter the changelog tip revision after the rollback (for a dry run, as recorded in the description); {@code -1}
     *     when unknown
     * @param bookmarksNotRolledBack whether the bookmarks file was left as it is instead of being rolled back
     * @param bookmarksPreservedAs the name of the file under which bookmarks that had to be dropped were preserved, or
     *     {@code null}
     */
    public record Result(boolean applied, String transactionName, int tipAfter, boolean bookmarksNotRolledBack,
                         @Nullable String bookmarksPreservedAs) {}

    /**
     * Applies {@code undo}.
     *
     * @param layout the repository
     * @param lockWaitMillis how long to wait for the locks, in milliseconds
     * @param dryRun when {@code true} only report what would be undone and change nothing
     * @return the outcome
     * @throws TxnException of kind {@code ABANDONED} when a {@code journal} exists, or a lock or validation error
     * @throws IOException on I/O failure
     * @implNote Before applying, {@code undo} and its backup list are converted into a leftover transaction (journal), so a
     *     crash in the middle can be finished by {@code recover}. The conversion copies the list to a temporary name first and
     *     renames it, and renames {@code undo} to {@code journal} last; before that rename, which cannot be undone, the
     *     {@code undo} data is intact.
     */
    @SuppressWarnings("try")
    public static Result rollback(RepoLayout layout, long lockWaitMillis, boolean dryRun) throws IOException {
        return rollback(layout, lockWaitMillis, dryRun, null);
    }

    /**
     * Same as above, running the lock hooks {@code prewlock} and {@code prelock} from {@code hooks} (may be {@code null}).
     *
     * @param layout the repository
     * @param lockWaitMillis how long to wait for the locks, in milliseconds
     * @param dryRun when {@code true} only report what would be undone
     * @param hooks the hook set, or {@code null}
     * @return the outcome
     * @throws IOException see {@link #rollback(RepoLayout, long, boolean)}
     */
    @SuppressWarnings("try")
    public static Result rollback(RepoLayout layout, long lockWaitMillis, boolean dryRun, @Nullable TxnHooks hooks)
            throws IOException {
        try (StoreLocks locks = StoreLocks.acquire(layout, lockWaitMillis, hooks)) {
            Path journal = Recovery.journalFile(layout);
            if (FileOps.exists(journal)) {
                throw new TxnException(HgErrorKind.ABANDONED,
                        "abandoned transaction found (run recover to clean up transaction)");
            }
            Path undo = WriteGuard.undoFile(layout);
            if (!FileOps.exists(undo)) {
                return new Result(false, "", -1, false, null);
            }
            Path desc = Undo.desc(layout);
            String name = "";
            int tip = -1;
            if (Files.exists(desc)) {
                String[] l = new String(Files.readAllBytes(desc), StandardCharsets.UTF_8).split("\n", -1);
                try {
                    tip = Integer.parseInt(l[0].strip()) - 1;
                } catch (NumberFormatException e) {
                    tip = -1;
                }
                name = l.length > 1 ? l[1] : "";
            }
            if (dryRun) {
                return new Result(true, name, tip, false, null);
            }
            TxnPaths paths = new TxnPaths(layout);
            Path undoList = Undo.backupFiles(layout);
            Path journalList = Recovery.journalBackupFile(layout);
            TxnApply.validate(paths, undo, undoList, true);
            // turn undo into a leftover transaction; a crash before the rename (the point of no return) leaves undo intact
            Path tmp = FileOps.tempSibling(journalList, ".tmp");
            if (Files.exists(undoList)) {
                Files.copy(undoList, tmp);
            } else {
                Files.write(tmp, new byte[0]);
            }
            FileOps.move(tmp, journalList);
            FileOps.move(undo, journal);
            Files.deleteIfExists(undoList);
            TxnApply.Report report = TxnApply.applyLeftover(paths, journal, journalList, true);
            Files.deleteIfExists(desc);
            Files.deleteIfExists(Recovery.rollbackMarker(layout));
            int after = Transaction.changelogCount(layout) - 1;
            return new Result(true, name, after, report.bookmarksSkipped(), report.bookmarksPreservedAs());
        }
    }

    /**
     * Tells whether the marker of an interrupted rollback exists.
     *
     * @param layout the repository
     * @return {@code true} if the marker exists
     */
    public static boolean hasIncompleteMarker(RepoLayout layout) {
        return FileOps.exists(Recovery.rollbackMarker(layout));
    }

}
