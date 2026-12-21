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
package io.github.search5.hg4j.internal.remote;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.common.FileIdentity;
import io.github.search5.hg4j.internal.exchange.StreamClone;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.store.RequirementsFile;
import io.github.search5.hg4j.internal.store.StorePathEncoder;
import io.github.search5.hg4j.internal.txn.Transaction;
import io.github.search5.hg4j.internal.txn.TxnException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Places an unpacked stream ({@link StreamStage}) into the repository inside an open transaction.
 *
 * <p>Called only after the whole stream has been received and validated. Files are moved by rename while the lock is held, so
 * readers of the repository are blocked only briefly. A stream is installed only into an empty repository; this is checked
 * again under the lock.
 *
 * @implNote Every file is recorded in the transaction journal before it is moved (a file that did not exist becomes an entry
 *     to delete, an existing file is backed up first). Aborting therefore restores files, {@code fncache}, requirements, and
 *     created directories, leaving no trace, and a rollback after the transaction was closed uses the same journal. Files are
 *     placed with {@code phaseroots} first and the changelog index last, so readers that take no lock never see a changeset
 *     without its phase. Moves use an atomic rename where the file system supports it.
 */
final class StreamInstall {
    private StreamInstall() {}

    /**
     * Places the stream into the repository.
     *
     * @param tx the open transaction that holds the lock
     * @param stage the validated, unpacked stream
     * @return the nodes of the received changesets in revision order
     * @throws TxnException with kind {@code CONCURRENT} if the repository is no longer empty, or {@code UNSUPPORTED_OPTION} if
     *     the stream needs a format that the share source does not declare or the file system cannot keep two stream files
     *     apart
     * @throws IOException on an I/O failure; the caller aborts the transaction
     */
    static List<byte[]> install(Transaction tx, StreamStage stage) throws IOException {
        RepoLayout layout = tx.layout();
        if (changelogCount(layout) != 0) {
            throw new TxnException(HgErrorKind.CONCURRENT, "the repository is no longer empty");
        }
        if (stage.files().isEmpty()) {
            return List.of();
        }
        requireDeclaredBySource(layout, stage.requirements());
        negotiateRequirements(tx, layout, stage.requirements());
        List<Path> createdDirs = new ArrayList<>();
        tx.onAbortRestored(t -> removeEmptyDirs(createdDirs));
        Path fncacheLines = null;
        OutputStream lines = null;
        try {
            if (layout.storeLayout().hasFncache()) {
                fncacheLines = Files.createTempFile(layout.hgDir(), "stream-fncache-", ".tmp");
                lines = Files.newOutputStream(fncacheLines);
            }
            // phaseroots first and the changelog index last, so lock-free readers never see a changeset without its phase
            List<StreamStage.Entry> order = new ArrayList<>(stage.files());
            order.sort(java.util.Comparator.comparingInt(StreamInstall::placeRank));
            Set<Object> placed = new java.util.HashSet<>();
            for (StreamStage.Entry e : order) {
                place(tx, e, createdDirs, placed);
                if (lines != null && e.logical().startsWith("data/")) {
                    lines.write(fncacheLine(e.logical()));
                    lines.write('\n');
                }
            }
            if (lines != null) {
                lines.close();
                lines = null;
                publishFncache(tx, fncacheLines);
            }
        } finally {
            if (lines != null) {
                lines.close();
            }
            if (fncacheLines != null) {
                Files.deleteIfExists(fncacheLines);
            }
        }
        return nodes(layout);
    }

    private static int placeRank(StreamStage.Entry e) {
        return switch (e.logical()) {
            case "phaseroots" -> 0;
            case "00changelog.d" -> 2;
            case "00changelog.i" -> 3;
            default -> 1;
        };
    }

    /** Returns the number of changesets in the repository's changelog; zero if the changelog does not exist. */
    static int changelogCount(RepoLayout layout) throws IOException {
        Path idx = layout.storeDir().resolve("00changelog.i");
        if (!Files.exists(idx)) {
            return 0;
        }
        return Revlog.open(idx, layout.storeDir().resolve("00changelog.d")).count();
    }

    /**
     * Refuses a stream with a requirement that the share source does not declare.
     *
     * <p>A share that is not share-safe records requirements only in its own {@code requires} file, so files in a format the
     * source never declared could otherwise end up in the source's store.
     */
    private static void requireDeclaredBySource(RepoLayout layout, Set<String> streamReqs) throws IOException {
        if (!layout.isShared() || layout.has("share-safe")) {
            return;
        }
        Path source = layout.storeOwnerHgDir().resolve("requires");
        if (!Files.readAllLines(source, StandardCharsets.ISO_8859_1).containsAll(streamReqs)) {
            throw new TxnException(HgErrorKind.UNSUPPORTED_OPTION,
                    "the stream needs a format that the share source does not declare");
        }
    }

