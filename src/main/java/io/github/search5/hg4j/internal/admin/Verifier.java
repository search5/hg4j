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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.common.RepoPathRules;
import io.github.search5.hg4j.internal.dirstate.Dirstate;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.format.ChangesetCodec;
import io.github.search5.hg4j.internal.format.ChangesetData;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.revlog.Filelog;
import io.github.search5.hg4j.internal.lfs.LfsPointer;
import io.github.search5.hg4j.internal.revlog.NodeHash;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.StoreFiles;
import io.github.search5.hg4j.internal.txn.LockWait;
import io.github.search5.hg4j.internal.txn.RepoLock;
import io.github.search5.hg4j.internal.txn.TxnException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;

/**
 * Verifies a repository: changelog, manifest, every filelog, the fncache, the persistent nodemaps, the working directory
 * parents and optionally largefiles. The repository is only read. Damage does not raise an exception; it becomes a
 * {@link Problem} item in the {@link Report}, so one run reports everything it can find.
 *
 * @apiNote Locking: unless {@link Options#lockless} is set, the store lock is held for the whole run, waiting up to
 *     {@link Options#lockWaitMillis}. A stale lock (its owner is gone) is left alone and the run continues without a lock, with
 *     a warning. Cancellation raises {@code TxnException} of kind {@code CANCELLED}. The wording of the item texts need not
 *     match Mercurial letter by letter; what matters is which target an item names and the number of errors. An abandoned
 *     transaction ({@code journal} or {@code rollback-incomplete}) is reported in {@link Report#abandoned} and as a notice
 *     that is not counted as a warning. Corrupt data never aborts the run, with one exception: a blank line in the
 *     {@code fncache} file raises a {@code CORRUPT} {@link RepoFormatException}, as {@code hg verify} aborts with
 *     {@code invalid entry in fncache} for it; the items found before that are not returned.
 * @implNote Heap use is proportional to the number of revisions and distinct file names, not to file contents: file contents
 *     are checked as a stream, texts are cached only up to a fixed budget (48 MiB in total, 16 MiB per text; big texts are
 *     unpacked on demand), and manifests are parsed into line indexes of offsets without a per-line object. Consecutive
 *     manifests are mostly equal, so a revision is compared line by line with its first parent and equal lines are not
 *     parsed again. Only the first {@link Options#maxKept} items are kept, but all are counted.
 */
public final class Verifier {
    /**
     * One damage item.
     *
     * @param warning whether this is a warning rather than an error
     * @param target what is affected: {@code changelog}, {@code manifest}, {@code fncache}, {@code dirstate},
     *     {@code transaction}, a nodemap file such as {@code 00changelog.n}, or a repository path
     * @param rev the revision (changeset number) the item is reported for, or a negative number when unknown
     * @param text description
     */
    public record Problem(boolean warning, String target, long rev, String text) {}

    /**
     * Result of a verification.
     *
     * @param errors number of errors, including those beyond the kept limit
     * @param warnings number of warnings, including those beyond the kept limit
     * @param changesets number of changesets checked
     * @param fileRevisions total number of file revisions checked
     * @param files number of distinct files seen in manifests and changesets
     * @param kept the first items, up to {@link Options#maxKept}
     * @param truncated whether more items existed than were kept
     * @param firstDamaged the smallest changeset number an error was reported for, or -1 when there is none
     * @param abandoned whether an abandoned transaction was found
     * @param lockless whether the run took no store lock (requested, or a stale lock was ignored)
     * @param largefiles the largefiles counts, or {@code null} when largefiles were not checked
     */
    public record Report(long errors, long warnings, long changesets, long fileRevisions, long files, List<Problem> kept,
            boolean truncated, long firstDamaged, boolean abandoned, boolean lockless, @Nullable Largefiles largefiles) {}

    /**
     * Counts of the largefiles check, as in the two summary lines Mercurial prints ({@code searching ...} and
     * {@code verified ...}).
     *
     * @param changesets number of changesets searched
     * @param revisions number of (standin, file node) pairs that were found
     * @param files number of distinct large files among them
     */
    public record Largefiles(long changesets, long revisions, long files) {}

    /** Options of a run; all fields may be set before calling {@link Verifier#run}. */
    public static final class Options {
        /** Checks largefiles (Mercurial's {@code --large}). By default only whether the objects of the working directory parent's standins exist. */
        public boolean checkLargefiles;
        /** Mercurial's {@code --lfa}: check the standins of all revisions. */
        public boolean largefilesAllRevisions;
        /** Mercurial's {@code --lfc}: check that the SHA-1 of each object's content equals its name. */
        public boolean largefilesContents;
        /** Whether to run without taking the store lock. */
        public boolean lockless;
        /** Maximum number of items kept in the report (default 1000); more are only counted. */
        public int maxKept = 1000;
        /** Maximum time to wait for the store lock, in milliseconds. */
        public long lockWaitMillis;
        /** Cancellation check, polled between revisions and files; {@code null} for none. */
        public @Nullable BooleanSupplier cancelled;
        /** Receiver of progress notifications, or {@code null}. */
        public @Nullable ProgressSink progress;
    }

    /** Progress notification (stage name, number processed). */
    public interface ProgressSink {
        /**
         * Reports progress.
         *
         * @param stage the stage: {@code changelog}, {@code manifest} or {@code files}
         * @param done number of items processed so far in the stage
         */
        void step(String stage, long done);
    }

    private static final String ZERO = "0".repeat(40);

    private final OpenRepo repo;
    private final Options opt;
    private final List<Problem> kept = new ArrayList<>();
    private long errors;
    private long warnings;
    private long first = Long.MAX_VALUE;
    private boolean truncated;
    private boolean fncacheHint;

    private Verifier(OpenRepo repo, Options opt) {
        this.repo = repo;
        this.opt = opt;
    }

    /**
     * Verifies the repository.
     *
     * @param repo the open repository
     * @param options the options
     * @return the report
     * @throws IOException on a lock failure, a cancellation ({@code TxnException}), an unreadable {@code phaseroots} or
     *     {@code obsstore}, or a corrupt {@code fncache} structure; damage in the checked data is reported as items instead
     */
    public static Report run(OpenRepo repo, Options options) throws IOException {
        return new Verifier(repo, options).verify();
    }

    /** Counts a problem, remembers the smallest damaged revision for errors, and keeps the item while there is room. */
    private void problem(boolean warning, String target, long rev, String text) {
        if (warning) {
            warnings++;
        } else {
            errors++;
            if (rev >= 0) {
                first = Math.min(first, rev);
            }
        }
        if (kept.size() < opt.maxKept) {
            kept.add(new Problem(warning, target, rev, text));
        } else {
            truncated = true;
        }
    }

