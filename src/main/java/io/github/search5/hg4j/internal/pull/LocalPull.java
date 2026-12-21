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
package io.github.search5.hg4j.internal.pull;

import io.github.search5.hg4j.internal.txn.Recovery;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.exchange.BundleMaker;
import io.github.search5.hg4j.internal.exchange.apply.ApplyJob;
import io.github.search5.hg4j.internal.exchange.apply.ApplyResult;
import io.github.search5.hg4j.internal.exchange.apply.ChangeApplier;
import io.github.search5.hg4j.internal.hooks.SourceHooks;
import io.github.search5.hg4j.internal.query.Bookmarks;
import io.github.search5.hg4j.internal.query.ObjectFetch;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.Query;
import io.github.search5.hg4j.internal.query.QueryException;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.txn.TxnException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;

/**
 * Pulls from a source repository on the same machine.
 *
 * <p>The changesets to fetch are chosen from the source's {@code served} scope (no secret or hidden changesets). They are
 * first written to a temporary bundle file, and then the change-applying core takes the target lock and applies the bundle in
 * one transaction. Nothing is ever written to the source. Remote (HTTP and SSH) pulls use the same applying core and differ
 * only in where the data comes from.
 *
 * @implNote The bundle is spooled to a file in the target repository's spool area and always deleted afterwards. Stale push
 *     spools are removed first. The whole selection is done on the source's visible revisions; when any tip is requested, the
 *     wanted set is closed over the ancestors of those tips.
 */
public final class LocalPull {
    private LocalPull() {}

    /**
     * Input of a pull. All fields are public and mutable; set them before calling {@link #pull(Params)}.
     *
     * <p>Defaults: no selection (everything visible is pulled), content hashes are verified, objects are fetched, the
     * transaction and hook source are named {@code "pull"}, source hooks run here, and the lock wait is ten minutes.
     */
    public static final class Params {
        /** Repository to pull from; only read. */
        public final OpenRepo source;
        /** Repository that receives the changesets. */
        public final OpenRepo target;
        /** Revision names whose ancestors are pulled. */
        public List<String> revisions = List.of();
        /** Branch names whose heads (and ancestors) are pulled; an unknown branch fails with {@code UNKNOWN}. */
        public List<String> branches = List.of();
        /** Source bookmark names to pull; an unknown name fails with {@code UNKNOWN}. */
        public List<String> bookmarks = List.of();
        /** The {@code #fragment} of the source URL: the heads of that branch if it names a branch, otherwise a revision name. */
        public @Nullable String fragment;
        /** Allows pulling from a repository with no common changeset. Otherwise {@link UnrelatedException} is raised. */
        public boolean force;
        /** Pulls changesets as {@code secret} in the target and does not import bookmarks. */
        public boolean secret;
        /** Whether the content hash of every received revision is recomputed. */
        public boolean verifyReceived = true;
        /** Whether large-file objects referenced by the received changesets are fetched from the source. */
        public boolean fetchObjects = true;
        /** Imports all source bookmarks, as a fork does (also when they would diverge, as with {@code -B}). */
        public boolean importAllBookmarks;
        /** Transaction name; see the note on {@link #pull(Params)} for the {@code file:} URL form. */
        public String txnName = "pull";
        /** Value of the hook source variable for hooks run by the transaction. */
        public String hookSource = "pull";
        /** Runs the source's {@code preoutgoing} and {@code outgoing} hooks here. Set to {@code false} if the caller runs them (fork). */
        public boolean sourceHooks = true;
        /** URL reported to hooks as the source; {@code null} if none. */
        public @Nullable String hookUrl;
        /** Extra lines for the transaction's undo record. */
        public List<String> undoLines = List.of();
        /** Application hooks to run; {@code null} for none. */
        public @Nullable HgHooks hooks;
        /** Maximum time to wait for the target lock, in milliseconds. */
        public long lockWaitMillis = 600_000;
        /** Polled during the work; returning {@code true} cancels the pull. */
        public BooleanSupplier cancelled = () -> false;
        /** Upper bound on the bytes received from the source (the size of the changegroup built from it); {@code null} for no limit. Exceeding it fails with {@code LIMIT_EXCEEDED}. */
        public @Nullable Long maxReceiveBytes;
        /** Wraps the output stream of the temporary file (progress reporting and cancellation). */
        public java.util.function.UnaryOperator<java.io.OutputStream> wrap = o -> o;
        /** Bookmark names for which this predicate is true are not imported. */
        public Predicate<String> bookmarkExcluded = n -> false;
        /** Suffix used to name a diverged bookmark; {@code null} for the default. */
        public @Nullable String divergeSuffix;
        /** Bookmarks to place in the same transaction. */
        public List<ApplyJob.Placement> placements = List.of();

