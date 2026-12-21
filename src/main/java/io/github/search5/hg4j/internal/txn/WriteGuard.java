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
import io.github.search5.hg4j.internal.txn.JournalFiles.Length;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * The check that a write operation makes right after it obtains the locks: a leftover transaction, or a repository whose
 * rollback was interrupted.
 *
 * @apiNote Reads do not make this check. The check is meant to be called with both repository locks held.
 */
public final class WriteGuard {
    private WriteGuard() {}

    /** Returns the {@code store/undo} file. */
    static Path undoFile(RepoLayout layout) {
        return layout.storeDir().resolve("undo");
    }

    /**
     * Refuses the write when the repository is not in a consistent state.
     *
     * @param layout the repository
     * @param brokeStale whether acquiring the locks broke a stale lock, which suggests that a writer died
     * @throws TxnException of kind {@code ABANDONED} when a {@code journal} exists, or {@code ROLLBACK_INCOMPLETE} when the
     *     incomplete-rollback marker exists or can be inferred from the undo file
     * @throws IOException if the marker cannot be written
     * @implNote The repository is not changed by a refusal, except that the incomplete-rollback marker is created when a stale
     *     lock was broken and the undo lengths look half rolled back.
     */
    public static void check(RepoLayout layout, boolean brokeStale) throws IOException {
        if (FileOps.exists(Recovery.journalFile(layout))) {
            throw new TxnException(HgErrorKind.ABANDONED, "abandoned transaction found (run recover to clean up transaction)");
        }
        Path marker = Recovery.rollbackMarker(layout);
        if (FileOps.exists(marker)) {
            throw incomplete();
        }
        if (brokeStale && FileOps.exists(undoFile(layout)) && looksHalfRolledBack(layout)) {
            Files.write(marker, new byte[0]);
            throw incomplete();
        }
    }

    /** Builds the refusal for an interrupted rollback. */
    private static TxnException incomplete() {
        return new TxnException(HgErrorKind.ROLLBACK_INCOMPLETE,
                "repository has an interrupted rollback; finish it with the library rollback or hg rollback, then run the library recover to clear the marker and verify the repository");
    }

    /**
     * Tells whether a rollback was interrupted half way: some files named in {@code store/undo} already have the recorded length
     * while others are still longer. A missing file counts as length zero. An unreadable or malformed undo file gives
     * {@code false}.
     */
    static boolean looksHalfRolledBack(RepoLayout layout) {
        try {
            List<Length> lens = JournalFiles.readJournal(undoFile(layout));
            TxnPaths paths = new TxnPaths(layout);
            boolean equal = false;
            boolean longer = false;
            for (Length l : lens) {
                Path f = paths.resolve(TxnPaths.STORE, l.path());
                long actual = FileOps.exists(f) ? FileOps.size(f) : 0;
                if (actual == l.length()) {
                    equal = true;
                } else if (actual > l.length()) {
                    longer = true;
                }
            }
            return equal && longer;
        } catch (IOException e) {
            return false;
        }
    }
}
