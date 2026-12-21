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
package io.github.search5.hg4j.internal.admin;

import io.github.search5.hg4j.internal.changelog.Changelog;
import io.github.search5.hg4j.internal.format.ChangesetData;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.store.StoreFiles;
import io.github.search5.hg4j.internal.store.StorePathEncoder;
import io.github.search5.hg4j.internal.txn.StoreLocks;
import io.github.search5.hg4j.internal.txn.Transaction;
import io.github.search5.hg4j.internal.txn.TxnHooks;
import io.github.search5.hg4j.internal.txn.WriteGuard;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;

/**
 * Rebuilds the {@code fncache} file from the history: the file lists exactly the filelog files of paths that appear in
 * changesets and exist on disk. Existing lines that are still wanted keep their order, missing ones are added in sorted
 * order, and unwanted lines and blank lines are dropped.
 *
 * @apiNote Locking and transactions: takes the store locks (waiting up to the given time) and replaces {@code fncache} in one
 *     transaction named {@code debugrebuildfncache}; when nothing differs, no transaction is opened and the file is not
 *     touched. A repository without the {@code fncache} requirement is left alone. Cancellation raises
 *     {@code HgErrorKind.CANCELLED}. Heap use is proportional to the number of distinct paths in history.
 */
public final class RebuildFncache {
    private RebuildFncache() {}

    /**
     * Outcome of a rebuild.
     *
     * @param added number of lines added
     * @param removed number of lines removed, blank lines included
     */
    public record Result(long added, long removed) {}

    private static String key(byte[] line) {
        return new String(line, StandardCharsets.ISO_8859_1);
    }

    /**
     * Rebuilds the file.
     *
     * @param layout the repository layout
     * @param lockWaitMillis maximum time to wait for the store locks, in milliseconds
     * @param hooks transaction hooks, or {@code null} for none
     * @param cancelled cancellation check, or {@code null}
     * @return how many lines were added and removed; both 0 when nothing changed
     * @throws IOException on an I/O error or a lock, write guard or cancellation failure
     */
    public static Result run(RepoLayout layout, long lockWaitMillis, @Nullable TxnHooks hooks, @Nullable BooleanSupplier cancelled)
            throws IOException {
        if (!layout.has("fncache")) {
            return new Result(0, 0);
        }
        try (StoreLocks locks = StoreLocks.acquire(layout, lockWaitMillis, hooks == null ? null : hooks.withCancel(cancelled))) {
            WriteGuard.check(layout, locks.brokeStale());
            Set<String> wanted = historyLines(layout, cancelled);
            List<byte[]> current = new ArrayList<>();
            long blank = readLines(layout, current);
            Set<String> have = new LinkedHashSet<>();
            for (byte[] l : current) {
                have.add(key(l));
            }
            long added = 0;
            long removed = blank;
            Set<String> keep = new LinkedHashSet<>();
            for (String l : have) {
                if (wanted.contains(l)) {
                    keep.add(l);
                } else {
                    removed++;
                }
            }
            Set<String> adds = new TreeSet<>();
            for (String l : wanted) {
                if (!have.contains(l)) {
                    adds.add(l);
                    added++;
                }
            }
            if (added == 0 && removed == 0) {
                return new Result(0, 0);
            }
            keep.addAll(adds);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (String l : keep) {
                out.writeBytes(l.getBytes(StandardCharsets.ISO_8859_1));
                out.write('\n');
            }
            try (Transaction tx = Transaction.open(layout, "debugrebuildfncache", List.of(), lockWaitMillis, hooks)) {
                tx.publishReplace(Transaction.ORDER_FNCACHE, "", "fncache", out.toByteArray(), null);
                tx.commit();
            }
            return new Result(added, removed);
        }
    }

    /** Reads the lines of fncache into {@code out}. Blank lines are not added; their number is returned (0 when the file does not exist). */
    private static long readLines(RepoLayout layout, List<byte[]> out) throws IOException {
        byte[] raw;
        try {
            raw = Files.readAllBytes(layout.storeDir().resolve("fncache"));
        } catch (java.nio.file.NoSuchFileException e) {
            return 0;
        }
        long blank = 0;
        int start = 0;
        for (int i = 0; i < raw.length; i++) {
            if (raw[i] == '\n') {
                if (i == start) {
                    blank++;
                } else {
                    out.add(Arrays.copyOfRange(raw, start, i));
                }
                start = i + 1;
            }
        }
        if (start < raw.length) {
            out.add(Arrays.copyOfRange(raw, start, raw.length));
        }
        return blank;
    }

    /** The fncache lines for files named in changesets whose filelog data or index file exists on disk. */
    private static Set<String> historyLines(RepoLayout layout, @Nullable BooleanSupplier cancelled) throws IOException {
        Set<String> out = new TreeSet<>();
        Set<String> seenPaths = new java.util.HashSet<>();
        Revlog cl = Revlog.open(layout.storeDir().resolve("00changelog.i"), layout.storeDir().resolve("00changelog.d"));
        Changelog changelogOf = new Changelog(cl);
        for (int r = 0; r < cl.count(); r++) {
            if (cancelled != null && cancelled.getAsBoolean()) {
                throw new io.github.search5.hg4j.internal.txn.TxnException(io.github.search5.hg4j.errors.HgErrorKind.CANCELLED,
                        "cancelled");
            }
            ChangesetData d = changelogOf.read(r);
            for (byte[] f : d.files()) {
                if (!seenPaths.add(key(f))) {
                    continue;
                }
                for (String ext : new String[] {".i", ".d"}) {
                    byte[] stored = StorePathEncoder.encode(f, ext, layout.storeLayout());
                    if (Files.exists(StoreFiles.resolve(layout, stored))) {
                        out.add(key(StorePathEncoder.fncacheLine(f, ext)));
                    }
                }
            }
        }
        return out;
    }
}
