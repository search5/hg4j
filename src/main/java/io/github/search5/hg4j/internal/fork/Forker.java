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
package io.github.search5.hg4j.internal.fork;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.admin.RepoInit;
import io.github.search5.hg4j.internal.exchange.apply.ApplyResult;
import io.github.search5.hg4j.internal.hooks.HookResult;
import io.github.search5.hg4j.internal.hooks.HookRunner;
import io.github.search5.hg4j.internal.pull.LocalPull;
import io.github.search5.hg4j.internal.query.Bookmarks;
import io.github.search5.hg4j.internal.query.ObjectFetch;
import io.github.search5.hg4j.internal.query.ObsStore;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.Query;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.store.RequirementsFile;
import io.github.search5.hg4j.internal.txn.LockWait;
import io.github.search5.hg4j.internal.txn.RepoLock;
import io.github.search5.hg4j.internal.txn.TxnException;
import io.github.search5.hg4j.internal.txn.WriteGuard;
import io.github.search5.hg4j.internal.write.WriteSupport;
import java.util.HashMap;
import java.util.BitSet;
import java.util.ArrayDeque;
import java.nio.file.StandardOpenOption;
import java.nio.channels.FileChannel;
import java.nio.ByteBuffer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * Forks a repository on the server: copies the {@code served} part of the source (no secret and no hidden changesets) into a
 * new folder without a working copy. When no changeset is invisible, the store files are hard-linked (or copied when linking
 * is not possible); otherwise nothing is linked and only the visible changesets are moved through the change-apply core.
 * The source is read while holding its repository lock, and the source hooks {@code prelock}, {@code preoutgoing} and
 * {@code outgoing} run.
 *
 * @apiNote Failure handling: if anything fails (including cancellation), what this call created is removed again: the
 *     destination folder if it did not exist before, or only its contents if it was an empty folder. A non-empty destination
 *     is refused with {@link NotEmptyException} before any hook runs. Cleanup is best effort and never hides the original
 *     error. A hard-linked store shares files with the source, so a file is never modified in place by the fork; the
 *     {@code fncache} file, which can change, is copied instead of linked. The lock wait is limited by
 *     {@link Request#lockWaitMillis}.
 * @implNote Order: refuse a non-empty destination, run {@code prelock}, take the store lock, check the write guard, run
 *     {@code preoutgoing} (a rejection fails the fork), build the copy, then run {@code outgoing} (not rejectable). Objects of
 *     LFS and largefiles are fetched only for the file revisions that the copied changesets point to, and a cancellation during
 *     that step removes the copy instead of reporting success.
 */
public final class Forker {
    private Forker() {}

    /** Input of a fork. Fields other than the two constructor arguments may be set before {@link Forker#fork}. */
    public static final class Request {
        /** The repository to copy from. */
        public final OpenRepo source;
        /** The folder to create or fill; it must not exist or must be empty. */
        public final Path destination;
        /** Hook callbacks of the application, or {@code null} for none. */
        public @Nullable HgHooks hooks;
        /** Maximum time to wait for the source repository lock, in milliseconds (default 600000). */
        public long lockWaitMillis = 600_000;
        /** Cancellation check, polled between steps; default never cancels. */
        public BooleanSupplier cancelled = () -> false;
        /** Tells which bookmark names are not copied (excluded from exchange); default excludes none. */
        public Predicate<String> bookmarkExcluded = n -> false;

        /**
         * Creates a request.
         *
         * @param source the repository to copy from
         * @param destination the folder to create or fill
         */
        public Request(OpenRepo source, Path destination) {
            this.source = source;
            this.destination = destination;
        }
    }

    /**
     * Result of a fork.
     *
     * @param hardLinked whether the store was hard-linked (no changeset was invisible); otherwise the visible changesets were copied
     * @param changesetCount number of visible changesets in the copy
     * @param failures LFS or largefiles objects that could not be copied; empty when none or when the repository has neither
     */
    public record Outcome(boolean hardLinked, long changesetCount, List<ObjectFetch.Failure> failures) {}

    /** The destination exists and is not an empty folder; kind {@code ALREADY_EXISTS}. */
    public static final class NotEmptyException extends TxnException {
        private static final long serialVersionUID = 1L;

        /** Creates the exception. */
        public NotEmptyException() {
            super(HgErrorKind.ALREADY_EXISTS, "destination is not empty");
        }
    }

    /**
     * Forks the repository as described by the request.
     *
     * @param r the request
     * @return how the copy was made and what it contains
     * @throws NotEmptyException when the destination is not an empty folder
     * @throws TxnException with kind {@code HOOK} when {@code prelock} or {@code preoutgoing} rejects, {@code CANCELLED} on
     *     cancellation, {@code CONFIG} for an invalid {@code phases.publish}, or {@code CORRUPT} when not every visible
     *     changeset was copied
     * @throws IOException on other I/O errors, including lock acquisition failures
     */
    public static Outcome fork(Request r) throws IOException {
        RepoLayout layout = r.source.layout();
        Path dst = r.destination.toAbsolutePath().normalize();
        boolean existed = Files.exists(dst, LinkOption.NOFOLLOW_LINKS);
        if (existed) {
            if (!Files.isDirectory(dst)) {
                throw new NotEmptyException();
            }
            try (Stream<Path> s = Files.list(dst)) {
                if (s.findAny().isPresent()) {
                    throw new NotEmptyException();
                }
            }
        }
        var th = WriteSupport.hooks(r.source, r.hooks);
        HookRunner runner = th.runner().withCancel(r.cancelled);
        runHook(runner, "prelock", Map.of(), true);
        try (RepoLock lock = LockWait.of(r.source, r.lockWaitMillis, r.cancelled).acquire(layout.storeDir().resolve("lock"), "lock")) {
            WriteGuard.check(layout, lock.brokeStale());
            runHook(runner, "preoutgoing", Map.of("HG_SOURCE", "clone"), true);
            boolean made = false;
            try {
                r.source.invalidateState();
                RepoState st = RepoState.of(r.source);
                Outcome out = build(r, st, dst);
                made = true;
                runHook(runner, "outgoing", Map.of("HG_NODE", "0".repeat(40), "HG_SOURCE", "clone"), false);
                return out;
            } finally {
                if (!made) {
                    discard(dst, existed);
                }
            }
        }
    }

    /** Runs a source hook; a rejection becomes a {@code HOOK} error only for hooks that can reject. */
    private static void runHook(HookRunner runner, String type, Map<String, String> env, boolean rejectable) throws IOException {
        HookResult res = runner.run(type, env, null, new io.github.search5.hg4j.internal.hooks.HookLog());
        if (rejectable && res.rejected()) {
            throw new TxnException(HgErrorKind.HOOK, res.message() == null ? type + " hook failed" : res.message(), null,
                    res.cause());
        }
    }

    /**
     * Creates the destination repository with the same format requirements (the persistent nodemap only when everything is
     * served), then fills it: hard links for a fully visible repository, a local pull of the visible changesets otherwise,
     * plus the relevant obsolescence markers and the referenced LFS or largefiles objects. Source phase roots are copied only
     * when {@code phases.publish} is false, because a publishing repository has everything public.
     */
    private static Outcome build(Request r, RepoState st, Path dst) throws IOException {
        RepoLayout layout = r.source.layout();
        Revlog cl = st.revlog();
        int n = cl.count();
        int[] servedRevs = st.servedRevs();
        long served = servedRevs.length;
        boolean allServed = servedRevs.length == n;
        RepoInit.Spec spec = specOf(layout, allServed);
        RepoInit.create(dst, spec);
        for (String extra : new String[] {"lfs", "largefiles"}) {
            if (layout.has(extra)) {
                RepoLayout dl = RepoLayout.open(dst);
                RequirementsFile.add(dl, extra);
            }
        }
        boolean publishing;
        try {
            publishing = r.source.config().getBoolean("phases", "publish", true);
        } catch (io.github.search5.hg4j.errors.HgRepositoryException e) {
            throw new TxnException(HgErrorKind.CONFIG, "invalid phases.publish setting in the source", null, e);
        }
        checkCancelled(r);
        if (allServed) {
            linkStore(layout, RepoLayout.open(dst), r, st, publishing);
        } else {
            OpenRepo target = OpenRepo.open(dst, r.source.environment());
            try {
                var p = new LocalPull.Params(r.source, target);
                p.txnName = "fork";
                p.hookSource = "clone";
                p.sourceHooks = false; // fork itself runs the source preoutgoing and outgoing hooks once
                p.fetchObjects = false;
                p.importAllBookmarks = true;
                p.bookmarkExcluded = r.bookmarkExcluded;
                p.lockWaitMillis = r.lockWaitMillis;
                p.cancelled = r.cancelled;
                p.force = true;
                ApplyResult ar = LocalPull.pull(p);
                if (ar.newNodes().size() != served) {
                    throw new TxnException(HgErrorKind.CORRUPT, "fork did not copy every visible changeset");
                }
            } finally {
                target.close();
            }
        }
        if (!allServed) {
            copyRelevantMarkers(layout, RepoLayout.open(dst), cl, servedRevs, st.phases(), r.cancelled);
        }
        // Objects: only those that the file revisions of the copied changesets point to.
        List<ObjectFetch.Failure> failures = List.of();
        if (layout.has("lfs") || layout.has("largefiles")) {
            List<ObjectFetch.Want> wants = ObjectFetch.scan(st, servedRevs, r.cancelled);
            failures = ObjectFetch.run(RepoLayout.open(dst), wants, false, Query.of(st, io.github.search5.hg4j.HgScope.VISIBLE), layout, r.cancelled).failures();
            checkCancelled(r); // a cancelled object copy silently skips the rest: do not report success, remove the copy
        }
        return new Outcome(allServed, served, failures);
    }

    private static void checkCancelled(Request r) throws TxnException {
        if (r.cancelled.getAsBoolean()) {
            throw new TxnException(HgErrorKind.CANCELLED, "cancelled");
        }
    }

    private static void checkCancelled(BooleanSupplier cancelled) throws TxnException {
        if (cancelled.getAsBoolean()) {
            throw new TxnException(HgErrorKind.CANCELLED, "cancelled");
        }
    }

    /**
     * Copies the obsolescence markers that concern the copied changesets. A fully hard-linked copy gets the whole
     * {@code obsstore} through the link; when only visible changesets are copied, only markers "about" the copied changesets
     * are copied. Following Mercurial 7.2's {@code clone --pull -r}: a marker is copied when one of its successors is in the
     * copied set, and the chain continues through the precursors of copied markers; a marker without successors (a prune) is
     * copied when its precursor or one of its recorded parents is in the set (including the chain), except that a prune of a
     * secret changeset is not reached through its parents. A marker whose precursor is in the set but whose successors are not
     * is not copied (nor when the copied changeset only has an obsolete parent), and markers of unrelated branches are not
     * copied. Marker bytes are written unchanged, without re-encoding.
     *
     * @implNote Only the length and precursor of each marker, and an index from "node that makes the marker relevant" to marker
     *     numbers, are kept on the heap. The chain is expanded once per node, so the work is not quadratic in the chain
     *     length. The selected markers are then copied from the source file by position in runs, so marker bytes are never
     *     collected on the heap. Cancellation is polled while scanning, expanding and copying. An empty source store or an
     *     unreadable version byte copies nothing.
     */
    static void copyRelevantMarkers(RepoLayout src, RepoLayout dst, Revlog cl, int[] servedRevs, byte[] phases,
            BooleanSupplier cancelled) throws IOException {
        Path file = src.storeDir().resolve("obsstore");
        if (!Files.exists(file) || Files.size(file) <= 1) {
            return;
        }
        // Keep only what selection needs per marker (byte length, precursor) plus an index of "markers having this node as
        // successor (or as precursor, for a prune)". The chain is expanded once per node, so it is not quadratic.
        List<ByteBuffer> precursors = new ArrayList<>();
        List<Integer> lengths = new ArrayList<>();
        Map<ByteBuffer, List<Integer>> reachedFrom = new HashMap<>();
        Set<ByteBuffer> secret = new HashSet<>();
        for (int r = 0; r < phases.length; r++) {
            if (phases[r] >= 2) {
                secret.add(ByteBuffer.wrap(cl.node(r)));
            }
        }
        int version = ObsStore.scanRaw(file, (m, raw) -> {
            int index = precursors.size();
            if (index % 1024 == 0) {
                checkCancelled(cancelled);
            }
            ByteBuffer precursor = ByteBuffer.wrap(m.precursor());
            precursors.add(precursor);
            lengths.add(raw.length);
            if (m.successors().isEmpty()) {
                reachedFrom.computeIfAbsent(precursor, k -> new ArrayList<>(1)).add(index);
                // A prune that names a copied revision as parent is copied too; a prune of a secret changeset is left out because it would leak that node.
                List<byte[]> parents = m.parents();
                if (parents != null && !secret.contains(precursor)) {
                    for (byte[] parent : parents) {
                        reachedFrom.computeIfAbsent(ByteBuffer.wrap(parent), k -> new ArrayList<>(1)).add(index);
                    }
                }
            } else {
                for (byte[] s : m.successors()) {
                    reachedFrom.computeIfAbsent(ByteBuffer.wrap(s), k -> new ArrayList<>(1)).add(index);
                }
            }
        });
        if (version < 0) {
            return;
        }
        Set<ByteBuffer> wanted = new HashSet<>();
        ArrayDeque<ByteBuffer> pending = new ArrayDeque<>();
        for (int r : servedRevs) {
            ByteBuffer node = ByteBuffer.wrap(cl.node(r));
            if (wanted.add(node)) {
                pending.add(node);
            }
        }
        BitSet keep = new BitSet(precursors.size());
        while (!pending.isEmpty()) {
            checkCancelled(cancelled);
            List<Integer> found = reachedFrom.remove(pending.poll());
            if (found == null) {
                continue;
            }
            for (int i : found) {
                keep.set(i);
                if (wanted.add(precursors.get(i))) {
                    pending.add(precursors.get(i));
                }
            }
        }
        if (keep.isEmpty()) {
            return;
        }
        // Copy the chosen markers' bytes from the source by position, unchanged (not collected on the heap).
        try (FileChannel from = FileChannel.open(file);
                FileChannel to = FileChannel.open(dst.storeDir().resolve("obsstore"), StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            to.write(ByteBuffer.wrap(new byte[] {(byte) version}));
            long position = 1;
            long runStart = -1;
            for (int i = 0; i <= keep.length(); i++) {
                if (keep.get(i)) {
                    if (runStart < 0) {
                        runStart = position;
                    }
                } else if (runStart >= 0) {
                    long done = runStart;
                    while (done < position) {
                        checkCancelled(cancelled);
                        long n = from.transferTo(done, Math.min(position - done, 1 << 20), to);
                        if (n <= 0) {
                            throw new IOException("the obsstore became shorter while it was read");
                        }
                        done += n;
                    }
                    runStart = -1;
                }
                if (i < lengths.size()) {
                    position += lengths.get(i);
                }
            }
        }
    }

    /** Format requirements to create the destination with; the persistent nodemap is kept only when requested. */
    private static RepoInit.Spec specOf(RepoLayout l, boolean keepNodemap) {
        return new RepoInit.Spec(l.has("store"), l.has("fncache"), l.has("dotencode"), l.has("generaldelta"),
                l.has("sparserevlog"), l.has("revlog-compression-zstd"), keepNodemap && l.has("persistent-nodemap"),
                l.has("dirstate-v2"), l.has("dirstate-tracked-key-v1"), l.has("share-safe"), l.has("bookmarksinstore"),
                l.has("delta-info-revlog"), l.has("internal-phase-2"));
    }

    // ---- hard-link copy ----

    /**
     * Hard-links every store file (copying when linking fails), skipping what {@link #skip} excludes, then writes the
     * {@code bookmarks} file with the visible bookmarks that are not excluded from exchange. A non-publishing source also gets
     * its {@code phaseroots} copied.
     */
    private static void linkStore(RepoLayout src, RepoLayout dst, Request r, RepoState st, boolean publishing)
            throws IOException {
        Path from = src.storeDir();
        Path to = dst.storeDir();
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                Path rel = from.relativize(p);
                String name = rel.toString();
                if (name.isEmpty() || skip(name)) {
                    continue;
                }
                Path target = to.resolve(name);
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    Files.createDirectories(target);
                    continue;
                }
                if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                if (r.cancelled.getAsBoolean()) {
                    throw new TxnException(HgErrorKind.CANCELLED, "cancelled");
                }
                Files.createDirectories(target.getParent());
                if (name.equals("fncache")) {
                    Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
                } else {
                    linkOrCopy(p, target);
                }
            }
        }
        if (!publishing) {
            Path roots = from.resolve("phaseroots");
            if (Files.exists(roots)) {
                Files.copy(roots, to.resolve("phaseroots"), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        // Bookmarks: only visible ones that are not excluded from exchange.
        Revlog cl = st.revlog();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Bookmarks.Entry e : st.bookmarks()) {
            String name = new String(e.name(), StandardCharsets.UTF_8);
            int rev = cl.find(e.node());
            if (rev < 0 || !st.isServed(rev)
                    || io.github.search5.hg4j.internal.write.BookmarkWriter.excluded(r.bookmarkExcluded, name)) {
                continue;
            }
            out.writeBytes(HexFormat.of().formatHex(e.node()).getBytes(StandardCharsets.US_ASCII));
            out.write(' ');
            out.writeBytes(e.name());
            out.write('\n');
        }
        if (out.size() > 0) {
            Path file = dst.has("bookmarksinstore") ? dst.storeDir().resolve("bookmarks") : dst.hgDir().resolve("bookmarks");
            Files.write(file, out.toByteArray());
        }
    }

    /** Store entries that are not linked: transaction leftovers, locks, phases and bookmarks (written separately), the object folders (only referenced objects are copied separately), and caches. */
    private static boolean skip(String rel) {
        String top = rel.contains("/") ? rel.substring(0, rel.indexOf('/')) : rel;
        String base = rel.substring(rel.lastIndexOf('/') + 1);
        if (top.equals("lfs") || top.equals("cache") || top.equals("requires")) {
            return true;
        }
        if (!rel.contains("/") && (base.startsWith("journal") || base.startsWith("undo") || base.equals("lock")
                || base.equals("phaseroots") || base.equals("bookmarks") || base.equals("bookmarks.current")
                || base.endsWith(".a") || base.endsWith(".pending") || base.endsWith(".tmp"))) {
            return true;
        }
        return false;
    }

    /** Hard-links, and copies when the file system or a security manager does not allow it. */
    private static void linkOrCopy(Path from, Path to) throws IOException {
        try {
            Files.createLink(to, from);
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    // ---- cleanup after failure ----

    /** Removes only what this call created: the folder itself if the destination did not exist before, otherwise only its contents. */
    private static void discard(Path dst, boolean existed) {
        try {
            if (!Files.exists(dst, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            try (Stream<Path> s = Files.list(dst)) {
                for (Path child : (Iterable<Path>) s::iterator) {
                    deleteTree(child);
                }
            }
            if (!existed) {
                Files.deleteIfExists(dst);
            }
        } catch (IOException e) {
            // cleanup is best effort and must not hide the original error
        }
    }

    /** Deletes a file or a folder tree without following symbolic links. */
    private static void deleteTree(Path p) throws IOException {
        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
            try (Stream<Path> s = Files.list(p)) {
                for (Path c : (Iterable<Path>) s::iterator) {
                    deleteTree(c);
                }
            }
        }
        Files.deleteIfExists(p);
    }
}