        /**
         * Creates parameters with default values.
         *
         * @param source repository to pull from
         * @param target repository that receives the changesets
         */
        public Params(OpenRepo source, OpenRepo target) {
            this.source = source;
            this.target = target;
        }
    }

    /** Wraps {@code out} so that writing more than {@code max} bytes fails with {@code LIMIT_EXCEEDED}; returns {@code out} itself if {@code max} is null. */
    private static java.io.OutputStream limited(java.io.OutputStream out, @Nullable Long max) {
        if (max == null) {
            return out;
        }
        return new java.io.FilterOutputStream(out) {
            private long total;

            private void add(long n) throws IOException {
                total += n;
                if (total > max) {
                    throw new TxnException(HgErrorKind.LIMIT_EXCEEDED, "the data received from the source exceeds the limit");
                }
            }

            @Override
            public void write(int b) throws IOException {
                add(1);
                out.write(b);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                add(len);
                out.write(b, off, len);
            }
        };
    }

    /**
     * Pulls the selected changesets from the source into the target.
     *
     * @param p pull parameters
     * @return the result of the apply step
     * @throws IOException if the pull fails; the exception kinds include {@code UNKNOWN} (unknown revision, branch, or
     *     bookmark), {@code UNRELATED} (see {@link UnrelatedException}), {@code LIMIT_EXCEEDED}, {@code CONFIG} (invalid
     *     {@code phases.publish} in the source), and cancellation or lock errors from the applying core
     * @apiNote On failure the target repository is unchanged. The source is never modified.
     * @implNote Source bookmarks that are diverged (contain {@code @} but do not end with it) are neither exported nor
     *     imported. A bookmark whose name is invalid, or that would read as a revision (except for a fork copy), is reported as
     *     skipped with {@code INVALID_NAME}; naming it explicitly still selects its changeset, and only the bookmark is skipped.
     *     Changesets that the target already has change phase only inside the ancestor range of the requested heads. A pull
     *     from a repository without a common changeset fails unless {@code force} is set; an empty target is exempt. For a
     *     {@code file:} source URL the transaction name becomes {@code "pull\nfile://<path>"}, as in Mercurial 7.2. Branch
     *     heads include closed heads.
     */
    public static ApplyResult pull(Params p) throws IOException {
        RepoState sst = RepoState.of(p.source);
        Revlog scl = sst.revlog();
        Query q = Query.of(sst, io.github.search5.hg4j.HgScope.VISIBLE);
        int n = scl.count();
        // tips to pull; with no selection, all visible revisions are wanted
        Set<Integer> tips = new LinkedHashSet<>();
        boolean explicit = false;
        for (String name : p.revisions) {
            explicit = true;
            tips.addAll(lookup(q, name));
        }
        for (String name : p.branches) {
            explicit = true;
            List<Integer> heads = branchHeads(sst, q, name);
            if (heads.isEmpty()) {
                throw new QueryException(HgErrorKind.UNKNOWN, "unknown branch '" + name + "'");
            }
            tips.addAll(heads);
        }
        if (p.fragment != null) {
            explicit = true;
            List<Integer> heads = branchHeads(sst, q, p.fragment);
            tips.addAll(heads.isEmpty() ? lookup(q, p.fragment) : heads);
        }
        List<Bookmarks.Entry> remoteMarks = Bookmarks.load(RepoState.bookmarksFile(p.source.layout()), scl, Bookmarks.fallbackOf(p.target),
                Bookmarks.warningsOf(p.target)).entries();
        Map<String, byte[]> servedMarks = new TreeMap<>();
        List<ApplyResult.SkippedBookmark> skipped = new ArrayList<>();
        // a bookmark skipped for its name still selects its changeset when named explicitly; only the name is skipped
        Map<String, byte[]> selectableOnly = new TreeMap<>();
        for (Bookmarks.Entry e : remoteMarks) {
            int r = scl.find(e.node());
            if (r < 0 || !sst.isServed(r)) {
                continue;
            }
            String name = new String(e.name(), StandardCharsets.UTF_8);
            if (divergentName(name) && !p.importAllBookmarks) {
                // a diverged name is not imported by a pull (Mercurial 7.2 does not list it either); a fork copies it, as a local clone does
                continue;
            }
            // importing new names uses the same name check as wire receipt; a fork's full copy is exempt
            if (!validName(name) || !p.importAllBookmarks && io.github.search5.hg4j.internal.write.BookmarkWriter.readsAsRevision(name)) {
                skipped.add(new ApplyResult.SkippedBookmark(name, ApplyResult.SkippedBookmark.Reason.INVALID_NAME));
                selectableOnly.put(name, e.node());
                continue;
            }
            servedMarks.put(name, e.node());
        }
        for (String b : p.bookmarks) {
            explicit = true;
            byte[] node = servedMarks.getOrDefault(b, selectableOnly.get(b));
            if (node == null) {
                throw new QueryException(HgErrorKind.UNKNOWN, "remote bookmark " + b + " not found!");
            }
            tips.add(scl.find(node));
        }
        BitSet want = new BitSet(n);
        if (!explicit) {
            for (int r = 0; r < n; r++) {
                if (sst.isServed(r)) {
                    want.set(r);
                }
            }
        } else {
            for (int r : tips) {
                want.set(r);
            }
            for (int r = want.length() - 1; r >= 0; r--) {
                if (want.get(r)) {
                    for (int par : new int[] {scl.p1(r), scl.p2(r)}) {
                        if (par >= 0) {
                            want.set(par);
                        }
                    }
                }
            }
        }
        RepoState tst = RepoState.of(p.target);
        Revlog tcl = tst.revlog();
        boolean sourceHasServed = false;
        boolean common = false;
        for (int r = 0; r < n && !(sourceHasServed && common); r++) {
            if (sst.isServed(r)) {
                sourceHasServed = true;
                if (tcl.find(scl.node(r)) >= 0) {
                    common = true;
                }
            }
        }
        if (tcl.count() > 0 && sourceHasServed && !common && !p.force) {
            throw new UnrelatedException();
        }
        List<byte[]> missing = new ArrayList<>();
        for (int r = want.nextSetBit(0); r >= 0; r = want.nextSetBit(r + 1)) {
            if (tcl.find(scl.node(r)) < 0) {
                missing.add(scl.node(r));
            }
        }
        Path staged = null;
        Recovery.removeStalePushSpools(p.target.layout());
        try (Recovery.PushSpool spool = missing.isEmpty() ? null : Recovery.openPullSpool(p.target.layout())) {
            if (spool != null) {
                if (p.sourceHooks) {
                    SourceHooks.preoutgoing(p.source, null, "pull", p.cancelled);
                }
                staged = spool.path();
                byte[] phases = sst.phases();
                BundleMaker.make(p.source.layout(), "none-v3", missing, node -> phases[scl.find(node)], staged,
                        o -> p.wrap.apply(limited(o, p.maxReceiveBytes)),
                        p.source.environment().strictNodemap());
                if (p.sourceHooks) {
                    SourceHooks.outgoing(p.source, null, "pull", missing.get(0), new io.github.search5.hg4j.internal.hooks.HookLog(), p.cancelled);
                }
            }
            ApplyJob job = new ApplyJob(p.target, staged);
            // Mercurial's transaction name is "pull", a newline, and the source URL (HG_TXNNAME)
            job.txnName = "pull".equals(p.txnName) && p.hookUrl != null && p.hookUrl.startsWith("file:")
                    ? "pull\nfile://" + p.hookUrl.substring("file:".length()) : p.txnName;
            job.hookSource = p.hookSource;
            job.hookUrl = p.hookUrl;
            if (p.hookUrl != null && p.hookUrl.startsWith("file:")) {
                job.sourceKey = io.github.search5.hg4j.internal.exchange.apply.SourceAlias.localKey(java.nio.file.Path.of(p.hookUrl.substring("file:".length())));
            }
            job.undoLines = p.undoLines;
            job.hooks = p.hooks;
            job.lockWaitMillis = p.lockWaitMillis;
            job.cancelled = p.cancelled;
            job.placements = p.placements;
            job.verifyContent = p.verifyReceived;
            if (p.secret) {
                job.phaseMode = ApplyJob.PhaseMode.SECRET;
                job.applyRemoteBookmarks = false;
            } else {
                job.phaseMode = ApplyJob.PhaseMode.PULL;
                boolean publishing;
                try {
                    publishing = p.source.config().getBoolean("phases", "publish", true);
                } catch (io.github.search5.hg4j.errors.HgRepositoryException e) {
                    throw new TxnException(HgErrorKind.CONFIG, "invalid phases.publish setting in the source", null, e);
                }
                byte[] phases = sst.phases();
                job.remote = new ApplyJob.RemotePhases(publishing, node -> {
                    int r = scl.find(node);
                    return r < 0 || !sst.isServed(r) ? -1 : (int) phases[r];
                });
                job.pullRange = node -> {
                    int r = scl.find(node);
                    return r >= 0 && want.get(r); // already-held changesets change only within the requested ancestor range
                };
                job.applyRemoteBookmarks = true;
                job.remoteBookmarks = servedMarks;
                job.importBookmarks = p.importAllBookmarks ? servedMarks.keySet() : Set.copyOf(p.bookmarks);
                job.bookmarkExcluded = p.bookmarkExcluded;
                job.divergeSuffix = p.divergeSuffix;
                job.preSkipped = skipped;
            }
            if (p.fetchObjects) {
                job.objectFetcher = wants -> {
                    try {
                        return ObjectFetch.run(p.target.layout(), wants, false, q, p.source.layout(), p.cancelled);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                };
            }
            return ChangeApplier.apply(job);
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        } finally {
            if (staged != null) {
                Files.deleteIfExists(staged);
            }
        }
    }

    /** Raised when the two repositories share no changeset and {@code force} is not set. Kind {@code UNRELATED}. */
    public static final class UnrelatedException extends TxnException {
        private static final long serialVersionUID = 1L;

        /** Creates the exception. */
        public UnrelatedException() {
            super(HgErrorKind.UNRELATED, "repository is unrelated");
        }
    }

    /** Whether a bookmark name is a diverged name: it contains {@code @} but does not end with it. */
    static boolean divergentName(String name) {
        return name.indexOf('@') >= 0 && !name.endsWith("@");
    }

    private static boolean validName(String name) {
        if (name.isEmpty() || !name.equals(name.strip())) {
            return false;
        }
        return name.indexOf('\n') < 0 && name.indexOf('\r') < 0 && name.indexOf('\0') < 0;
    }

    /** All visible heads of a branch, closed ones included (as observed in Mercurial 7.2); empty if the name is not a branch. */
    private static List<Integer> branchHeads(RepoState sst, Query q, String name) throws IOException {
        var heads = sst.changelog().branchHeads().get(name);
        List<Integer> out = new ArrayList<>();
        if (heads != null) {
            heads.open().stream().filter(q::visible).forEach(out::add);
            heads.closed().stream().filter(q::visible).forEach(out::add);
        }
        return out;
    }

    /** Resolves a revision name within the source's visible scope; the null revision yields nothing to pull. */
    private static List<Integer> lookup(Query q, String name) throws IOException {
        try {
            int rev = q.resolve(name).rev();
            return rev < 0 ? List.of() : List.of(rev);
        } catch (QueryException e) {
            throw new QueryException(HgErrorKind.UNKNOWN, "unknown revision '" + name + "'");
        }
    }
}
