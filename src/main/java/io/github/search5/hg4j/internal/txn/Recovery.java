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

import io.github.search5.hg4j.internal.common.FileIdentity;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Rolls back a transaction that a dead process left behind, and owns the lifecycle of the temporary files that receivers
 * create under {@code .hg} and elsewhere.
 *
 * <p>{@link #recover} takes the store locks, removes stale temporary files, and, when a {@code journal} exists, undoes it with
 * {@link TxnApply}. Temporary files are tied to a <em>live marker</em>: a small {@code .live} file whose OS file lock is held by
 * the owner for as long as it uses the files. A cleaner may delete the files of an owner only after it obtains that lock, so a
 * file that is still being written is never removed.
 *
 * @implNote All bookkeeping of this JVM is guarded by one monitor. {@code RECEIVING} records the identities of the markers
 *     that this JVM holds; the cleaner never opens those files, because closing a second channel on a file drops the OS lock
 *     of the first on POSIX systems. On a file system that cannot lock (for example NFS reporting {@code ENOLCK}) files are
 *     created without a lock, and the cleaner then cannot obtain the lock either and leaves them alone.
 */
public final class Recovery {
    private Recovery() {}

    /** Result of {@link #recover}. */
    public enum Outcome {
        /** A leftover transaction was rolled back. */
        ROLLED,
        /** Nothing to do; a stale incomplete-rollback marker, if any, was removed. */
        NONE,
        /** Nothing to roll back, but the undo lengths still look half rolled back, so the incomplete-rollback marker was kept. */
        MARKER_KEPT
    }

    /** Returns the {@code journal} file of the store. */
    static Path journalFile(RepoLayout layout) {
        return layout.storeDir().resolve("journal");
    }

    /** Returns the {@code journal.backupfiles} file of the store. */
    static Path journalBackupFile(RepoLayout layout) {
        return layout.storeDir().resolve("journal.backupfiles");
    }

    /** Returns the marker file that records a rollback that did not finish. */
    static Path rollbackMarker(RepoLayout layout) {
        return layout.storeDir().resolve("rollback-incomplete");
    }

    /** Name prefix of the temporary file that receives a push body: {@code .hg/push-recv-*.tmp}. Its marker lock is held while receiving. */
    public static final String PUSH_SPOOL_PREFIX = "push-recv-";

    /** Name prefix of the temporary file that holds what a pull receives: {@code .hg/pull-recv-*.tmp}. */
    private static final String PULL_SPOOL_PREFIX = "pull-recv-";

    /** Name prefix of other temporary files made without a repository lock: {@code .hg/scratch-<owner>.<number>.<kind>.tmp}. */
    private static final String SCRATCH_PREFIX = "scratch-";

    /** Name prefix of temporary object files in an object directory: {@code <object dir>/tmp-<owner>.<number>.obj.tmp}. */
    public static final String OBJECT_TEMP_PREFIX = "tmp-";

    /** Name prefix of a bundle being written: {@code <target dir>/.hg4j-bundle-<owner>.<number>.bundle.tmp}. */
    public static final String BUNDLE_TEMP_PREFIX = ".hg4j-bundle-";

    /** Serializes creating and locking temporary files against cleaning up leftovers within this JVM. */
    private static final Object SPOOL_GUARD = new Object();
    /** Identities of the marker files held by this JVM. The cleanup never opens them: closing another channel on the same file releases the OS lock. */
    private static final Set<Object> RECEIVING = new HashSet<>();

    /**
     * One temporary file that receives a push or pull body, together with its live marker.
     *
     * @apiNote Must be closed. Closing deletes the file and the marker and then releases the lock. Not thread safe.
     */
    public static final class PushSpool implements AutoCloseable {
        private final Path path;
        private final Object key;
        private final FileChannel channel;

        /** The live marker and the channel that holds its lock; nobody opens the marker for reading. */
        private final Path marker;
        private final FileChannel live;

        private PushSpool(Path path, Object key, FileChannel channel, Path marker, FileChannel live) {
            this.path = path;
            this.key = key;
            this.channel = channel;
            this.marker = marker;
            this.live = live;
        }

        /**
         * Returns the path of the temporary file.
         *
         * @return the path of the spool file
         */
        public Path path() {
            return path;
        }

        /**
         * Returns the channel the body is written to.
         *
         * @return the open channel of the spool file
         */
        public FileChannel channel() {
            return channel;
        }

        /** Closes the channel, deletes the file and the marker, then releases the marker lock (after the delete, never before). */
        @Override
        public void close() throws IOException {
            try {
                channel.close();
                Files.deleteIfExists(path);
                Files.deleteIfExists(marker);
            } finally {
                live.close(); // release the lock only after the files are gone
                synchronized (SPOOL_GUARD) {
                    RECEIVING.remove(key);
                }
            }
        }
    }

    private static final String LIVE_SUFFIX = ".live";
    private static final String SPOOL_SUFFIX = ".tmp";

    /** Locks the channel; where locking is unsupported the file is used without a lock, and the cleanup then cannot lock it either, so it never deletes it. */
    private static void lockIfSupported(FileChannel c) throws IOException {
        try {
            c.lock();
        } catch (java.nio.channels.ClosedChannelException | java.nio.channels.FileLockInterruptionException e) {
            throw e;
        } catch (IOException e) {
            // continue without a lock
        }
    }

    /**
     * Creates the temporary file for a push body and returns it with its marker locked.
     *
     * @param layout the repository
     * @return the spool; the caller must close it
     * @throws IOException if the files cannot be created
     * @implNote If another process deletes the marker before it is locked, the creation is retried, up to 100 attempts.
     */
    public static PushSpool openPushSpool(RepoLayout layout) throws IOException {
        return openSpool(layout, PUSH_SPOOL_PREFIX);
    }

    /**
     * Creates the temporary file for a pull, with the same marker and cleanup rules as {@link #openPushSpool}.
     *
     * @param layout the repository
     * @return the spool; the caller must close it
     * @throws IOException if the files cannot be created
     */
    public static PushSpool openPullSpool(RepoLayout layout) throws IOException {
        return openSpool(layout, PULL_SPOOL_PREFIX);
    }

    /** Creates the marker, locks it, and then creates the owner-only spool file next to it. */
    private static PushSpool openSpool(RepoLayout layout, String prefix) throws IOException {
        synchronized (SPOOL_GUARD) {
            for (int attempt = 1;; attempt++) {
                Path marker = Files.createTempFile(layout.hgDir(), prefix, LIVE_SUFFIX);
                String n = String.valueOf(marker.getFileName());
                Path p = marker.resolveSibling(n.substring(0, n.length() - LIVE_SUFFIX.length()) + SPOOL_SUFFIX);
                FileChannel live = null;
                boolean kept = false;
                try {
                    live = FileChannel.open(marker, StandardOpenOption.WRITE);
                    lockIfSupported(live);
                    // a cleaner deletes only while holding the lock, so a marker that exists after locking stays
                    if (Files.exists(marker)) {
                        Files.createFile(p, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                                java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
                        Object key = FileIdentity.of(marker);
                        FileChannel c = FileChannel.open(p, StandardOpenOption.WRITE);
                        RECEIVING.add(key);
                        kept = true;
                        return new PushSpool(p, key, c, marker, live);
                    }
                    if (attempt >= 100) {
                        throw new NoSuchFileException(marker.toString());
                    }
                } catch (NoSuchFileException e) {
                    if (attempt >= 100) {
                        throw e;
                    }
                } finally {
                    if (!kept) {
                        if (live != null) {
                            live.close();
                        }
                        Files.deleteIfExists(p); // files this attempt just created
                        Files.deleteIfExists(marker);
                    }
                }
            }
        }
    }

    /** The owner of scratch names in one folder and prefix; this JVM holds one per folder, so any number of scratch files costs one open descriptor (the marker). */
    private static final class Scratch {
        final Path marker;
        final Object key;
        final FileChannel live;
        /** Names handed out and not yet discarded. Discarding a name twice does not affect other names. */
        final Set<Path> names = new HashSet<>();
        int next;

        Scratch(Path marker, Object key, FileChannel live) {
            this.marker = marker;
            this.key = key;
            this.live = live;
        }
    }

    private static final java.util.Map<Path, Scratch> SCRATCH = new java.util.HashMap<>();

    /**
     * Returns a new temporary name under {@code hgDir}. The name is not created; the caller may make it a file or a directory.
     *
     * @param hgDir the {@code .hg} directory
     * @param kind a lower-case word that becomes part of the name
     * @return an absolute path; call {@link #discardScratch} when done
     * @throws IOException if the owner marker cannot be created
     * @apiNote If the process dies, the next cleanup ({@link #removeStalePushSpools}) deletes what is left.
     */
    public static Path newScratch(Path hgDir, String kind) throws IOException {
        return newScratch(hgDir, SCRATCH_PREFIX, kind);
    }

    /**
     * Same as {@link #newScratch(Path, String)} with a chosen name prefix and folder.
     *
     * @param folder the folder in which the name lives
     * @param prefix the name prefix, for example {@link #OBJECT_TEMP_PREFIX}
     * @param kind a lower-case word that becomes part of the name
     * @return an absolute path; call {@link #discardScratch} when done
     * @throws IOException if the owner marker cannot be created
     * @apiNote For folders other than {@code .hg} (object directories, a directory chosen by the application) use
     *     {@link #OBJECT_TEMP_PREFIX} or {@link #BUNDLE_TEMP_PREFIX}; leftovers there are removed by
     *     {@link #removeAbandonedTemps}.
     * @implNote The first call for a folder and prefix creates the owner marker and locks it; later calls only number new names
     *     (up to 100 attempts if markers keep disappearing during creation).
     */
    public static Path newScratch(Path folder, String prefix, String kind) throws IOException {
        synchronized (SPOOL_GUARD) {
            Path dir = folder.toAbsolutePath();
            Path owner = dir.resolve(prefix);
            Scratch s = SCRATCH.get(owner);
            for (int attempt = 1; s == null; attempt++) {
                Path marker = Files.createTempFile(dir, prefix, LIVE_SUFFIX);
                FileChannel live = FileChannel.open(marker, StandardOpenOption.WRITE);
                boolean kept = false;
                try {
                    lockIfSupported(live);
                    // a cleaner deletes only while holding the lock, so a marker that exists after locking stays
                    if (Files.exists(marker)) {
                        s = new Scratch(marker, FileIdentity.of(marker), live);
                        SCRATCH.put(owner, s);
                        RECEIVING.add(s.key);
                        kept = true;
                    } else if (attempt >= 100) {
                        throw new NoSuchFileException(marker.toString());
                    }
                } finally {
                    if (!kept) {
                        live.close();
                    }
                }
            }
            String n = String.valueOf(s.marker.getFileName());
            Path name = s.marker.resolveSibling(n.substring(0, n.length() - LIVE_SUFFIX.length()) + "." + s.next++ + "." + kind
                    + SPOOL_SUFFIX);
            s.names.add(name);
            return name;
        }
    }

    /**
     * Creates an empty file, readable only by the owner (mode 600), under a name from {@link #newScratch}; the name is discarded if creation fails.
     *
     * @param hgDir the {@code .hg} directory
     * @param kind a lower-case word that becomes part of the name
     * @return the created file
     * @throws IOException if the file cannot be created
     */
    public static Path newScratchFile(Path hgDir, String kind) throws IOException {
        Path p = newScratch(hgDir, kind);
        boolean ok = false;
        try {
            Files.createFile(p, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
            ok = true;
            return p;
        } finally {
            if (!ok) {
                discardScratch(p);
            }
        }
    }

    /**
     * Deletes a scratch file or directory handed out by {@link #newScratch} and releases the name. When the last name of an
     * owner is released, the owner marker is deleted and its lock released.
     *
     * @param scratch the path returned by {@link #newScratch}
     * @throws IOException if the deletion fails; the name is released anyway
     */
    public static void discardScratch(Path scratch) throws IOException {
        try {
            deleteScratchTree(scratch);
        } finally {
            synchronized (SPOOL_GUARD) {
                Path abs = scratch.toAbsolutePath();
                String n = String.valueOf(abs.getFileName());
                Path owner = abs.resolveSibling(n.substring(0, n.lastIndexOf('-') + 1));
                Scratch s = SCRATCH.get(owner);
                if (s != null && s.names.remove(scratch.toAbsolutePath()) && s.names.isEmpty()) {
                    SCRATCH.remove(owner);
                    try {
                        Files.deleteIfExists(s.marker);
                    } finally {
                        s.live.close();
                        RECEIVING.remove(s.key);
                    }
                }
            }
        }
    }

    /** Deletes a file or a directory tree without following links (an unpacked stream directory is one level deep). */
    private static void deleteScratchTree(Path p) throws IOException {
        if (Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(p)) {
                for (Path child : ds) {
                    deleteScratchTree(child);
                }
            }
        }
        Files.deleteIfExists(p);
    }

    /**
     * Deletes work files that are created only while the store lock is held ({@code recv-*.tmp} and
     * {@code stream-fncache-*.tmp} under {@code .hg}), then the abandoned spool files.
     *
     * @apiNote The caller must hold the store lock: only then is every such file known to belong to a dead process.
     */
    static void removeStaleWork(RepoLayout layout) throws IOException {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(layout.hgDir(), "{recv-,stream-fncache-}*" + SPOOL_SUFFIX)) {
            for (Path p : ds) {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    // a file that cannot be deleted is skipped
                }
            }
        }
        removeStalePushSpools(layout);
    }

    /**
     * Deletes push, pull and scratch files that a dead process left under {@code .hg}.
     *
     * @param layout the repository
     * @throws IOException if the directory cannot be listed
     * @apiNote Files whose marker lock is held by another request (thread or process) are kept. A file that cannot be deleted
     *     is skipped. No repository lock is needed.
     * @implNote Only directories whose names start with the scratch prefix are removed; any other directory in {@code .hg}
     *     does not belong to this library and is not touched.
     */
    public static void removeStalePushSpools(RepoLayout layout) throws IOException {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(layout.hgDir(),
                "{" + PUSH_SPOOL_PREFIX + "," + PULL_SPOOL_PREFIX + "," + SCRATCH_PREFIX + "}*{" + SPOOL_SUFFIX + "," + LIVE_SUFFIX + "}")) {
            for (Path p : ds) {
                synchronized (SPOOL_GUARD) {
                    removeIfAbandoned(p);
                }
            }
        }
    }

    /**
     * Deletes temporary files of dead processes in a folder other than {@code .hg}.
     *
     * @param folder the folder to clean; a missing folder is ignored
     * @param prefix the name prefix used when the files were created
     * @apiNote The folder may hold files of others, so only names of the form this library creates and that have an owner
     *     marker are deleted, and never those of a live owner (marker locked). Failures are ignored so that cleaning never
     *     makes a write fail.
     */
    public static void removeAbandonedTemps(Path folder, String prefix) {
        if (!Files.isDirectory(folder)) {
            return;
        }
        Pattern marker = Pattern.compile(Pattern.quote(prefix) + "[0-9]+\\.live");
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(folder, p -> marker.matcher(String.valueOf(p.getFileName())).matches())) {
            for (Path p : ds) {
                synchronized (SPOOL_GUARD) {
                    removeOwnerIfDead(p);
                }
            }
        } catch (IOException | DirectoryIteratorException e) {
            // an unreadable folder is skipped; a cleanup failure must not fail a write
        }
    }

    /** If the marker lock can be obtained, deletes all temporary files of that owner and then the marker; the marker goes last so that an interrupted cleanup can be continued by the next one. */
    private static void removeOwnerIfDead(Path marker) {
        try {
            if (RECEIVING.contains(FileIdentity.of(marker))) {
                return;
            }
            String n = String.valueOf(marker.getFileName());
            Pattern owned = Pattern.compile(Pattern.quote(n.substring(0, n.length() - LIVE_SUFFIX.length())) + "\\.[0-9]+\\.[a-z]+\\.tmp");
            try (FileChannel c = FileChannel.open(marker, StandardOpenOption.WRITE)) {
                if (c.tryLock() == null) {
                    return;
                }
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(marker.toAbsolutePath().getParent(),
                        p -> owned.matcher(String.valueOf(p.getFileName())).matches())) {
                    for (Path p : ds) {
                        Files.deleteIfExists(p);
                    }
                }
                Files.deleteIfExists(marker);
            }
        } catch (OverlappingFileLockException | IOException | DirectoryIteratorException e) {
            // already gone or not deletable: skip
        }
    }

    /** Returns the marker of an entry: the text before the first dot (ignoring a leading dot) names the owner; if its lock can be obtained there is no live owner. */
    private static Path liveMarker(Path entry) {
        String n = String.valueOf(entry.getFileName());
        return entry.resolveSibling(n.substring(0, n.indexOf('.', 1)) + LIVE_SUFFIX);
    }

    /** Deletes a spool, scratch file or scratch directory when no live owner holds its marker (or, without a marker, the file itself). */
    private static void removeIfAbandoned(Path entry) {
        try {
            // only scratch names are ever directories; a directory with another name is not ours
            boolean folder = Files.isDirectory(entry, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            if (folder && !String.valueOf(entry.getFileName()).startsWith(SCRATCH_PREFIX)) {
                return;
            }
            Path marker = liveMarker(entry);
            boolean marked = Files.exists(marker);
            if (marked && RECEIVING.contains(FileIdentity.of(marker))) {
                return;
            }
            // a file without a marker is judged by its own lock; owners delete the marker last, so a directory without one is a leftover
            Path locked = marked ? marker : entry;
            if (!marked && folder) {
                deleteScratchTree(entry);
                return;
            }
            try (FileChannel c = FileChannel.open(locked, StandardOpenOption.WRITE)) {
                if (c.tryLock() != null) {
                    deleteScratchTree(entry); // the lock is released when the channel closes
                    Files.deleteIfExists(marker);
                }
            }
        } catch (OverlappingFileLockException | IOException e) {
            // already gone or not deletable: skip
        }
    }

    private static final java.util.regex.Pattern LISTING_TEMP = java.util.regex.Pattern.compile("\\.clonebundles-[0-9a-f]{16}\\.tmp");

    /** Deletes {@code .clonebundles-*.tmp} files left by a process that died while replacing the clone bundle listing. Writers take no repository lock, so only files older than one hour are removed. */
    private static void removeOldListingTemps(Path hgDir) {
        java.nio.file.attribute.FileTime limit = java.nio.file.attribute.FileTime.from(java.time.Instant.now().minusSeconds(3600));
        try (var entries = Files.newDirectoryStream(hgDir, p -> LISTING_TEMP.matcher(String.valueOf(p.getFileName())).matches())) {
            for (Path p : entries) {
                if (Files.getLastModifiedTime(p, java.nio.file.LinkOption.NOFOLLOW_LINKS).compareTo(limit) < 0) {
                    Files.deleteIfExists(p);
                }
            }
        } catch (IOException e) {
            // a cleanup failure does not fail recover
        }
    }

    /**
     * Rolls back an interrupted transaction.
     *
     * <p>Acquires both repository locks, cleans stale temporary files, and when {@code store/journal} exists undoes it
     * (restoring file lengths and backups) and then clears the incomplete-rollback marker.
     *
     * @param layout the repository
     * @param lockWaitMillis how long to wait for the locks, in milliseconds
     * @return what was done
     * @throws IOException on I/O failure; a lock that cannot be obtained in time is reported as a {@link TxnException}
     * @apiNote Blocks up to {@code lockWaitMillis} for the working-directory lock and the store lock.
     */
    @SuppressWarnings("try")
    public static Outcome recover(RepoLayout layout, long lockWaitMillis) throws IOException {
        return recover(layout, lockWaitMillis, null);
    }

    /**
     * Same as above, running the lock hooks {@code prewlock} and {@code prelock} (taken from {@code hooks}, may be {@code null}) before each lock.
     *
     * @param layout the repository
     * @param lockWaitMillis how long to wait for the locks, in milliseconds
     * @param hooks the hook set, or {@code null}
     * @return what was done
     * @throws IOException see {@link #recover(RepoLayout, long)}
     */
    @SuppressWarnings("try")
    public static Outcome recover(RepoLayout layout, long lockWaitMillis, @Nullable TxnHooks hooks) throws IOException {
        return recover(layout, lockWaitMillis, hooks, name -> { }, () -> { });
    }

    /**
     * Same as above, reporting what happened to bookmarks.
     *
     * @param layout the repository
     * @param lockWaitMillis how long to wait for the locks, in milliseconds
     * @param hooks the hook set, or {@code null}
     * @return what was done
     * @throws IOException see {@link #recover(RepoLayout, long)}
     * @param preserved receives the name of the file under which bookmarks that had to be dropped were preserved
     * @param bookmarksKept called when the bookmarks file was left as it is instead of being rolled back
     * @implNote Order under the locks: stale work files, stale stream-clone snapshots, abandoned object, largefile and
     *     bundle-cache temporaries, old listing temporaries, then the journal. With no journal, an incomplete-rollback marker
     *     is deleted only when the undo lengths no longer look half rolled back; otherwise {@link Outcome#MARKER_KEPT} is
     *     returned. A symbolic link in place of {@code bundle-cache} is not followed.
     */
    @SuppressWarnings("try")
    public static Outcome recover(RepoLayout layout, long lockWaitMillis, @Nullable TxnHooks hooks,
            java.util.function.Consumer<String> preserved, Runnable bookmarksKept) throws IOException {
        try (StoreLocks locks = StoreLocks.acquire(layout, lockWaitMillis, hooks)) {
            removeStaleWork(layout);
            io.github.search5.hg4j.internal.exchange.StreamClone.removeStaleSnapshots(layout);
            Path hg = layout.storeOwnerHgDir();
            removeAbandonedTemps(layout.storeDir().resolve("lfs").resolve("objects"), OBJECT_TEMP_PREFIX);
            removeAbandonedTemps(hg.resolve("largefiles"), OBJECT_TEMP_PREFIX);
            Path bundles = layout.hgDir().resolve("bundle-cache");
            if (!Files.isSymbolicLink(bundles)) {
                removeAbandonedTemps(bundles, BUNDLE_TEMP_PREFIX);
            }
            removeOldListingTemps(layout.hgDir());
            Path journal = journalFile(layout);
            if (!FileOps.exists(journal)) {
                Path marker = rollbackMarker(layout);
                if (!FileOps.exists(marker)) {
                    return Outcome.NONE;
                }
                // before deleting the marker, compare the undo lengths with the real lengths again
                if (WriteGuard.looksHalfRolledBack(layout)) {
                    return Outcome.MARKER_KEPT;
                }
                Files.deleteIfExists(marker);
                return Outcome.NONE;
            }
            TxnApply.Report report = TxnApply.applyLeftover(new TxnPaths(layout), journal, journalBackupFile(layout), false);
            if (report.bookmarksSkipped()) {
                bookmarksKept.run();
            }
            String saved = report.bookmarksPreservedAs();
            if (saved != null) {
                preserved.accept(saved);
            }
            Files.deleteIfExists(rollbackMarker(layout));
            return Outcome.ROLLED;
        }
    }
}
