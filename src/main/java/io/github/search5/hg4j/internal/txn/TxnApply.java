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
import io.github.search5.hg4j.internal.txn.JournalFiles.Backup;
import io.github.search5.hg4j.internal.txn.JournalFiles.Length;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import org.jspecify.annotations.Nullable;
import java.util.Map;
import java.util.Set;

/**
 * Applies a {@code journal} (or {@code undo}) together with its backup list, returning the files to their state before the
 * transaction.
 *
 * <p>The steps are: truncate the files that are not restored from a copy, restore copies, delete files that did not exist and
 * temporary files, truncate the restored files, and finally delete the lists and the copies. The whole input is validated
 * before anything is changed, so a malformed journal leaves the repository untouched.
 *
 * @implNote Each step is idempotent, so applying the same leftover again after a crash converges to the same state. The list
 *     files are deleted only after all data steps are done, so they stay available for another attempt until the end. The
 *     changelog index {@code 00changelog.i} is always handled first among the truncations: the new changesets must disappear
 *     before phase or bookmark data is restored, otherwise a reader could see a new changeset with an old phase (a secret
 *     changeset as public). When the index itself is restored from a copy (an inline changelog, a split switch), the restore
 *     step handles it.
 */
final class TxnApply {
    private static final long ABSENT = -1;
    /** Tolerance that lets a file written at nearly the same moment as the journal (within the file system's time resolution) count as written by the transaction. */
    private static final long MTIME_SLACK_MILLIS = 2000;

    /** Fault-injection hook for tests; called right before every step that changes a file. */
    static volatile Runnable probe = () -> { };

    private TxnApply() {}

    /**
     * Result of an application.
     *
     * @param bookmarksSkipped whether a {@code bookmarks} entry that belongs to another working repository (a share) was left
     *     alone
     * @param bookmarksPreservedAs the name of the file under which the current bookmarks were saved before being deleted, or
     *     {@code null}
     */
    record Report(boolean bookmarksSkipped, @Nullable String bookmarksPreservedAs) {}

    /** Applies for an in-process abort: the files to delete were created by this very transaction, so nothing is preserved. */
    static void apply(TxnPaths paths, Path journal, Path backupfiles) throws IOException {
        apply(paths, journal, backupfiles, false, false);
    }

    /**
     * Applies an {@code undo} or {@code journal} left on disk (rollback and recover). A {@code bookmarks} file that would be
     * deleted is saved first, see {@link #preserveCopy}.
     *
     * @param lenient {@code true} when applying {@code undo}, see {@link #apply}
     */
    static Report applyLeftover(TxnPaths paths, Path journal, Path backupfiles, boolean lenient) throws IOException {
        return apply(paths, journal, backupfiles, lenient, true);
    }

    /**
     * Validates and applies the journal.
     *
     * @param lenient for applying {@code undo}: a missing copy of a working-copy file ({@code dirstate*}, {@code branch}) is
     *     skipped instead of being an error, because an undo written through a share keeps those copies elsewhere
     * @param preserve whether a {@code bookmarks} file about to be deleted is saved first
     * @throws TxnException of kind {@code CORRUPT} for a malformed or inconsistent journal; nothing is changed then
     */
    private static Report apply(TxnPaths paths, Path journal, Path backupfiles, boolean lenient, boolean preserve)
            throws IOException {
        List<Length> lengths = Files.exists(journal) ? JournalFiles.readJournal(journal) : List.of();
        List<Backup> backups = JournalFiles.readBackups(backupfiles);
        Plan plan = plan(paths, journal, lengths, backups, lenient);
        String preservedAs = null;
        if (preserve) {
            Path bookmarks = paths.resolve(TxnPaths.PLAIN, "bookmarks".getBytes(StandardCharsets.ISO_8859_1));
            if (plan.deletes.contains(bookmarks)) {
                preservedAs = preserveCopy(bookmarks);
            }
        }
        // 0. truncate the changelog index first (see the class note); a restored index is handled in step 1
        Map<Path, Path> restored = new HashMap<>();
        for (Backup b : plan.restores) {
            restored.put(paths.resolve(b.location(), b.file()), paths.resolve(b.location(), b.backup()));
        }
        // truncate every file that is not restored from a copy now: freeing the appended data first lets step 1 work on a full disk
        List<Length> early = new ArrayList<>(lengths);
        early.sort((a, b) -> Boolean.compare(!isChangelogIndex(a), !isChangelogIndex(b)));
        for (Length l : early) {
            Path f = paths.resolve(TxnPaths.STORE, l.path());
            if (FileOps.exists(f) && !restored.containsKey(f)) {
                probe.run();
                FileOps.truncate(f, l.length());
            }
        }
        // 1. restore copies, delete files that did not exist and temporary files
        for (Backup b : plan.restores) {
            probe.run();
            FileOps.restoreFrom(paths.resolve(b.location(), b.backup()), paths.resolve(b.location(), b.file()));
        }
        for (Path p : plan.deletes) {
            probe.run();
            Files.deleteIfExists(p);
        }
        // 2. truncate to the recorded lengths, 00changelog.i first
        List<Length> ordered = new ArrayList<>(lengths);
        ordered.sort((a, b) -> Boolean.compare(!isChangelogIndex(a), !isChangelogIndex(b)));
        for (Length l : ordered) {
            Path f = paths.resolve(TxnPaths.STORE, l.path());
            if (!FileOps.exists(f)) {
                continue;
            }
            probe.run();
            Path backup = restored.get(f);
            if (backup == null) {
                FileOps.truncate(f, l.length());
            } else {
                FileOps.truncateRestored(f, backup, l.length());
            }
        }
        // 3. delete the lists, then the copies
        probe.run();
        Files.deleteIfExists(backupfiles);
        probe.run();
        Files.deleteIfExists(journal);
        for (Backup b : plan.restores) {
            probe.run();
            Files.deleteIfExists(paths.resolve(b.location(), b.backup()));
        }
        return new Report(plan.bookmarksSkipped, preservedAs);
    }

