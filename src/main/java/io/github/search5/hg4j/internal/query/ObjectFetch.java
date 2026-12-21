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

import io.github.search5.hg4j.internal.lfs.LfsPointer;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.format.ChangesetData;
import io.github.search5.hg4j.internal.lfs.LargefileDir;
import io.github.search5.hg4j.internal.lfs.LfsObjectDir;
import io.github.search5.hg4j.internal.lfs.ObjectDir;
import io.github.search5.hg4j.internal.lfs.ObjectStoreException;
import io.github.search5.hg4j.internal.lfs.Standin;
import io.github.search5.hg4j.internal.revlog.Filelog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;

/**
 * Finds the large-file objects (LFS and largefiles) that a repository references and fills in the missing ones from a local
 * source repository.
 *
 * <p>Only object files are added to the repository; changesets, phases and transactions are not touched. Objects are copied
 * from the source <b>only if a changeset visible in the source's query scope references them</b>, so objects of secret or
 * hidden changesets do not leak. A user cache is never a source. The failure of one object is recorded and the rest continue.
 */
public final class ObjectFetch {
    /**
     * One object referenced by the repository.
     *
     * @param largefile {@code true} for a largefile, {@code false} for an LFS object
     * @param id LFS oid or largefile hash; {@code null} for a malformed pointer or standin
     * @param size pointer size for LFS; -1 for a largefile
     * @param path repository path (the large file's path for a largefile)
     * @param changeset node of the first changeset that referenced the object; may be {@code null}
     */
    public record Want(boolean largefile, @Nullable String id, long size, byte[] path, byte @Nullable [] changeset) {}

    /** Why an object could not be fetched. */
    public enum Reason { /** No source was given, or only a listing was requested. */ NO_SOURCE, /** The source does not have the object, or no changeset visible there references it. */ MISSING_AT_SOURCE, /** The object did not match its expected size or hash. */ MISMATCH, /** The entry has no object id (malformed pointer or standin), so it cannot be fetched. */ NOT_AVAILABLE, /** The connection to a remote source was lost while transferring (set by the remote fetcher, not here). */ DISCONNECTED }

    /**
     * One object that could not be fetched.
     *
     * @param want the object
     * @param reason why it is missing
     */
    public record Failure(Want want, Reason reason) {}

    /**
     * Outcome of {@link #run}.
     *
     * @param fetchedCount number of objects copied
     * @param fetchedBytes total size of the copied objects
     * @param failures the objects that are still missing
     */
    public record Result(long fetchedCount, long fetchedBytes, List<Failure> failures) {}

    private ObjectFetch() {}

    /**
     * Collects the objects referenced by LFS revisions and standin revisions among the files <b>changed</b> by the revisions.
     *
     * @param st repository state
     * @param revs revisions to scan; {@code null} for all revisions (including hidden and secret)
     * @return the objects, only the first one per name; a pointer or standin that cannot be read gives an entry without an id
     * @throws IOException on read failure
     */
    public static List<Want> scan(RepoState st, int @Nullable [] revs) throws IOException {
        return scan(st, revs, () -> false);
    }

    /**
     * Like {@link #scan(RepoState, int[])} but checks {@code cancelled} before each changeset.
     *
     * @throws io.github.search5.hg4j.internal.txn.TxnException with {@code CANCELLED} if the condition becomes true
     */
    public static List<Want> scan(RepoState st, int @Nullable [] revs, java.util.function.BooleanSupplier cancelled)
            throws IOException {
        boolean lfs = st.repo().requirements().contains("lfs");
        boolean large = st.repo().requirements().contains("largefiles");
        List<Want> out = new ArrayList<>();
        if (!lfs && !large) {
            return out;
        }
        Set<String> seen = new HashSet<>();
        int n = revs == null ? st.count() : revs.length;
        for (int i = 0; i < n; i++) {
            if (cancelled.getAsBoolean()) {
                throw new io.github.search5.hg4j.internal.txn.TxnException(HgErrorKind.CANCELLED, "cancelled");
            }
            int rev = revs == null ? i : revs[i];
            ChangesetData d = st.changelog().read(rev);
            ManifestText m = null;
            for (byte[] path : d.files()) {
                if (m == null) {
                    m = st.manifest(rev);
                }
                int line = m.find(path);
                if (line < 0) {
                    continue;
                }
                byte[] node = st.revlog().node(rev);
                boolean standin = large && Standin.isStandinPath(path);
                if (!standin && !lfs) {
                    continue;
                }
                Filelog fl = st.filelog(path);
                int frev = fl.revlog().find(HexFormat.of().parseHex(m.nodeHex(line)));
                if (frev < 0) {
                    throw new RepoFormatException(HgErrorKind.CORRUPT, "a file revision named by a manifest is missing");
                }
                if (standin && !FileContents.isLfs(st, fl.revlog(), frev)) {
                    String hash = Standin.readHash(fl, frev);
                    byte[] shown = Standin.largePath(path);
                    String key = hash == null ? "?" + HexFormat.of().formatHex(node) + new String(path, StandardCharsets.ISO_8859_1)
                            : "L" + hash;
                    if (seen.add(key)) {
                        out.add(new Want(true, hash, -1, shown, node));
                    }
                } else if (FileContents.isLfs(st, fl.revlog(), frev)) {
                    FileContents.Pointer p;
                    try {
                        p = FileContents.pointer(fl.revlog(), frev, path);
                    } catch (RepoFormatException e) {
                        // A malformed pointer concerns one object only, so it does not abort the scan: report it as a missing entry
                        // without an id. No path or URL is built and the source is not asked.
                        if (seen.add("?" + HexFormat.of().formatHex(node) + new String(path, StandardCharsets.ISO_8859_1))) {
                            out.add(new Want(false, null, -1, path, node));
                        }
                        continue;
                    }
                    if (seen.add("S" + p.oid())) {
                        Want want = new Want(false, p.oid(), p.size(), path, node);
                        out.add(want);
                        // A standin stored through LFS: if the object exists, the large file named by its content is wanted too.
                        Want target = standin ? standinTarget(st.repo().layout(), want) : null;
                        if (target != null && seen.add("L" + target.id())) {
                            out.add(target);
                        }
                    }
                }
            }
        }
        return out;
    }

