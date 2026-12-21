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
package io.github.search5.hg4j.internal.query;

import io.github.search5.hg4j.internal.changelog.Changelog;
import io.github.search5.hg4j.internal.dirstate.Dirstate;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.List;

/**
 * Derived data of an opened repository: a changelog snapshot (the index as it was when read), effective phases, obsolete
 * revisions, and the visible revisions per scope.
 *
 * <p>Nothing is written to the repository and {@code .hg/cache} is not read. A separate bit set is built per scope so the
 * scopes (default, with secret, with secret and hidden) cannot leak into each other.
 *
 * @implNote The instance is a point-in-time view. Reading order matters: the bookmarks file is read before the changelog, and
 *     {@code phaseroots} and the obsstore after it, so a concurrent rollback or recover cannot make a just-moved bookmark
 *     look unknown. A revision is hidden if it is a candidate (obsolete, or in the archived or internal phase) that is neither
 *     pinned nor an ancestor of a kept revision (a non-candidate or a pinned one); bookmarks, local tags and the working
 *     directory parents pin revisions. The manifest
 *     (two most recent) and filelogs (16 most recently used) are cached with bounded size, so heap use does not grow with the
 *     number of files. Scope sets: "served" excludes hidden and secret (phase 2 and higher), "visible" excludes only hidden, and the set of the scope that includes hidden changesets holds every revision.
 */
public final class RepoState {
    private final OpenRepo repo;
    private final Revlog revlog;
    private final Changelog changelog;
    private final byte[] phases;
    private final BitSet hidden;
    private final BitSet visible;
    private final BitSet served;
    /** Every revision (the scope that includes hidden changesets). */
    private final BitSet everything;
    /** Non-public revisions that are the precursor of a marker; decided in one scan while reading, marker objects are not retained. */
    private final BitSet obsolete;
    private volatile List<Bookmarks.Entry> bookmarks;
    private final String bookmarkFileName;
    /** Bytes of the bookmarks file, read before the changelog. */
    private final byte[] bookmarkText;

    private RepoState(OpenRepo repo, Revlog revlog, byte[] phases, BitSet hidden, BitSet obsolete, byte[] bookmarkText,
            String bookmarkFileName) {
        this.obsolete = obsolete;
        this.bookmarkFileName = bookmarkFileName;
        this.bookmarkText = bookmarkText;
        this.repo = repo;
        this.revlog = revlog;
        this.changelog = new Changelog(revlog);
        this.phases = phases;
        this.hidden = hidden;
        int n = revlog.count();
        this.visible = new BitSet(n);
        this.served = new BitSet(n);
        this.everything = new BitSet(n);
        everything.set(0, n);
        for (int r = 0; r < n; r++) {
            if (!hidden.get(r)) {
                visible.set(r);
                if (phases[r] < 2) {
                    served.set(r);
                }
            }
        }
    }

    /**
     * Reads the derived data with the strict nodemap guard enabled when the environment asks for it.
     *
     * @see #of(OpenRepo, boolean)
     */
    public static RepoState of(OpenRepo repo) throws IOException {
        return of(repo, true);
    }