    /**
     * Negotiates requirements. The format requirements needed to read the received files are replaced by those announced by
     * the stream; the others (store, fncache, dotencode, share-safe) stay as the receiving repository has them. This matches
     * Mercurial's observed behavior: {@code generaldelta} and {@code sparserevlog} that only the receiver had are dropped, and
     * ones that only the stream has are added.
     */
    private static void negotiateRequirements(Transaction tx, RepoLayout layout, Set<String> streamReqs) throws IOException {
        Set<String> now = new java.util.TreeSet<>(layout.requirements());
        Set<String> next = new java.util.TreeSet<>(now);
        next.removeAll(StreamClone.formatRequirements());
        next.addAll(streamReqs);
        if (next.equals(now)) {
            return;
        }
        tx.backup(layout.has("share-safe") ? "" : "plain", "requires");
        Set<String> old = RequirementsFile.replaceFormat(layout, StreamClone.formatRequirements(), streamReqs);
        tx.onAbort(t -> RequirementsFile.restoreInMemory(layout, old));
    }

    /**
     * Moves one file into place, journaling it first. If a file placed earlier in this run already occupies the same location
     * (two different names that are one file on a case-insensitive or name-normalizing file system), the file is not
     * overwritten and the install is refused.
     *
     * @param placed identities of the files placed so far: the {@code fileKey}, or the real path on file systems without one
     */
    private static void place(Transaction tx, StreamStage.Entry e, List<Path> createdDirs, Set<Object> placed) throws IOException {
        Path target = tx.storeFile(e.logical());
        if (Files.exists(target) && placed.contains(FileIdentity.of(target))) {
            throw new TxnException(HgErrorKind.UNSUPPORTED_OPTION,
                    "the file system cannot keep two files of the stream apart (their names differ only in case or form)");
        }
        tx.backup("", e.logical());
        tx.track(e.logical()); // keeps later appends from journaling this file's length again
        makeParents(target.getParent(), createdDirs);
        move(e.file(), target);
        placed.add(FileIdentity.of(target));
    }

    private static void makeParents(Path dir, List<Path> created) throws IOException {
        List<Path> missing = new ArrayList<>();
        for (Path d = dir; d != null && !Files.exists(d); d = d.getParent()) {
            missing.add(0, d);
        }
        for (Path d : missing) {
            Files.createDirectory(d);
            created.add(d);
        }
    }

    private static void removeEmptyDirs(List<Path> created) {
        for (int i = created.size() - 1; i >= 0; i--) {
            try {
                Files.deleteIfExists(created.get(i));
            } catch (IOException e) {
                // a directory that is not empty is left in place
            }
        }
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Returns the fncache line of a {@code data/...} entry, in the form that includes the {@code .hg} suffix on directory components. */
    private static byte[] fncacheLine(String logical) {
        String rest = logical.substring("data/".length());
        String ext = rest.substring(rest.length() - 2);
        byte[] path = rest.substring(0, rest.length() - 2).getBytes(StandardCharsets.ISO_8859_1);
        return StorePathEncoder.fncacheLine(path, ext);
    }

    /** Writes the new fncache (existing content plus the received lines) to a temporary file after backing up the old one, then renames it into place. */
    private static void publishFncache(Transaction tx, Path lines) throws IOException {
        tx.backup("", "fncache");
        Path target = tx.storeFile("fncache");
        Path temp = tx.newTemp("", "fncache.tmp");
        try (OutputStream out = Files.newOutputStream(temp)) {
            boolean endsWithNewline = true;
            if (Files.exists(target)) {
                try (InputStream in = Files.newInputStream(target)) {
                    byte[] buf = new byte[1 << 16];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        endsWithNewline = buf[n - 1] == '\n';
                    }
                }
            }
            if (!endsWithNewline) {
                out.write('\n');
            }
            try (InputStream in = Files.newInputStream(lines)) {
                in.transferTo(out);
            }
        }
        move(temp, target);
    }

    /** Reads the nodes of the installed changelog in revision order. */
    private static List<byte[]> nodes(RepoLayout layout) throws IOException {
        Path idx = layout.storeDir().resolve("00changelog.i");
        if (!Files.exists(idx)) {
            return List.of();
        }
        Revlog cl = Revlog.open(idx, layout.storeDir().resolve("00changelog.d"));
        List<byte[]> out = new ArrayList<>(cl.count());
        for (int r = 0; r < cl.count(); r++) {
            out.add(cl.node(r));
        }
        return out;
    }
}