    /** Cancellation while checking one file with very many revisions; the caller turns it into a {@link TxnException}. */
    private static final class Cancelled extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Cancelled() {
            super("cancelled", null, false, false);
        }
    }

    private void cancelCheck() throws IOException {
        if (opt.cancelled != null && opt.cancelled.getAsBoolean()) {
            throw new TxnException(HgErrorKind.CANCELLED, "cancelled");
        }
    }

    private void step(String stage, long done) {
        if (opt.progress != null) {
            opt.progress.step(stage, done);
        }
    }

    private static String hex12(byte[] node) {
        return HexFormat.of().formatHex(node).substring(0, 12);
    }

    private static String key(byte[] path) {
        return new String(path, StandardCharsets.ISO_8859_1);
    }

    private static long head8(byte[] node) {
        long v = 0;
        for (int i = 0; i < 8; i++) {
            v = v << 8 | node[i] & 0xff;
        }
        return v;
    }

    private Report verify() throws IOException {
        var layout = repo.layout();
        Path storeLock = layout.storeDir().resolve("lock");
        boolean lockless = opt.lockless;
        RepoLock lock = null;
        if (!lockless) {
            Optional<String> owner = RepoLock.ownerOf(storeLock);
            if (owner.isPresent() && RepoLock.isStale(owner.get())) {
                lockless = true;
                problem(true, "lock", -1, "a stale lock was found and left alone; verifying without the lock");
            } else {
                lock = LockWait.of(repo, opt.lockWaitMillis, opt.cancelled).acquire(storeLock, "lock");
            }
        }
        try {
            RepoState.of(repo, false); // an unreadable phaseroots or obsstore means the check cannot even start
            boolean abandoned = Files.exists(layout.storeDir().resolve("journal"))
                    || Files.exists(layout.storeDir().resolve("rollback-incomplete"));
            return check(abandoned, lockless);
        } finally {
            if (lock != null) {
                lock.close();
            }
        }
    }

    /** Revlog names for which the verifier's own node lookup already counted a nodemap error in strict mode (the same damage is not counted twice). */
    private final Set<String> nodemapReported = new HashSet<>();

    /** Opens a revlog; a broken one becomes an error item and {@code null} is returned. */
    private Revlog open(String name) {
        var layout = repo.layout();
        try {
            Revlog rl = Revlog.open(layout.storeDir().resolve(name + ".i"), layout.storeDir().resolve(name + ".d"));
            if (repo.environment().strictNodemap()) {
                // Strict mode: the verifier's own node lookups are also compared with the trie. A mismatch does not stop the run; it is counted once as an error.
                Revlog.NodeCheck check = io.github.search5.hg4j.internal.nodemap.PersistentNodemap.strictCheck(layout, name, rl);
                if (check != null) {
                    rl.setNodeCheck((node, found) -> {
                        try {
                            check.check(node, found);
                        } catch (RuntimeException e) {
                            if (nodemapReported.add(name)) {
                                problem(false, name + ".n", -1, "persistent nodemap: " + (e.getCause() != null ? e.getCause() : e).getMessage());
                            }
                        }
                    });
                }
            }
            return rl;
        } catch (IOException | RuntimeException e) {
            problem(false, name.equals("00changelog") ? "changelog" : "manifest", -1, "broken revlog! (" + e.getMessage() + ")");
            return null;
        }
    }

    /** For a revlog with a separate data file, compares the file size with the sum of the stored lengths in the index. */
    private void sizeCheck(Revlog rl, String target) {
        if (rl.inline()) {
            return;
        }
        try {
            long expect = 0;
            for (int r = 0; r < rl.count(); r++) {
                expect += rl.storedLength(r);
            }
            Path data = repo.layout().storeDir().resolve(target.equals("changelog") ? "00changelog.d" : "00manifest.d");
            long actual = Files.exists(data) ? Files.size(data) : 0;
            if (actual != expect) {
                problem(false, target, -1, "data length off by " + (actual - expect) + " bytes");
            }
        } catch (IOException | RuntimeException e) {
            // the per-revision checks report the same damage
        }
    }

    private static final OutputStream NULL = OutputStream.nullOutputStream();

    /**
     * Runs the checks in order: changelog (every changeset parses, parents in range, extra well formed), manifest (every
     * manifest is owned by the right changeset and parses strictly, and its entries agree with the changeset's file list),
     * every file (revisions unpack, parents and link revisions are in range, copy sources exist, manifest references match),
     * persistent nodemaps, fncache, and the working directory parents.
     */
    private Report check(boolean abandoned, boolean lockless) throws IOException {
        var layout = repo.layout();
        if (abandoned) {
            problem(true, "transaction", -1, "abandoned transaction found - run hg recover");
            warnings--; // a notice only: it is not counted as a warning
        }
        long fileRevs = 0;
        // ---- changelog
        step("changelog", 0);
        Revlog cl = open("00changelog");
        int ccount = cl == null ? 0 : cl.count();
        try (Revlog.TextCache clCache = new Revlog.TextCache(CACHE_BYTES, CACHE_TEXT)) {
            if (cl != null) {
                sizeCheck(cl, "changelog");
                csFileStart.add(0);
                for (int r = 0; r < ccount; r++) {
                    cancelCheck();
                    try {
                        byte[] raw = cl.rawTextCached(r, clCache);
                        strictExtra(raw);
                        ChangesetData d = ChangesetCodec.parse(raw);
                        byte[] mnode = HexFormat.of().parseHex(d.manifest());
                        manifestOwner.putIfAbsent(mnode, r);
                        for (byte[] f : d.files()) {
                            csFileIds.add(nameId(key(f)));
                        }
                        for (int p : new int[] {cl.p1(r), cl.p2(r)}) {
                            if (p >= r) {
                                problem(false, "changelog", r, "parent out of range");
                            }
                        }
                    } catch (IOException | RuntimeException e) {
                        problem(false, "changelog", r, "unpacking changeset " + hex12(cl.node(r)) + ": " + e.getMessage());
                    }
                    csFileStart.add(csFileIds.size());
                    if (r % 1000 == 0) {
                        step("changelog", r);
                    }
                }
            }
        }
        // ---- manifest
        step("manifest", 0);
        Revlog mr = open("00manifest");
        Map<String, Set<String>> standins = new HashMap<>();
        if (mr == null || ccount > 0 && mr.count() == 0) {
            if (mr != null) {
                problem(false, "manifest", 0, "empty or missing manifest");
            }
        } else {
            sizeCheck(mr, "manifest");
            for (int i = 0; i < manifestOwner.size(); i++) {
                byte[] node = manifestOwner.keyAt(i);
                if (!isZero(node) && mr.find(node) < 0) {
                    problem(false, "manifest", manifestOwner.valueAt(i), "changeset refers to unknown revision " + hex12(node));
                }
            }
            registered = new java.util.BitSet(mr.count());
            try (Revlog.TextCache mCache = new Revlog.TextCache(CACHE_BYTES, CACHE_TEXT)) {
                for (int m = 0; m < mr.count(); m++) {
                    cancelCheck();
                    checkManifest(mr, mCache, m, ccount, standins);
                    if (m % 1000 == 0) {
                        step("manifest", m);
                    }
                }
            }
            recent.clear();
        }
        // ---- files
        step("files", 0);
        int done = 0;
        Set<String> names = new LinkedHashSet<>(nameIds.keySet());
        for (String name : new TreeSet<>(names)) {
            cancelCheck();
            try {
                fileRevs += checkFile(name, referenced.get(name), cl, ccount);
            } catch (Cancelled c) {
                throw new TxnException(HgErrorKind.CANCELLED, "cancelled");
            }
            referenced.remove(name);
            if (++done % 1000 == 0) {
                step("files", done);
            }
        }
        // ---- a damaged persistent nodemap is a warning, not an error
        if (layout.has("persistent-nodemap")) {
            nodemapWarnings("00changelog", cl);
            nodemapWarnings("00manifest", mr);
        }
        // ---- fncache
        if (layout.has("fncache")) {
            checkFncache(names);
        }
        if (fncacheHint) {
            problem(true, "fncache", -1, "hint: run \"hg debugrebuildfncache\" to recover from corrupt fncache");
            warnings--;
        }
        // ---- working directory parents
        try {
            byte[][] parents = Dirstate.readParents(layout);
            if (parents != null && cl != null) {
                for (byte[] p : parents) {
                    if (p != null && !isZero(p) && cl.find(p) < 0) {
                        problem(true, "dirstate", -1, "ignoring unknown working parent " + hex12(p) + "!");
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            // the entries of the dirstate are not compared
        }
        Largefiles largefiles = opt.checkLargefiles ? checkLargefiles(standins, cl, mr, ccount) : null;
        return new Report(errors, warnings, ccount, fileRevs, nameIds.size(), kept, truncated, first == Long.MAX_VALUE ? -1 : first,
                abandoned, lockless, largefiles);
    }

    /** Every extra item on the date line must contain a {@code :} (key and value). */
    private static void strictExtra(byte[] text) throws IOException {
        int nl1 = indexOf(text, 0);
        int nl2 = nl1 < 0 ? -1 : indexOf(text, nl1 + 1);
        int nl3 = nl2 < 0 ? -1 : indexOf(text, nl2 + 1);
        if (nl3 < 0) {
            return;
        }
        String date = new String(text, nl2 + 1, nl3 - nl2 - 1, StandardCharsets.ISO_8859_1);
        String[] parts = date.split(" ", 3);
        if (parts.length == 3) {
            for (String item : parts[2].split("\0", -1)) {
                if (!item.isEmpty() && io.github.search5.hg4j.internal.format.ExtraCodec.findUnescapedColon(
                        item.getBytes(StandardCharsets.ISO_8859_1)) < 0) {
                    throw new IOException("not enough values to unpack in the changeset extra");
                }
            }
        }
    }

    private static int indexOf(byte[] t, int from) {
        for (int i = from; i < t.length; i++) {
            if (t[i] == '\n') {
                return i;
            }
        }
        return -1;
    }

    private void nodemapWarnings(String name, @Nullable Revlog rl) {
        if (rl == null) {
            return;
        }
        try {
            boolean strict = repo.environment().strictNodemap();
            for (io.github.search5.hg4j.internal.nodemap.PersistentNodemap.Problem p
                    : io.github.search5.hg4j.internal.nodemap.PersistentNodemap.problems(repo.layout(), name, rl)) {
                if (!p.text().contains("docket is missing") && !(strict && p.aborts() && nodemapReported.contains(name))) { // a nodemap that was never written is not damage
                    // In strict mode, damage that would abort reads is an error; everything else is a warning in both modes.
                    // Counting the strict case as an error is this library's choice (observed in Mercurial 7.2: {@code verify} said nothing about a damaged nodemap data file, also with strict mode, while {@code hg debugnodemap --check} reports the same file as inconsistent; reporting it here keeps a damaged lookup cache from going unnoticed and is kept on purpose).
                    problem(!(strict && p.aborts()), name + ".n", -1, "persistent nodemap: " + p.text());
                }
            }
        } catch (IOException | RuntimeException e) {
            problem(true, name + ".n", -1, "persistent nodemap: " + e.getMessage());
        }
    }

    private static boolean isZero(byte[] n) {
        for (byte b : n) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    // ---- one manifest revision
    /** Text cache limits: up to 16 MiB per text and 48 MiB in total; bigger texts are not cached but unpacked each time. */
    private static final long CACHE_BYTES = 48L << 20;
    private static final int CACHE_TEXT = 16 << 20;

    /** Numbers of the names (paths) seen so far; changeset file lists and manifest entries refer to the same name by the same number. */
    private final Map<String, Integer> nameIds = new LinkedHashMap<>();
    /** From a manifest node to the number of the first changeset that refers to it. */
    private final NodeTable manifestOwner = new NodeTable();
    /** For each changeset, the range of its file name numbers ({@code csFileStart[r]..csFileStart[r+1]}). */
    private final IntList csFileStart = new IntList();
    private final IntList csFileIds = new IntList();
    /** File name to the file revisions the manifests refer to (first 8 bytes of the node). A value may be added several times; duplicates are dropped by sorting later. */
    private final Map<String, LongList> referenced = new HashMap<>();
    /** Manifest revisions whose entries were all registered in the table above. A line equal to the parent's was registered by the parent and is not registered again. */
    private java.util.BitSet registered = new java.util.BitSet();

    private int nameId(String name) {
        Integer id = nameIds.get(name);
        if (id == null) {
            id = nameIds.size();
            nameIds.put(name, id);
            idNames.add(name);
        }
        return id;
    }

    /**
     * Checks one manifest revision: it unpacks, its link revision points at the changeset that references it, its lines parse
     * strictly and in sorted order, and its entries agree with the file list of the owning changeset. Entries that equal a
     * parent's line are skipped because the parent already registered them.
     */
    private void checkManifest(Revlog mr, Revlog.TextCache cache, int m, int ccount, Map<String, Set<String>> standins) {
        byte[] text;
        try {
            text = mr.rawTextCached(m, cache);
        } catch (IOException | RuntimeException e) {
            problem(false, "manifest", m, "unpacking " + hex12(mr.node(m)) + ": " + e.getMessage());
            return;
        }
        byte[] node = mr.node(m);
        int link = mr.linkRev(m);
        int owner = manifestOwner.get(node);
        if (link < 0 || link >= ccount) {
            problem(false, "manifest", -1, "rev " + m + " points to nonexistent changeset " + link);
            problem(true, "manifest", -1, "(expected )");
        } else if (owner < 0) {
            problem(false, "manifest", -1, hex12(node) + " not in changesets");
        } else if (owner != link) {
            problem(false, "manifest", -1, "rev " + m + " points to unexpected changeset " + link);
        }
        int p1r = mr.p1(m);
        int p2r = mr.p2(m);
        Idx a = parentIdx(mr, cache, p1r);
        Idx cur = new Idx();
        try {
            // Mercurial reads the stored delta as manifest text: the new bytes of its fragments, joined, must parse line by line.
            byte[] delta = mr.storedDeltaCached(m, cache);
            if (delta != null) {
                new Idx().scan(deltaText(delta));
            }
            if (a != null) {
                cur.scanAgainst(text, a);
            } else {
                cur.scan(text);
            }
        } catch (IOException e) {
            problem(false, "manifest", m, "reading delta " + hex12(node) + ": " + e.getMessage());
            return;
        }
        recent.put(m, cur);
        boolean cross = owner >= 0 && owner < ccount && owner == link;
        int csFrom = cross ? csFileStart.get(owner) : 0;
        int csTo = cross ? csFileStart.get(owner + 1) : 0;
        int[] listedIds = cross ? csFileIds.sortedRange(csFrom, csTo) : new int[0];
        // Cross-check: the files this manifest introduced against the changeset's file list.
        if (cross) {
            Set<Integer> seen = new HashSet<>();
            for (int i = csFrom; i < csTo; i++) {
                int id = csFileIds.get(i);
                if (!seen.add(id)) {
                    continue;
                }
                String f = nameOf(id);
                if (cur.find(f.getBytes(StandardCharsets.ISO_8859_1)) < 0) {
                    Path idx = filelogIndex(f);
                    if (idx == null || !Files.exists(idx)) {
                        problem(false, f, owner, "in changeset but not in manifest");
                        problem(false, f, -1, "empty or missing " + f);
                    }
                }
            }
        }
        Idx b = parentIdx(mr, cache, p2r);
        boolean ra = a != null && registered.get(p1r);
        boolean rb = b != null && registered.get(p2r);
        int ia = 0;
        int ib = 0;
        for (int i = 0; i < cur.n; i++) {
            boolean s1 = false;
            boolean s2 = false;
            if (a != null && cur.mate[i] >= 0) {
                s1 = true; // the line was carried over unchanged from the parent
                ia = cur.mate[i] + 1;
            } else if (a != null) {
                while (ia < a.n && Idx.comparePath(a, ia, cur, i) < 0) {
                    ia++;
                }
                s1 = ia < a.n && Idx.comparePath(a, ia, cur, i) == 0 && Idx.sameNode(a, ia, cur, i);
            }
            if (b != null) {
                while (ib < b.n && Idx.comparePath(b, ib, cur, i) < 0) {
                    ib++;
                }
                s2 = ib < b.n && Idx.comparePath(b, ib, cur, i) == 0 && Idx.sameNode(b, ib, cur, i);
            }
            if (s1 && ra || s2 && rb) {
                continue; // the same line was already registered by the parent
            }
            String p = new String(cur.t, cur.ls[i], cur.ns[i] - cur.ls[i], StandardCharsets.ISO_8859_1);
            byte[] fnode = HexFormat.of().parseHex(new String(cur.t, cur.ns[i] + 1, 40, StandardCharsets.US_ASCII));
            int id = nameId(p);
            referenced.computeIfAbsent(p, k -> new LongList()).add(head8(fnode));
            if (p.startsWith(".hglf/")) {
                standins.computeIfAbsent(p, k -> new LinkedHashSet<>()).add(new String(cur.t, cur.ns[i] + 1, 40, StandardCharsets.US_ASCII));
            }
            if (cross && !s1 && !s2) {
                if (Arrays.binarySearch(listedIds, id) < 0) {
                    problem(false, p, owner, "in manifest but not in changeset");
                }
            }
        }
        registered.set(m);
    }

    private String nameOf(int id) {
        return idNames.get(id);
    }

    /** Name for each number in {@link #nameIds}. */
    private final List<String> idNames = new ArrayList<>();

    /** Line indexes of the few most recently read manifests (the last 4), so parents are not parsed again; a few copies proportional to the number of files on the heap. */
    private final Map<Integer, Idx> recent = new java.util.LinkedHashMap<>() {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, Idx> eldest) {
            return size() > 4;
        }
    };

    /** Returns the line index of a parent manifest (from the cache or parsed now), or {@code null} when there is no parent or it cannot be read. */
    private @Nullable Idx parentIdx(Revlog mr, Revlog.TextCache cache, int p) {
        if (p < 0) {
            return null;
        }
        Idx cached = recent.get(p);
        if (cached != null) {
            return cached;
        }
        try {
            Idx out = new Idx();
            out.scan(mr.rawTextCached(p, cache));
            recent.put(p, out);
            return out;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** The new bytes of all fragments of a delta, joined in order. Throws {@link IOException} when a fragment is malformed. */
    private static byte[] deltaText(byte[] delta) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int i = 0;
        while (i < delta.length) {
            if (delta.length - i < 12) {
                throw new IOException("patch cannot be decoded");
            }
            long len = java.nio.ByteBuffer.wrap(delta, i + 8, 4).getInt();
            if (len < 0 || len > delta.length - i - 12) {
                throw new IOException("patch cannot be decoded");
            }
            out.write(delta, i + 12, (int) len);
            i += 12 + (int) len;
        }
        return out.toByteArray();
    }

    /**
     * Line index of a manifest text. Lines of the form {@code <path>\0<40 hex digits>[x|l]\n} are read strictly: paths must be
     * in strictly ascending byte order. No object is created per line; only the start, NUL and line end offsets are kept in
     * arrays.
     */
    private static final class Idx {
        byte[] t = new byte[0];
        int n;
        int[] ls = new int[64];
        int[] ns = new int[64];
        int[] le = new int[64];
        /** Line number of the equal line in the parent index (a carried-over line), or -1. */
        int[] mate = new int[64];

        private void add(int start, int nul, int nl, int parentLine) {
            if (n == ls.length) {
                ls = Arrays.copyOf(ls, n * 2);
                ns = Arrays.copyOf(ns, n * 2);
                le = Arrays.copyOf(le, n * 2);
                mate = Arrays.copyOf(mate, n * 2);
            }
            ls[n] = start;
            ns[n] = nul;
            le[n] = nl;
            mate[n] = parentLine;
            n++;
        }

        /** Reads one line starting at {@code pos} strictly and adds it; returns the start of the next line. {@code prev*} is the path of the previous line (-1 for none). */
        private int line(byte[] text, int pos, int prevStart, int prevEnd) throws IOException {
            int len = text.length;
            int nl = pos;
            while (nl < len && text[nl] != '\n') {
                nl++;
            }
            if (nl >= len) {
                throw new IOException("Manifest did not end in a newline.");
            }
            int nul = pos;
            while (nul < nl && text[nul] != 0) {
                nul++;
            }
            int rest = nl - nul - 1;
            if (nul >= nl || nul == pos || rest < 40) {
                throw new IOException("Manifest had implausibly-short line.");
            }
            for (int k = nul + 1; k <= nul + 40; k++) {
                byte h = text[k];
                if (!(h >= '0' && h <= '9' || h >= 'a' && h <= 'f' || h >= 'A' && h <= 'F')) {
                    throw new IOException("invalid node length in manifest");
                }
            }
            if (rest > 41 || rest == 41 && text[nul + 41] != 'x' && text[nul + 41] != 'l') {
                throw new IOException("invalid node length in manifest");
            }
            if (prevStart >= 0 && Arrays.compareUnsigned(text, prevStart, prevEnd, text, pos, nul) >= 0) {
                throw new IOException("Manifest lines not in sorted order.");
            }
            add(pos, nul, nl, -1);
            return nl + 1;
        }

        /**
         * Same checks as {@link #scan}, but a line that is byte-for-byte equal to the next line of the already verified parent
         * index {@code a} is carried over without being parsed again (almost all lines, since a manifest changes a few lines per
         * revision). Sort order is still checked between carried-over and newly parsed lines.
         */
        void scanAgainst(byte[] text, Idx a) throws IOException {
            t = text;
            n = 0;
            int pos = 0;
            int len = text.length;
            int j = 0;
            int prevStart = -1;
            int prevEnd = -1;
            int prevMate = -2;
            while (pos < len) {
                if (j < a.n) {
                    int alen = a.le[j] + 1 - a.ls[j];
                    if (pos + alen <= len && Arrays.equals(a.t, a.ls[j], a.le[j] + 1, text, pos, pos + alen)) {
                        int nul = pos + a.ns[j] - a.ls[j];
                        if (prevStart >= 0 && prevMate != j - 1 && Arrays.compareUnsigned(text, prevStart, prevEnd, text, pos, nul) >= 0) {
                            throw new IOException("Manifest lines not in sorted order.");
                        }
                        add(pos, nul, pos + alen - 1, j);
                        prevStart = pos;
                        prevEnd = nul;
                        prevMate = j;
                        pos += alen;
                        j++;
                        continue;
                    }
                }
                int start = pos;
                pos = line(text, pos, prevStart, prevEnd);
                prevStart = start;
                prevEnd = ns[n - 1];
                prevMate = -2;
                while (j < a.n && Arrays.compareUnsigned(a.t, a.ls[j], a.ns[j], text, start, prevEnd) < 0) {
                    j++;
                }
                if (j < a.n && Arrays.compareUnsigned(a.t, a.ls[j], a.ns[j], text, start, prevEnd) == 0) {
                    j++;
                }
            }
        }

        void scan(byte[] text) throws IOException {
            t = text;
            n = 0;
            int pos = 0;
            int prevStart = -1;
            int prevEnd = -1;
            while (pos < text.length) {
                int start = pos;
                pos = line(text, pos, prevStart, prevEnd);
                prevStart = start;
                prevEnd = ns[n - 1];
            }
        }

        static int comparePath(Idx x, int i, Idx y, int j) {
            return Arrays.compareUnsigned(x.t, x.ls[i], x.ns[i], y.t, y.ls[j], y.ns[j]);
        }

        /** Assuming the paths are equal, whether the 40-character file node texts are equal. The flag (x, l) is not compared. */
        static boolean sameNode(Idx x, int i, Idx y, int j) {
            return Arrays.equals(x.t, x.ns[i] + 1, x.ns[i] + 41, y.t, y.ns[j] + 1, y.ns[j] + 41);
        }

        /** Binary search: the line number of the path, or -1. */
        int find(byte[] path) {
            int lo = 0;
            int hi = n - 1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                int c = Arrays.compareUnsigned(t, ls[mid], ns[mid], path, 0, path.length);
                if (c < 0) {
                    lo = mid + 1;
                } else if (c > 0) {
                    hi = mid - 1;
                } else {
                    return mid;
                }
            }
            return -1;
        }
    }

    private static final class IntList {
        private int[] a = new int[1024];
        private int n;

        void add(int v) {
            if (n == a.length) {
                a = Arrays.copyOf(a, n * 2);
            }
            a[n++] = v;
        }

        int get(int i) {
            return a[i];
        }

        int size() {
            return n;
        }

        /** A sorted copy of the values in {@code [from, to)}, for binary search. */
        int[] sortedRange(int from, int to) {
            int[] c = Arrays.copyOfRange(a, from, to);
            Arrays.sort(c);
            return c;
        }
    }

    private static final class LongList {
        private long[] a = new long[4];
        private int n;

        void add(long v) {
            if (n == a.length) {
                a = Arrays.copyOf(a, n * 2);
            }
            a[n++] = v;
        }

        /** The values sorted, without duplicates. */
        long[] sortedDistinct() {
            long[] c = Arrays.copyOf(a, n);
            Arrays.sort(c);
            int w = 0;
            for (int i = 0; i < c.length; i++) {
                if (i == 0 || c[i] != c[i - 1]) {
                    c[w++] = c[i];
                }
            }
            return w == c.length ? c : Arrays.copyOf(c, w);
        }
    }

    /** Table from a node (20 bytes) to a number. Keeps insertion order (so entries can be walked by index) and creates no object per revision; open addressing over a flat key array. */
    private static final class NodeTable {
        private byte[] keys = new byte[20 * 1024];
        private int[] vals = new int[1024];
        private int[] slots = new int[4096];
        private int n;

        private static int hash(byte[] b, int off) {
            return (b[off] & 0xff) << 24 | (b[off + 1] & 0xff) << 16 | (b[off + 2] & 0xff) << 8 | b[off + 3] & 0xff;
        }

        int get(byte[] node) {
            int mask = slots.length - 1;
            for (int s = hash(node, 0) * 0x9E3779B1 >>> 7 & mask;; s = s + 1 & mask) {
                int e = slots[s];
                if (e == 0) {
                    return -1;
                }
                if (Arrays.equals(keys, (e - 1) * 20, (e - 1) * 20 + 20, node, 0, 20)) {
                    return vals[e - 1];
                }
            }
        }

        void putIfAbsent(byte[] node, int value) {
            if (get(node) >= 0) {
                return;
            }
            if (n == vals.length) {
                keys = Arrays.copyOf(keys, keys.length * 2);
                vals = Arrays.copyOf(vals, vals.length * 2);
            }
            System.arraycopy(node, 0, keys, n * 20, 20);
            vals[n] = value;
            n++;
            if (n * 2 > slots.length) {
                slots = new int[slots.length * 2];
                for (int i = 0; i < n; i++) {
                    insertSlot(i);
                }
            } else {
                insertSlot(n - 1);
            }
        }

        private void insertSlot(int i) {
            int mask = slots.length - 1;
            int s = hash(keys, i * 20) * 0x9E3779B1 >>> 7 & mask;
            while (slots[s] != 0) {
                s = s + 1 & mask;
            }
            slots[s] = i + 1;
        }

        int size() {
            return n;
        }

        byte[] keyAt(int i) {
            return Arrays.copyOfRange(keys, i * 20, i * 20 + 20);
        }

        int valueAt(int i) {
            return vals[i];
        }
    }

    /** Strict whole-text parse of lines {@code <path>\0<40 hex digits>[x|l]\n}: paths in strictly ascending byte order; returns path and hex node per line. */
    private static List<byte[][]> parseManifest(byte[] text) throws IOException {
        List<byte[][]> out = new ArrayList<>();
        int pos = 0;
        byte[] prev = null;
        while (pos < text.length) {
            int nl = pos;
            while (nl < text.length && text[nl] != '\n') {
                nl++;
            }
            if (nl >= text.length) {
                throw new IOException("Manifest did not end in a newline.");
            }
            int nul = pos;
            while (nul < nl && text[nul] != 0) {
                nul++;
            }
            int rest = nl - nul - 1;
            if (nul >= nl || nul == pos || rest < 40) {
                throw new IOException("Manifest had implausibly-short line.");
            }
            byte[] path = Arrays.copyOfRange(text, pos, nul);
            byte[] hex = Arrays.copyOfRange(text, nul + 1, nul + 41);
            for (byte h : hex) {
                if (!(h >= '0' && h <= '9' || h >= 'a' && h <= 'f' || h >= 'A' && h <= 'F')) {
                    throw new IOException("invalid node length in manifest");
                }
            }
            if (rest > 41 || rest == 41 && text[nul + 41] != 'x' && text[nul + 41] != 'l') {
                throw new IOException("invalid node length in manifest");
            }
            if (prev != null && Arrays.compareUnsigned(prev, path) >= 0) {
                throw new IOException("Manifest lines not in sorted order.");
            }
            prev = path;
            out.add(new byte[][] {path, hex});
            pos = nl + 1;
        }
        return out;
    }

    /** The index file of a path's filelog, or {@code null} when the path cannot name one. */
    private @Nullable Path filelogIndex(String name) {
        byte[] path = name.getBytes(StandardCharsets.ISO_8859_1);
        if (!RepoPathRules.isValidPath(path) && !safeForStore(path)) {
            return null;
        }
        return StoreFiles.resolve(repo.layout(), StoreFiles.filelogIndex(repo.layout(), path));
    }

    /** Names such as {@code .hg} are still readable because their encoded names live inside {@code data}; only paths that cannot be read at all (empty, absolute, NUL, {@code .} or {@code ..} components) are rejected. */
    private static boolean safeForStore(byte[] p) {
        if (p.length == 0 || p[0] == '/') {
            return false;
        }
        int start = 0;
        for (int i = 0; i <= p.length; i++) {
            if (i < p.length && p[i] == 0) {
                return false;
            }
            if (i == p.length || p[i] == '/') {
                int len = i - start;
                if (len == 0 || len == 1 && p[start] == '.' || len == 2 && p[start] == '.' && p[start + 1] == '.') {
                    return false;
                }
                start = i + 1;
            }
        }
        return true;
    }

    // ---- one file
    /**
     * Checks one filelog: every revision unpacks (or its LFS object verifies), revision flags are known, parents and link
     * revisions are in range, copy sources exist, and the revisions agree with the manifests' references (no unknown
     * reference, none unreferenced). Returns the number of revisions.
     */
    private long checkFile(String name, @Nullable LongList refList, @Nullable Revlog cl, int ccount) {
        Path idx = filelogIndex(name);
        if (idx == null) {
            problem(false, name, -1, "empty or missing " + name);
            return 0;
        }
        byte[] pathBytes = name.getBytes(StandardCharsets.ISO_8859_1);
        if (!Files.exists(idx)) {
            problem(false, name, -1, "empty or missing " + name);
            return 0;
        }
        Filelog fl;
        try {
            Path data = StoreFiles.resolve(repo.layout(), StoreFiles.filelogData(repo.layout(), pathBytes));
            fl = Filelog.of(Revlog.open(idx, data), true);
        } catch (IOException | RuntimeException e) {
            problem(false, name, 0, "broken revlog! (" + e.getMessage() + ")");
            return 0;
        }
        Revlog rl = fl.revlog();
        long[] have = new long[rl.count()];
        try (Revlog.TextCache cache = new Revlog.TextCache(CACHE_BYTES / 3, CACHE_TEXT / 8)) {
            boolean ignoreCensor = "ignore".equals(repo.config().get("censor", "policy"));
            for (int r = 0; r < rl.count(); r++) {
                if ((r & 1023) == 1023 && opt.cancelled != null && opt.cancelled.getAsBoolean()) {
                    throw new Cancelled();
                }
                have[r] = head8(rl.node(r));
                int link = rl.linkRev(r);
                if (cl != null && (link < 0 || link >= ccount)) {
                    problem(false, name, -1, "rev " + r + " points to nonexistent changeset " + link);
                    problem(true, name, -1, "(expected )");
                }
                int flags = rl.flags(r);
                if ((flags & Revlog.FLAG_CENSORED) != 0) {
                    if (!ignoreCensor) {
                        problem(false, name, link >= 0 ? link : -1, "censored file data");
                    }
                    continue;
                }
                // Flags 0x0040 to 0x1000 are information bits and are ignored (the delta-info-revlog requirement sets them).
                int unknown = flags & ~(Revlog.FLAG_EXTSTORED | Revlog.IGNORED_FLAGS);
                if (unknown != 0) {
                    problem(false, name, link >= 0 ? link : -1, "unpacking " + hex12(rl.node(r)) + ": incompatible revision flag '0x"
                            + Integer.toHexString(unknown) + "'");
                    continue;
                }
                try {
                    if ((flags & Revlog.FLAG_EXTSTORED) != 0) {
                        checkLfs(name, rl, r, link);
                    } else if (rl.fullLength(r) >= 0 && rl.fullLength(r) <= CACHE_TEXT / 8) {
                        rl.rawTextCached(r, cache); // small text: cache the base so the delta chain is not unpacked from the start again
                    } else {
                        rl.rawText(r, NULL);
                    }
                } catch (IOException | RuntimeException e) {
                    problem(false, name, link >= 0 ? link : -1, "unpacking " + hex12(rl.node(r)) + ": " + e.getMessage());
                    continue;
                }
                if (rl.p1(r) < -1 || rl.p1(r) >= r || rl.p2(r) < -1 || rl.p2(r) >= r) {
                    problem(false, name, link >= 0 ? link : -1, "checking parents of " + hex12(rl.node(r)) + ": revlog index out of range");
                }
                if (rl.p1(r) < 0 && (flags & ~(Revlog.IGNORED_FLAGS | Revlog.FLAG_EXTSTORED)) == 0) {
                    checkCopy(name, fl, r, link);
                }
            }
        } catch (IOException e) {
            problem(false, name, -1, "cannot close the data file: " + e.getMessage());
        }
        if (refList != null) {
            long[] refs = refList.sortedDistinct();
            long[] haveSorted = have.clone();
            Arrays.sort(haveSorted);
            for (long h : refs) {
                if (Arrays.binarySearch(haveSorted, h) < 0) {
                    problem(false, name, -1, "manifest refers to unknown revision");
                    break;
                }
            }
            for (int r = 0; r < rl.count(); r++) {
                if (Arrays.binarySearch(refs, have[r]) < 0) {
                    problem(false, name, -1, hex12(rl.node(r)) + " not in manifests");
                }
            }
        }
        return rl.count();
    }

    /** For a revision without a first parent, checks that its copy source (from the metadata or LFS pointer) names an existing revision. */
    private void checkCopy(String name, Filelog fl, int r, int link) {
        try {
            String src;
            String rev;
            if ((fl.revlog().flags(r) & Revlog.FLAG_EXTSTORED) != 0) {
                // the copy information of an LFS revision is in its pointer
                LfsPointer p = LfsPointer.parse(fl.revlog().rawText(r));
                byte[] copy = p.copyPath();
                src = copy == null ? null : new String(copy, StandardCharsets.UTF_8);
                rev = p.copyRev();
            } else {
                Map<String, String> meta = fl.metadata(r);
                src = meta.get("copy");
                rev = meta.get("copyrev");
            }
            if (src == null || rev == null) {
                return;
            }
            byte[] sp = src.getBytes(StandardCharsets.UTF_8);
            Path sidx = filelogIndex(new String(sp, StandardCharsets.ISO_8859_1));
            if (sidx == null || !Files.exists(sidx)) {
                problem(false, name, link, "empty or missing copy source revlog " + src + ":" + rev.substring(0, Math.min(12, rev.length())));
                return;
            }
            Revlog srl = Revlog.open(sidx, StoreFiles.resolve(repo.layout(), StoreFiles.filelogData(repo.layout(), sp)));
            if (srl.find(HexFormat.of().parseHex(rev)) < 0) {
                problem(false, name, link, "checking rename of " + hex12(fl.revlog().node(r)) + ": " + src + "@" + rev + ": no node");
            }
        } catch (IOException | RuntimeException e) {
            problem(false, name, link, "checking rename of " + hex12(fl.revlog().node(r)) + ": " + e.getMessage());
        }
    }

    /**
     * Reads the object of an LFS pointer and checks its size, its SHA-256 and the node of the file revision (a hash that also
     * covers the parents and the copy header). The object is never fetched from a remote and the user cache is not consulted.
     */
    private void checkLfs(String name, Revlog rl, int r, int link) throws IOException {
        LfsPointer pointer = LfsPointer.parse(rl.rawText(r));
        String oid = pointer.oid();
        Path obj = StoreFiles.lfsObject(repo.layout(), oid);
        if (!Files.isRegularFile(obj)) {
            throw new IOException("lfs object " + oid.substring(0, 12) + " is missing");
        }
        int p1 = rl.p1(r);
        int p2 = rl.p2(r);
        // A parent out of range is reported separately, so the node hash is skipped then.
        boolean parentsKnown = p1 >= -1 && p1 < r && p2 >= -1 && p2 < r;
        MessageDigest node = parentsKnown
                ? NodeHash.start(p1 < 0 ? new byte[20] : rl.node(p1), p2 < 0 ? new byte[20] : rl.node(p2)) : null;
        try (var in = Files.newInputStream(obj)) {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 16];
            byte[] copy = pointer.copyPath();
            String copyRev = pointer.copyRev();
            int n = in.readNBytes(buf, 0, buf.length);
            if (node != null && copy != null && copyRev != null) {
                node.update(new byte[] {1, '\n'});
                node.update("copy: ".getBytes(StandardCharsets.US_ASCII));
                node.update(copy);
                node.update(("\ncopyrev: " + copyRev + "\n").getBytes(StandardCharsets.US_ASCII));
                node.update(new byte[] {1, '\n'});
            } else if (node != null && n >= 2 && buf[0] == 1 && buf[1] == '\n') {
                node.update(new byte[] {1, '\n', 1, '\n'});
            }
            long total = 0;
            while (n > 0) {
                sha.update(buf, 0, n);
                if (node != null) {
                    node.update(buf, 0, n);
                }
                total += n;
                n = in.readNBytes(buf, 0, buf.length);
            }
            if (!HexFormat.of().formatHex(sha.digest()).equals(oid) || total != pointer.size()
                    || node != null && !Arrays.equals(node.digest(), rl.node(r))) {
                throw new IOException("integrity check failed on " + name + ":" + r);
            }
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    // ---- fncache
    /**
     * Compares the fncache with the file names of the history. A filelog file on disk that is missing from the fncache, and an
     * fncache line without a file or without a name in the history (orphan), are warnings.
     *
     * @throws RepoFormatException of kind {@code CORRUPT} for a blank line in the file
     */
    private void checkFncache(Set<String> names) throws IOException {
        var layout = repo.layout();
        Path file = layout.storeDir().resolve("fncache");
        byte[] raw;
        try {
            raw = Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            raw = new byte[0];
        }
        Set<String> lines = new HashSet<>();
        int lineNo = 1;
        int start = 0;
        for (int i = 0; i < raw.length; i++) {
            if (raw[i] == '\n') {
                if (i == start) {
                    throw new RepoFormatException(HgErrorKind.CORRUPT, "invalid entry in fncache, line " + lineNo);
                }
                lines.add(new String(raw, start, i - start, StandardCharsets.ISO_8859_1));
                lineNo++;
                start = i + 1;
            }
        }
        if (start < raw.length) {
            lines.add(new String(raw, start, raw.length - start, StandardCharsets.ISO_8859_1));
        }
        Set<String> history = new HashSet<>();
        for (String n : names) {
            byte[] p = n.getBytes(StandardCharsets.ISO_8859_1);
            for (String ext : new String[] {".i", ".d"}) {
                history.add(new String(io.github.search5.hg4j.internal.store.StorePathEncoder.fncacheLine(p, ext),
                        StandardCharsets.ISO_8859_1));
            }
        }
        for (String n : new TreeSet<>(names)) {
            byte[] p = n.getBytes(StandardCharsets.ISO_8859_1);
            for (String ext : new String[] {".i", ".d"}) {
                String line = new String(io.github.search5.hg4j.internal.store.StorePathEncoder.fncacheLine(p, ext), StandardCharsets.ISO_8859_1);
                byte[] stored = io.github.search5.hg4j.internal.store.StorePathEncoder.encode(p, ext, layout.storeLayout());
                if (Files.isRegularFile(StoreFiles.resolve(layout, stored)) && !lines.contains(line) && safeForStore(p)) {
                    problem(true, "fncache", -1, "revlog '" + line + "' not in fncache!");
                    fncacheHint = true;
                }
            }
        }
        for (String line : new TreeSet<>(lines)) {
            boolean onDisk;
            byte[] lb = line.getBytes(StandardCharsets.ISO_8859_1);
            try {
                onDisk = Files.isRegularFile(StoreFiles.resolve(layout,
                        io.github.search5.hg4j.internal.store.StorePathEncoder.encodeSuffixName(lb, layout.storeLayout())));
            } catch (RuntimeException e) {
                onDisk = false;
            }
            if (!onDisk || !history.contains(line)) {
                problem(true, "fncache", -1, "orphan data file '" + line + "'");
            }
        }
    }

    // ---- largefiles
    /**
     * Largefiles check: with {@code --large} whether the objects that the standins of the working directory parent point to
     * exist, with {@code --lfa} the same for all revisions, with {@code --lfc} also whether the SHA-1 of the content equals the
     * name. Without a working directory parent there is no revision to look at unless {@code --lfa} is given (Mercurial behaves
     * the same).
     */
    private Largefiles checkLargefiles(Map<String, Set<String>> standins, @Nullable Revlog cl, @Nullable Revlog mr, long ccount) {
        // Counted as Mercurial 7.2 does: with --lfa every changeset counts as searched, otherwise the current revision counts (as 1
        // even when there is none). A revision is a (standin, file node) pair, a file is a name, and missing or corrupt objects are counted too.
        long searched = opt.largefilesAllRevisions ? ccount : 1;
        long revisions = 0;
        Set<String> files = new HashSet<>();
        Path dir = repo.largefilesDir();
        if (opt.largefilesAllRevisions) {
            for (Map.Entry<String, Set<String>> e : standins.entrySet()) {
                for (String nodeHex : e.getValue()) {
                    if (checkStandin(dir, e.getKey(), nodeHex, -1)) {
                        revisions++;
                        files.add(e.getKey());
                    }
                }
            }
            return new Largefiles(searched, revisions, files.size());
        }
        long current = currentRev(cl);
        if (current < 0 || mr == null || cl == null) {
            return new Largefiles(searched, 0, 0);
        }
        try {
            byte[] manifestNode = HexFormat.of().parseHex(ChangesetCodec.parse(cl.rawText((int) current)).manifest());
            int m = mr.find(manifestNode);
            if (m < 0) {
                return new Largefiles(searched, 0, 0);
            }
            for (byte[][] entry : parseManifest(mr.rawText(m))) {
                String p = key(entry[0]);
                if (p.startsWith(".hglf/")) {
                    if (checkStandin(dir, p, new String(entry[1], StandardCharsets.US_ASCII), current)) {
                        revisions++;
                        files.add(p);
                    }
                }
            }
        } catch (IOException | RuntimeException ex) {
            problem(false, "largefiles", current, "cannot read the current manifest: " + ex.getMessage());
        }
        return new Largefiles(searched, revisions, files.size());
    }

    /** Revision number of the working directory parent (p1), or -1 when there is none, it is the null node, or it is not in the changelog. */
    private long currentRev(@Nullable Revlog cl) {
        try {
            byte[][] parents = Dirstate.readParents(repo.layout());
            if (parents == null || parents[0] == null || isZero(parents[0]) || cl == null) {
                return -1;
            }
            return cl.find(parents[0]);
        } catch (IOException | RuntimeException e) {
            return -1;
        }
    }

    /** Checks the object one standin points to. When {@code reportRev} is negative, problems are reported for the changeset that introduced the standin revision (its link revision). Returns whether the standin revision exists. */
    private boolean checkStandin(Path dir, String standin, String nodeHex, long reportRev) {
        Filelog fl;
        try {
            fl = repo.state().filelog(standin.getBytes(StandardCharsets.ISO_8859_1));
        } catch (IOException | RuntimeException ex) {
            return false;
        }
        try {
            int r = fl.revlog().find(HexFormat.of().parseHex(nodeHex));
            if (r < 0) {
                return false;
            }
            long rev = reportRev >= 0 ? reportRev : fl.revlog().linkRev(r);
            String shown = standin.substring(".hglf/".length());
            String hash;
            if (repo.requirements().contains("lfs") && (fl.revlog().flags(r) & Revlog.FLAG_EXTSTORED) != 0) {
                // a standin stored through LFS: read the content that is unpacked from the LFS object
                var p = io.github.search5.hg4j.internal.lfs.LfsPointer.parse(fl.revlog().rawText(r));
                var value = io.github.search5.hg4j.internal.lfs.Standin.readStoredHash(
                        io.github.search5.hg4j.internal.lfs.LfsObjectDir.of(repo.layout()), p.oid(), p.size());
                hash = value == null ? "" : value;
            } else {
                hash = new String(fl.content(r), StandardCharsets.US_ASCII).strip();
            }
            Path object = dir.resolve(hash);
            if (hash.isEmpty() || hash.contains("/") || !Files.isRegularFile(object)) {
                problem(false, shown, rev, "references missing " + dir.getFileName() + "/" + hash);
            } else if (opt.largefilesContents && !hasContentHash(object, hash)) {
                problem(false, shown, rev, "references corrupted " + dir.getFileName() + "/" + hash);
            }
        } catch (IOException | RuntimeException ex) {
            problem(false, standin, -1, "cannot read the standin: " + ex.getMessage());
            return false;
        }
        return true;
    }

    /** Whether the SHA-1 of the object's content equals its name (hex). The content is streamed; an unreadable object counts as different. */
    private static boolean hasContentHash(Path object, String hash) {
        try (java.io.InputStream in = Files.newInputStream(object)) {
            MessageDigest sha = MessageDigest.getInstance("SHA-1");
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0;) {
                sha.update(buf, 0, n);
            }
            return HexFormat.of().formatHex(sha.digest()).equalsIgnoreCase(hash);
        } catch (IOException | NoSuchAlgorithmException e) {
            return false;
        }
    }
}