    /**
     * Reads the derived data of the repository.
     *
     * @param repo opened repository
     * @param strictGuard if {@code false}, the environment's strict nodemap mode is not installed (verify must report damage
     *     as an error or warning, so reading must not stop early)
     * @return the new state
     * @throws IOException on read failure
     * @throws io.github.search5.hg4j.internal.error.RepoFormatException with {@code CORRUPT} for damaged data, or with
     *     {@code CONCURRENT} if the repository kept changing during the read
     * @implNote After reading {@code phaseroots} and the obsstore, the last changelog entry read earlier must still be at the
     *     same position with the same node; otherwise everything is read again. A {@code CORRUPT} error raised while a rollback
     *     or recover shrinks the files is also retried, because it is easily mistaken for a damaged repository. Both retries
     *     stop at {@code READ_ATTEMPTS} (16) attempts, after which the {@code CONCURRENT} error or the original error is
     *     thrown. This bounded re-read is an addition that Mercurial does not have, and the retry count is not taken from
     *     Mercurial. Between attempts the thread sleeps 1, 2, 4 and then 8 milliseconds.
     */
    public static RepoState of(OpenRepo repo, boolean strictGuard) throws IOException {
        // After phaseroots and the obsstore are read, check that the last changelog entry read earlier is still at the same
        // position with the same node; if not, read again from the start. If rollbacks keep overlapping, end with CONCURRENT at
        // the limit (READ_ATTEMPTS).
        for (int attempt = 1;; attempt++) {
            RepoState st;
            try {
                st = readOnce(repo, strictGuard);
            } catch (io.github.search5.hg4j.internal.error.RepoFormatException e) {
                // A CORRUPT raised while opening during a recover or rollback that shrinks files is easily mistaken for a
                // damaged repository, so read again from the start. If it continues up to the limit it is real damage and the
                // error is thrown as is.
                if (e.kind() != io.github.search5.hg4j.errors.HgErrorKind.CORRUPT || attempt >= READ_ATTEMPTS) {
                    throw e;
                }
                pauseBeforeRetry(attempt);
                continue;
            }
            if (st.revlog.lastEntryUnchanged()) {
                return st;
            }
            if (attempt >= READ_ATTEMPTS) {
                throw new io.github.search5.hg4j.internal.error.RepoFormatException(
                        io.github.search5.hg4j.errors.HgErrorKind.CONCURRENT,
                        "the repository kept changing under the read (rollback or recover)");
            }
        }
    }

