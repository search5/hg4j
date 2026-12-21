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

import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Turns a committed transaction into the data for the next {@code rollback}: the {@code journal} becomes {@code store/undo},
 * the backup list becomes {@code undo.backupfiles}, and the description becomes {@code undo.desc}.
 *
 * @implNote The file formats are those of Mercurial, so that either tool can roll back the other's last transaction.
 */
final class Undo {
    private Undo() {}

    /** Returns the {@code store/undo.backupfiles} file. */
    static Path backupFiles(RepoLayout layout) {
        return layout.storeDir().resolve("undo.backupfiles");
    }

    /** Returns the {@code .hg/undo.desc} file. */
    static Path desc(RepoLayout layout) {
        return layout.hgDir().resolve("undo.desc");
    }

    /**
     * Returns the name prefix of an undo backup copy.
     *
     * @implNote A {@code plain} entry written through a share has its copy in the {@code .hg} of the sharing repository. It gets
     *     a different prefix so that a stale copy of the same name left by an earlier operation of the source repository is
     *     never restored in its place. The name is written into the list, so Mercurial reads it back unchanged.
     */
    private static String undoCopyPrefix(RepoLayout layout, String location) {
        return layout.isShared() && TxnPaths.PLAIN.equals(location) ? "undo.backup.share" : "undo.backup";
    }

    /**
     * Deletes the previous undo set: {@code store/undo} first, then the backup copies named in {@code undo.backupfiles}, the
     * list itself and {@code undo.desc}.
     *
     * @implNote {@code store/undo} goes first so that a crash in the middle never leaves a valid-looking undo whose copies are
     *     missing. Copies named in an unreadable old list may stay behind.
     */
    static void removeOld(RepoLayout layout) throws IOException {
        TxnPaths paths = new TxnPaths(layout);
        Files.deleteIfExists(WriteGuard.undoFile(layout));
        Path list = backupFiles(layout);
        if (Files.exists(list)) {
            try {
                for (JournalFiles.Backup b : JournalFiles.readBackups(list)) {
                    if (b.backup().length > 0 && b.file().length > 0) {
                        Files.deleteIfExists(paths.resolve(b.location(), b.backup()));
                    }
                }
            } catch (IOException e) {
                // copies named in an unreadable old list may remain
            }
            Files.deleteIfExists(list);
        }
        Files.deleteIfExists(desc(layout));
    }

    /**
     * Creates the new undo set and renames {@code journal} to {@code undo}; the rename is the commit point.
     *
     * @param layout the repository
     * @param journal the {@code journal} file of the finished transaction
     * @param journalBackups the {@code journal.backupfiles} file
     * @param journalDesc the pending description file that becomes {@code undo.desc}
     * @param lines the backup list lines of the transaction (location, file, copy and a fourth field, NUL separated)
     * @throws IOException if the undo set cannot be built; before the commit point the old state is only partly removed, so the
     *     caller still rolls back from the journal
     * @implNote Copies are first made as hard links named {@code undo.backup.*.bck} (a file copy when linking fails) and the
     *     journal-side copies are deleted after the commit point. Entries without a file name are only temporary copies and are
     *     deleted afterwards without being listed. From the rename on, a failure to delete is swallowed through
     *     {@code Transaction.committedStep}: throwing there would make the caller roll back from the leftover list and mix it
     *     with what is already committed.
     */
    static void makeUndo(RepoLayout layout, Path journal, Path journalBackups, Path journalDesc, List<String> lines)
            throws IOException {
        TxnPaths paths = new TxnPaths(layout);
        removeOld(layout);
        ByteArrayOutputStream list = new ByteArrayOutputStream();
        list.writeBytes("2\n".getBytes(StandardCharsets.US_ASCII));
        List<Path> journalCopies = new ArrayList<>();
        List<Path> temps = new ArrayList<>();
        for (String line : lines) {
            String[] f = line.split("\0", -1);
            String loc = f[0];
            String file = f[1];
            String copy = f[2];
            if (file.isEmpty()) {
                temps.add(paths.resolve(loc, copy.getBytes(StandardCharsets.ISO_8859_1)));
                continue;
            }
            String undoCopy = copy.isEmpty() ? "" : Transaction.backupName(file, undoCopyPrefix(layout, loc));
            list.writeBytes((loc + "\0" + file + "\0" + undoCopy + "\0" + f[3] + "\n").getBytes(StandardCharsets.ISO_8859_1));
            if (!copy.isEmpty()) {
                Path src = paths.resolve(loc, copy.getBytes(StandardCharsets.ISO_8859_1));
                Path dst = paths.resolve(loc, undoCopy.getBytes(StandardCharsets.ISO_8859_1));
                Files.deleteIfExists(dst);
                try {
                    Files.createLink(dst, src);
                } catch (IOException | UnsupportedOperationException e) {
                    FileOps.copyPrefix(src, dst, Files.size(src));
                }
                journalCopies.add(src);
            }
        }
        Files.write(backupFiles(layout), list.toByteArray());
        FileOps.move(journalDesc, desc(layout));
        FileOps.move(journal, WriteGuard.undoFile(layout)); // commit point
        // everything below is already committed: see the implementation note about swallowed failures
        Transaction.committedStep(() -> Files.deleteIfExists(journalBackups));
        journalCopies.addAll(temps);
        for (Path p : journalCopies) {
            Transaction.committedStep(() -> Files.deleteIfExists(p));
        }
    }
}