    /**
     * Resolves the large file behind a standin that is stored through LFS.
     *
     * @param layout repository layout holding the LFS object
     * @param want an object entry
     * @return the large-file entry named by the standin content (without an id if malformed), or {@code null} if {@code want}
     *     is not the LFS object of a standin or the object is not in {@code layout}
     * @throws IOException on read failure
     */
    public static @Nullable Want standinTarget(RepoLayout layout, Want want) throws IOException {
        String oid = want.id();
        if (want.largefile() || oid == null || !LfsPointer.isOid(oid) || !Standin.isStandinPath(want.path())) {
            return null;
        }
        String hash;
        try {
            hash = Standin.readStoredHash(LfsObjectDir.of(layout), oid, want.size());
        } catch (java.nio.file.NoSuchFileException e) {
            return null;
        }
        return new Want(true, hash, -1, Standin.largePath(want.path()), want.changeset());
    }

    /**
     * Tells whether the object is already in the repository: the named file exists and, for LFS, its length equals the pointer
     * size. The content hash is not recomputed.
     */
    public static boolean present(RepoLayout layout, Want w) throws IOException {
        if (w.id() == null) {
            return false;
        }
        if (w.largefile()) {
            return LargefileDir.of(layout).length(w.id()) >= 0;
        }
        long len = LfsObjectDir.of(layout).length(w.id());
        return len >= 0 && (w.size() < 0 || len == w.size());
    }

    /**
     * Fills in the missing objects.
     *
     * @param dest repository to fill
     * @param wants the objects to ensure
     * @param listOnly if {@code true}, nothing is copied and every missing object is reported as {@link Reason#NO_SOURCE}
     * @param sourceQuery query over the source repository; {@code null} also reports {@link Reason#NO_SOURCE}
     * @param sourceLayout layout of the source repository
     * @param stop polled before each object; when true, the loop ends early
     * @return counts of copied objects and the failures
     * @throws IOException on unexpected read or write failure
     * @implNote An object is copied from the source only when the changeset that referenced it is visible in the source's
     *     query scope; otherwise it is {@link Reason#MISSING_AT_SOURCE}. A size or hash mismatch while adopting is
     *     {@link Reason#MISMATCH}.
     */
    public static Result run(RepoLayout dest, List<Want> wants, boolean listOnly, @Nullable Query sourceQuery,
            @Nullable RepoLayout sourceLayout, BooleanSupplier stop) throws IOException {
        long count = 0;
        long bytes = 0;
        List<Failure> failures = new ArrayList<>();
        for (Want w : wants) {
            if (stop.getAsBoolean()) {
                break;
            }
            if (present(dest, w)) {
                continue;
            }
            if (listOnly || sourceQuery == null || sourceLayout == null) {
                failures.add(new Failure(w, Reason.NO_SOURCE));
                continue;
            }
            if (w.id() == null) {
                failures.add(new Failure(w, Reason.NOT_AVAILABLE));
                continue;
            }
            if (!visibleAtSource(sourceQuery, w)) {
                failures.add(new Failure(w, Reason.MISSING_AT_SOURCE));
                continue;
            }
            ObjectDir from = w.largefile() ? LargefileDir.of(sourceLayout) : LfsObjectDir.of(sourceLayout);
            ObjectDir to = w.largefile() ? LargefileDir.of(dest) : LfsObjectDir.of(dest);
            try {
                to.adopt(from.path(w.id()), w.id(), w.size());
                count++;
                bytes += Math.max(0, to.length(w.id()));
            } catch (NoSuchFileException e) {
                failures.add(new Failure(w, Reason.MISSING_AT_SOURCE));
            } catch (ObjectStoreException e) {
                failures.add(new Failure(w, Reason.MISMATCH));
            }
        }
        return new Result(count, bytes, failures);
    }

    private static boolean visibleAtSource(Query source, Want w) throws IOException {
        if (w.changeset() == null) {
            return false;
        }
        try {
            source.resolveNode(w.changeset());
            return true;
        } catch (QueryException e) {
            return false;
        }
    }
}