    /**
     * Saves the content of {@code file} as {@code <name>.rollback.bak}, or {@code <name>.rollback.N.bak} when a file with
     * different content already has that name.
     *
     * @return the name of the saved file (an existing identical one is reused), or {@code null} for a missing or empty file
     * @implNote The {@code .hg} directory holds no evidence of which repository wrote the undo, so the file is saved before it
     *     is deleted. The copy is written to a temporary name with a synchronous write and renamed into place.
     */
    private static @Nullable String preserveCopy(Path file) throws IOException {
        if (!Files.isRegularFile(file) || Files.size(file) == 0) {
            return null;
        }
        byte[] content = Files.readAllBytes(file);
        for (int n = 0; ; n++) {
            Path target = file.resolveSibling(file.getFileName() + ".rollback" + (n == 0 ? "" : "." + n) + ".bak");
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                probe.run();
                Path tmp = FileOps.tempSibling(target, ".tmp");
                Files.write(tmp, content, StandardOpenOption.CREATE_NEW, StandardOpenOption.SYNC);
                FileOps.move(tmp, target);
                return target.getFileName().toString();
            }
            if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && Arrays.equals(Files.readAllBytes(target), content)) {
                return target.getFileName().toString();
            }
        }
    }

    /** Validates the journal and backup list without changing anything; throws {@link TxnException} on a problem. */
    static void validate(TxnPaths paths, Path journal, Path backupfiles, boolean lenient) throws IOException {
        plan(paths, journal, Files.exists(journal) ? JournalFiles.readJournal(journal) : List.of(),
                JournalFiles.readBackups(backupfiles), lenient);
    }

    /** Tells whether the entry names the changelog index {@code 00changelog.i}. */
    private static boolean isChangelogIndex(Length l) {
        return "00changelog.i".equals(new String(l.path(), StandardCharsets.ISO_8859_1));
    }

    /** Tells whether the entry is a {@code plain} bookmarks entry written through a share by this library (its copy name starts with {@code undo.backup.share.}). */
    private static boolean isShareBookmarks(Backup b) {
        return TxnPaths.PLAIN.equals(b.location()) && "bookmarks".equals(new String(b.file(), StandardCharsets.ISO_8859_1))
                && new String(b.backup(), StandardCharsets.ISO_8859_1).startsWith("undo.backup.share.");
    }

    /** Tells whether the entry is a {@code plain} working-copy file, {@code branch} or {@code dirstate*}. */
    private static boolean isWorkingCopyFile(Backup b) {
        if (!TxnPaths.PLAIN.equals(b.location())) {
            return false;
        }
        String f = new String(b.file(), StandardCharsets.ISO_8859_1);
        return f.equals("branch") || f.startsWith("dirstate");
    }

    /**
     * Tells whether a copy of a working-copy file is missing from this {@code .hg}. If so, the undo was written by another working
     * repository (a share), the "bookmarks did not exist" entry describes that repository, and the bookmarks file here was not
     * created by this transaction. The copies of a transaction of this repository are always present here.
     */
    private static boolean lacksWorkingCopyCopy(TxnPaths paths, List<Backup> backups) throws IOException {
        for (Backup b : backups) {
            if (isWorkingCopyFile(b) && b.file().length > 0 && b.backup().length > 0
                    && !Files.isRegularFile(paths.resolve(b.location(), b.backup()))) {
                return true;
            }
        }
        return false;
    }

    /** The validated work list: copies to restore, files to delete, and whether a bookmarks entry was skipped. */
    private record Plan(List<Backup> restores, List<Path> deletes, boolean bookmarksSkipped) {}

    /**
     * Tells whether the file named by a "bookmarks did not exist" entry is older than the transaction.
     *
     * @implNote A file created by the transaction is written after the journal. If it is older by more than
     *     {@link #MTIME_SLACK_MILLIS}, the undo was written through a share and is now applied in the source repository, where
     *     deleting the file would lose all bookmarks of the source.
     */
    private static boolean olderThanTransaction(Path file, Path journal) throws IOException {
        return Files.exists(file) && Files.exists(journal)
                && Files.getLastModifiedTime(journal).toMillis() - Files.getLastModifiedTime(file).toMillis() > MTIME_SLACK_MILLIS;
    }

    /**
     * Validates the journal and builds the work list.
     *
     * @implNote Checks, in order for each backup entry: a copy that is named but missing is an error (except for working-copy
     *     files and share bookmarks when lenient, which are skipped); an entry with a file and no copy means the file did not
     *     exist and is deleted (a bookmarks file that belongs to another repository is skipped instead); an entry with only a
     *     copy is a temporary file to delete. For repeated entries of the same file the first one counts. Finally every
     *     recorded truncation length must be reachable: it may not exceed the size the file will have after the restores
     *     (a virtual size is tracked for restored and deleted files), otherwise the journal is reported as corrupt.
     */
    private static Plan plan(TxnPaths paths, Path journal, List<Length> lengths, List<Backup> backups, boolean lenient)
            throws IOException {
        boolean bookmarksSkipped = false;
        List<Backup> restores = new ArrayList<>();
        List<Path> deletes = new ArrayList<>();
        Map<Path, Long> virtual = new HashMap<>();
        Set<Path> seen = new HashSet<>();
        boolean writtenElsewhere = lenient && lacksWorkingCopyCopy(paths, backups);
        for (Backup b : backups) {
            boolean hasFile = b.file().length > 0;
            boolean hasBackup = b.backup().length > 0;
            if (hasFile && hasBackup) {
                Path src = paths.resolve(b.location(), b.backup());
                Path dst = paths.resolve(b.location(), b.file());
                if (!Files.isRegularFile(src)) {
                    if (lenient && isWorkingCopyFile(b)) {
                        continue;
                    }
                    if (lenient && isShareBookmarks(b)) {
                        // an undo written through a share is applied from the source repository: do not touch its bookmarks
                        bookmarksSkipped = true;
                        continue;
                    }
                    throw new TxnException(HgErrorKind.CORRUPT, "journal backup copy is missing");
                }
                if (seen.add(dst)) {
                    virtual.put(dst, Files.size(src));
                    restores.add(b);
                }
            } else if (hasFile) {
                Path dst = paths.resolve(b.location(), b.file());
                if (TxnPaths.PLAIN.equals(b.location()) && "bookmarks".equals(new String(b.file(), StandardCharsets.ISO_8859_1))
                        && (writtenElsewhere && Files.exists(dst) || olderThanTransaction(dst, journal))) {
                    bookmarksSkipped = true;
                    continue;
                }
                if (seen.add(dst)) {
                    virtual.put(dst, ABSENT);
                    deletes.add(dst);
                }
            } else if (hasBackup) {
                deletes.add(paths.resolve(b.location(), b.backup()));
            }
        }
        for (Length l : lengths) {
            Path f = paths.resolve(TxnPaths.STORE, l.path());
            long eff = virtual.containsKey(f) ? virtual.get(f) : FileOps.exists(f) ? Files.size(f) : ABSENT;
            if (l.length() > 0 && (eff == ABSENT || eff < l.length())) {
                throw new TxnException(HgErrorKind.CORRUPT, "journal asks to truncate a file to a length it does not have");
            }
        }
        return new Plan(restores, deletes, bookmarksSkipped);
    }
}