    /** Sleeps briefly before reading again so a rollback can finish (1, 2, 4 ... at most 8 ms); if interrupted, restores the flag and reads again at once. */
    private static void pauseBeforeRetry(int attempt) {
        try {
            Thread.sleep(Math.min(8, 1L << Math.min(attempt - 1, 3)));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /** Maximum number of attempts when a read overlaps a rollback; a hardening that Mercurial does not have, so the number is this library's own choice. */
    static final int READ_ATTEMPTS = 16;

    /** Test hook run right after the changelog is read and before other files are read; makes reads that overlap a rollback deterministic. */
    static final java.util.concurrent.atomic.AtomicReference<Runnable> TEST_AFTER_CHANGELOG =
            new java.util.concurrent.atomic.AtomicReference<>();

    private static RepoState readOnce(OpenRepo repo, boolean strictGuard) throws IOException {
        RepoLayout layout = repo.layout();
        layout.noteObjectRequirements();
        Path store = layout.storeDir();
        boolean pending = repo.pending();
        // Read bookmarks before the changelog: reading them later could show a just-moved bookmark as pointing to an unknown node,
        // so it would briefly disappear.
        Path bm = bookmarksFile(layout);
        byte[] bmText = Bookmarks.readText(bm);
        byte[] pinText = pending ? Bookmarks.readText(pendingOr(true, bm.resolveSibling("bookmarks.pending"), bm)) : bmText;
        Revlog cl = Revlog.openForRead(pendingOr(pending, store.resolve("00changelog.i.a"), store.resolve("00changelog.i")),
                store.resolve("00changelog.d"), store.resolve("journal"));
        if (strictGuard) {
            installStrictNodemap(repo, "00changelog", cl, pending);
        }
        Runnable hook = TEST_AFTER_CHANGELOG.get();
        if (hook != null) {
            hook.run();
        }
        byte[] phases = PhaseRoots.effective(cl, pendingOr(pending, store.resolve("phaseroots.pending"), store.resolve("phaseroots")));
        int n = cl.count();
        BitSet obsolete = new BitSet(n);
        ObsStore.scan(store.resolve("obsstore"), m -> {
            int r = m.precursor().length == 20 ? cl.find(m.precursor()) : -1;
            if (r >= 0 && phases[r] != 0) {
                obsolete.set(r);
            }
        }, store.resolve("journal"));
        BitSet pinned = new BitSet(n);
        for (Bookmarks.Entry b : Bookmarks.parse(pinText, cl, java.nio.charset.StandardCharsets.ISO_8859_1).entries()) {
            pin(cl, pinned, b.node());
        }
        try {
            for (TagLines.Line l : TagLines.parse(Files.readAllBytes(layout.hgDir().resolve("localtags")))) {
                pin(cl, pinned, l.node());
            }
        } catch (NoSuchFileException e) {
            // no local tags
        }
        for (byte[] p : Dirstate.readParents(layout)) {
            pin(cl, pinned, p);
        }
        // A candidate (obsolete, archived or internal) is hidden unless it is pinned or an ancestor (inclusive) of a kept revision.
        BitSet keep = new BitSet(n);
        BitSet hidden = new BitSet(n);
        for (int r = n - 1; r >= 0; r--) {
            boolean cand = obsolete.get(r) || phases[r] == 32 || phases[r] == 96;
            if (!cand || pinned.get(r)) {
                keep.set(r);
            }
            if (keep.get(r)) {
                int p1 = cl.p1(r);
                int p2 = cl.p2(r);
                if (p1 >= 0) {
                    keep.set(p1);
                }
                if (p2 >= 0) {
                    keep.set(p2);
                }
            } else {
                hidden.set(r);
            }
        }
        return new RepoState(repo, cl, phases, hidden, obsolete, bmText, Bookmarks.shownName(bm));
    }

    /**
     * If the environment's strict nodemap mode is on and the repository has a usable nodemap, every node lookup compares the
     * trie with the index and ends the read with {@code CORRUPT} on a mismatch. If the mode is off nothing is installed and
     * lookups use the index only.
     */
    private static void installStrictNodemap(OpenRepo repo, String name, Revlog revlog, boolean pending)
            throws IOException {
        if (repo.environment().strictNodemap()) {
            Revlog.NodeCheck check = io.github.search5.hg4j.internal.nodemap.PersistentNodemap.strictCheck(repo.layout(), name, revlog, pending);
            if (check != null) {
                revlog.setNodeCheck(check);
            }
        }
    }

    /** The pending file if this resource reads the not-yet-committed state and that file exists, otherwise the regular file. */
    private static Path pendingOr(boolean pending, Path pendingFile, Path file) {
        return pending && Files.exists(pendingFile) ? pendingFile : file;
    }

    private static void pin(Revlog cl, BitSet pinned, byte[] node) {
        if (node.length == 20) {
            int r = cl.find(node);
            if (r >= 0) {
                pinned.set(r);
            }
        }
    }

    /**
     * Location of the bookmarks file: in the store with {@code bookmarksinstore}, in the share source's {@code .hg} when the
     * bookmarks are shared ({@code .hg/shared}), otherwise in {@code .hg}.
     */
    public static Path bookmarksFile(RepoLayout layout) throws IOException {
        if (layout.has("bookmarksinstore")) {
            return layout.storeDir().resolve("bookmarks");
        }
        if (layout.sharesBookmarksWithSource()) {
            return layout.storeOwnerHgDir().resolve("bookmarks");
        }
        return layout.hgDir().resolve("bookmarks");
    }

    /** Returns the repository resources this state was read from. */
    public OpenRepo repo() {
        return repo;
    }

    private volatile Revlog manifestRevlog;

    /** Returns the manifest revlog, opened on first use. */
    public Revlog manifestRevlog() throws IOException {
        Revlog m = manifestRevlog;
        if (m == null) {
            Path store = repo.layout().storeDir();
            m = Revlog.openForRead(store.resolve("00manifest.i"), store.resolve("00manifest.d"), store.resolve("journal"));
            installStrictNodemap(repo, "00manifest", m, false);
            manifestRevlog = m;
        }
        return m;
    }

    /**
     * Returns the manifest text of a revision; the null manifest (an empty changeset) gives empty text.
     *
     * @param rev revision number
     * @return the manifest text; shared, do not modify
     * @throws IOException on read failure or if the manifest is missing or malformed ({@code CORRUPT})
     */
    public ManifestText manifest(int rev) throws IOException {
        // Remember the two most recent manifests so they are not decoded again by calls that ask for the same revision in a row
        // (archive: size, cat and object check per member) or alternate between two revisions (diff: old and new per file).
        // Remembering only one would make a diff cost (number of files) times (manifest size). The state is a point-in-time
        // view and a revision's manifest never changes; heap is bounded by two manifest texts.
        LastManifest first = recentManifest;
        if (first != null && first.rev() == rev) {
            return first.text();
        }
        LastManifest second = olderManifest;
        if (second != null && second.rev() == rev) {
            olderManifest = first;
            recentManifest = second;
            return second.text();
        }
        ManifestText text = readManifest(rev);
        olderManifest = first;
        recentManifest = new LastManifest(rev, text);
        return text;
    }

    private record LastManifest(int rev, ManifestText text) {}

    private volatile LastManifest recentManifest;
    private volatile LastManifest olderManifest;

    private ManifestText readManifest(int rev) throws IOException {
        io.github.search5.hg4j.internal.format.ChangesetData d = changelog.read(rev);
        byte[] node = java.util.HexFormat.of().parseHex(d.manifest());
        boolean zero = true;
        for (byte b : node) {
            zero &= b == 0;
        }
        if (zero) {
            return new ManifestText(new byte[0]);
        }
        Revlog m = manifestRevlog();
        int mrev = m.find(node);
        if (mrev < 0) {
            throw new io.github.search5.hg4j.internal.error.RepoFormatException(
                    io.github.search5.hg4j.errors.HgErrorKind.CORRUPT, "manifest of a changeset is missing");
        }
        byte[] text = m.rawText(mrev);
        io.github.search5.hg4j.internal.format.ManifestCodec.check(text);
        return new ManifestText(text);
    }

    /**
     * Returns the filelog of a path; a missing filelog is {@code CORRUPT}. The censor policy comes from the setting
     * {@code censor.policy}.
     *
     * @param path repository path bytes
     * @return the filelog; instances are cached per state
     * @throws IOException on read failure or a missing filelog
     */
    public io.github.search5.hg4j.internal.revlog.Filelog filelog(byte[] path) throws IOException {
        // A small least-recently-used list that saves the cost of opening the same file repeatedly (which reads the whole index
        // each time). The state is a point-in-time view, so the revisions that its manifests name existed when a filelog was first
        // opened. The size is limited so heap does not grow even when many files have large indexes.
        String key = new String(path, java.nio.charset.StandardCharsets.ISO_8859_1);
        synchronized (filelogs) {
            var hit = filelogs.get(key);
            if (hit != null) {
                return hit;
            }
        }
        var opened = openFilelog(path);
        synchronized (filelogs) {
            filelogs.put(key, opened);
        }
        return opened;
    }

    private static final int FILELOG_CACHE = 16;

    private final java.util.LinkedHashMap<String, io.github.search5.hg4j.internal.revlog.Filelog> filelogs =
            new java.util.LinkedHashMap<>(32, 0.75f, true) {
                private static final long serialVersionUID = 1L;

                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, io.github.search5.hg4j.internal.revlog.Filelog> e) {
                    return size() > FILELOG_CACHE;
                }
            };

    private io.github.search5.hg4j.internal.revlog.Filelog openFilelog(byte[] path) throws IOException {
        RepoLayout l = repo.layout();
        byte[] idx = io.github.search5.hg4j.internal.store.StoreFiles.filelogIndex(l, path);
        Path index = io.github.search5.hg4j.internal.store.StoreFiles.resolve(l, idx);
        Path data = io.github.search5.hg4j.internal.store.StoreFiles
                .resolve(l, io.github.search5.hg4j.internal.store.StoreFiles.filelogData(l, path));
        if (!Files.exists(index)) {
            throw new io.github.search5.hg4j.internal.error.RepoFormatException(
                    io.github.search5.hg4j.errors.HgErrorKind.CORRUPT, "a file's history is missing from the store");
        }
        boolean ignore = "ignore".equals(repo.config().get("censor", "policy"));
        return io.github.search5.hg4j.internal.revlog.Filelog.of(Revlog.openForRead(index, data, l.storeDir().resolve("journal")), ignore);
    }

    /** Returns the changelog revlog snapshot. */
    public Revlog revlog() {
        return revlog;
    }

    /** Returns the changelog reader. */
    public Changelog changelog() {
        return changelog;
    }

    /** Returns the number of revisions in the snapshot. */
    public int count() {
        return revlog.count();
    }

    /** Effective phase number per revision (0, 1, 2, 32 or 96). */
    public byte[] phases() {
        return phases;
    }

    /**
     * Tells whether the revision is visible in the scope: {@code VISIBLE} is the served set (neither hidden nor secret),
     * {@code INCLUDING_SECRET} is every revision that is not hidden, and {@code INCLUDING_SECRET_AND_HIDDEN} is every revision.
     */
    public boolean isVisible(int rev, io.github.search5.hg4j.HgScope scope) {
        return rev >= 0 && rev < count() && setOf(scope).get(rev);
    }

    /** Tells whether the revision is in the served set (neither hidden nor secret), the scope the servers use. */
    public boolean isServed(int rev) {
        return rev >= 0 && rev < count() && served.get(rev);
    }

    /**
     * Tells whether a write command may take the revision as a target: the secret axis follows {@code includeSecret}, the
     * hidden axis is always off (a hidden revision is never a write target, whatever the handle's scope).
     */
    public boolean isVisibleSecretAxis(int rev, boolean includeSecret) {
        return rev >= 0 && rev < count() && (includeSecret ? visible : served).get(rev);
    }

    /** Tells whether the revision is hidden (including hiding by obsolescence); the secret phase is irrelevant here. */
    public boolean isHidden(int rev) {
        return hidden.get(rev);
    }

    /** Visible revision numbers of the scope in ascending order. */
    public int[] visibleRevs(io.github.search5.hg4j.HgScope scope) {
        return setOf(scope).stream().toArray();
    }

    /** Served revision numbers (neither hidden nor secret) in ascending order. */
    public int[] servedRevs() {
        return served.stream().toArray();
    }

    /** Revisions a write command may take as targets; see {@link #isVisibleSecretAxis}. */
    public int[] visibleRevsSecretAxis(boolean includeSecret) {
        return (includeSecret ? visible : served).stream().toArray();
    }

    /** Largest revision visible in the scope, or -1 if there is none. */
    public int tipRev(io.github.search5.hg4j.HgScope scope) {
        return setOf(scope).length() - 1;
    }

    /** Largest served revision, or -1 if there is none. */
    public int servedTip() {
        return served.length() - 1;
    }

    private java.util.BitSet setOf(io.github.search5.hg4j.HgScope scope) {
        if (scope.includesHidden()) {
            return everything;
        }
        return scope.includesSecret() ? visible : served;
    }

    /** Tells whether the revision is obsolete (not public and the precursor of a marker). */
    public boolean isObsolete(int rev) {
        return obsolete.get(rev);
    }

    /** All markers of the obsstore; read on every call and not used by the server path. */
    public List<ObsMarker> markers() {
        try {
            return ObsStore.read(repo.layout().storeDir().resolve("obsstore"));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** Nodes of the {@code 1} lines of {@code phaseroots} whose effective phase is draft; a resource that reads the not-yet-committed state looks at the pending file. */
    public List<byte[]> storedDraftRoots() throws IOException {
        Path store = repo.layout().storeDir();
        return PhaseRoots.draftNodes(revlog, pendingOr(repo.pending(), store.resolve("phaseroots.pending"), store.resolve("phaseroots")),
                phases);
    }

    /** Bookmarks as read with the changelog snapshot, parsed on first use (malformed-line warnings go to the event listener). */
    public List<Bookmarks.Entry> bookmarks() {
        List<Bookmarks.Entry> b = bookmarks;
        if (b == null) {
            b = Bookmarks.parse(bookmarkText, revlog, io.github.search5.hg4j.internal.common.TextDecoding.fallbackCharset(
                    repo.config().get("ui", "fallbackencoding"), w -> { }), bookmarkFileName, Bookmarks.warningsOf(repo)).entries();
            bookmarks = b;
        }
        return b;
    }
}
