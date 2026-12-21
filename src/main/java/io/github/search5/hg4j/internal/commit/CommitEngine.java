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
package io.github.search5.hg4j.internal.commit;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.changelog.Changelog;
import io.github.search5.hg4j.internal.common.RepoPathRules;
import io.github.search5.hg4j.internal.config.ConfigValues;
import io.github.search5.hg4j.internal.config.Extensions;
import io.github.search5.hg4j.internal.lfs.LargefileDir;
import io.github.search5.hg4j.internal.lfs.LargefileRules;
import io.github.search5.hg4j.internal.lfs.LfsContent;
import io.github.search5.hg4j.internal.lfs.LfsObjectDir;
import io.github.search5.hg4j.internal.lfs.LfsPointer;
import io.github.search5.hg4j.internal.lfs.LfsTrack;
import io.github.search5.hg4j.internal.lfs.ObjectDir;
import io.github.search5.hg4j.internal.lfs.PointerFormatException;
import io.github.search5.hg4j.internal.lfs.Standin;
import io.github.search5.hg4j.internal.revlog.NodeHash;
import io.github.search5.hg4j.internal.store.RequirementsFile;
import io.github.search5.hg4j.spi.ContentFilters;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.format.ChangesetCodec;
import io.github.search5.hg4j.internal.format.ChangesetData;
import io.github.search5.hg4j.internal.format.ExtraEntry;
import io.github.search5.hg4j.internal.format.ManifestCodec;
import io.github.search5.hg4j.internal.format.ManifestEntry;
import io.github.search5.hg4j.internal.hooks.HookResult;
import io.github.search5.hg4j.internal.hooks.HookRunner;
import io.github.search5.hg4j.internal.hooks.HookRuntime;
import io.github.search5.hg4j.internal.query.Bookmarks;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.query.FilelogReads;
import io.github.search5.hg4j.internal.query.GlobalTags;
import io.github.search5.hg4j.internal.query.TagLines;
import io.github.search5.hg4j.internal.revlog.Filelog;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.StoreLocks;
import io.github.search5.hg4j.internal.txn.Transaction;
import io.github.search5.hg4j.internal.txn.TxnHooks;
import io.github.search5.hg4j.internal.write.WriteSupport;
import io.github.search5.hg4j.internal.txn.WriteGuard;
import io.github.search5.hg4j.internal.write.StoreWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * Commits and tags a repository without a working copy.
 *
 * <p>One request is one store transaction. After the store locks are taken the repository state is read again, and the
 * parent and the concurrency expectations are decided against that fresh state. Every refusal is decided before the
 * transaction is opened, so a refused request leaves the repository unchanged.
 *
 * @implNote Order of one request: store locks, parent and concurrency checks, content staging (heap up to a request-wide
 *     budget, then temporary files under {@code .hg}), {@code precommit} hook, LFS and large-file objects (content
 *     addressed, outside the transaction), then the transaction: file revisions, manifest, changelog, phase roots,
 *     bookmarks, {@code pretxncommit} hook, commit point. Staged temporary files are deleted in a {@code finally}
 *     whether the request succeeds or not.
 */
public final class CommitEngine {
    private static final String ZERO = "0".repeat(40);
    private static final Comparator<byte[]> BYTES = Arrays::compareUnsigned;
    private static final byte[] HGTAGS = ".hgtags".getBytes(StandardCharsets.US_ASCII);

    private CommitEngine() {}

    /**
     * Creates one commit.
     *
     * @param repo the open repository
     * @param request the commit request (parent, changes, message, user, date, hooks, cancellation)
     * @return the new changeset and the bookmark moves; {@code alreadyExisted} is set when an identical changeset was already stored
     * @throws IOException on I/O failure; a {@link CommitException} for a refusal decided from the request or the repository
     *     state, and a {@code CANCELLED} error when the request's cancellation check fires
     * @apiNote Blocks while waiting for the store locks (up to the request's lock wait). Nothing is written when the request
     *     is refused or cancelled before the transaction commits; a failure inside the transaction is rolled back.
     */
    public static CommitRequests.Outcome commit(OpenRepo repo, CommitRequests.Commit request) throws IOException {
        return new Run(repo, request).run(null, request);
    }

    /**
     * Creates a tag commit: appends lines to {@code .hgtags} on the parent (or removes tags with the zero node).
     *
     * @param repo the open repository
     * @param request the tag request (names, target, force, remove, message)
     * @return the new changeset; its tag changes list each name with its previous and written node
     * @throws IOException on I/O failure; a {@link CommitException} for refusals such as an invalid or existing tag name,
     *     a missing tag on removal, a secret target, or a parent that is not a branch head
     * @apiNote Runs the {@code pretag} hook for every name before the transaction and fires {@code tag} after
     *     {@code pretxnclose}. The commit message defaults to {@code Added tag ...} or {@code Removed tag ...}.
     */
    public static CommitRequests.Outcome tag(OpenRepo repo, CommitRequests.Tag request) throws IOException {
        return new Run(repo, request).run(request, null);
    }

    /**
     * Creates a signing commit: a changeset whose {@code .hgsigs} is the parent's file with the given lines appended.
     *
     * @param repo the open repository
     * @param request the sign request (lines to append, optional check callback, message)
     * @return the new changeset
     * @throws IOException on I/O failure; a {@link CommitException} with kind {@code SYMLINK} when {@code .hgsigs} is a
     *     symbolic link, or another refusal as for {@link #commit}
     * @apiNote Other rules are those of {@link #commit}; the new revision is not checked for emptiness.
     */
    public static CommitRequests.Outcome sign(OpenRepo repo, CommitRequests.Sign request) throws IOException {
        return new Run(repo, request).runSign(request);
    }

    /**
     * Checks the patterns of a content-filter set.
     *
     * @param filters the filters of a request
     * @throws CommitException with kind {@code USAGE} when a pattern is invalid
     * @apiNote Call it before opening the repository so that a bad pattern is refused without touching the store.
     */
    public static void validateFilters(ContentFilters filters) throws CommitException {
        for (ContentFilters.Rule r : filters.rules()) {
            FilterChain.compile(r.pattern());
        }
    }

    private static String hex(byte[] node) {
        return HexFormat.of().formatHex(node);
    }

    private static CommitException refuse(HgErrorKind kind, String msg) {
        return new CommitException(kind, msg);
    }

    /** Adds the file path to the message of a censored-revision refusal; other kinds pass through unchanged. */
    private static IOException named(RepoFormatException e, byte[] path) {
        if (e.kind() != HgErrorKind.CENSORED) {
            return e;
        }
        return refuse(HgErrorKind.CENSORED, e.getMessage() + " ("
                + io.github.search5.hg4j.internal.common.TextDecoding.decode(path, StandardCharsets.ISO_8859_1) + ")");
    }

    /** Result of planning one changed file; {@code staged} is non-null when a new filelog revision must be written. */
    private record Target(byte[] path, String flag, String node, Stager.@Nullable Staged staged, int p1, byte @Nullable [] copySrc,
            boolean listed, @Nullable LfsPointer pointer, Stager.@Nullable Staged largeSource) {}

    private static final class Run {
        final OpenRepo repo;
        final RepoLayout layout;
        final CommitRequests.Common req;
        RepoState st;
        Revlog cl;
        boolean incl;
        TxnHooks hooks;
        HookRunner runner;
        final List<Stager.Staged> staged = new ArrayList<>();
        /** Bytes of {@link #staged} content held in memory; once over the request-wide budget, later files go to temporary files. */
        private long stagedInMemory;
        private static final long STAGED_MEMORY_BUDGET = 32L << 20;
        private static final int STAGED_SMALL = 512;
        int parentRev;
        String parentHex;
        Changelog changelog;
        boolean lfsOn;
        boolean largeOn;
        /** Kind of this write and the tag target, reported to the application hook context. */
        io.github.search5.hg4j.OperationKind kind = io.github.search5.hg4j.OperationKind.COMMIT;
        @Nullable String tagTargetHex;
        @Nullable LargefileRules largeRules;
        @Nullable FilterChain chain;
        List<Pre> allPre = List.of();
        Set<byte[]> deletedPaths = Set.of();
        Map<byte[], ManifestEntry> parentForResult = Map.of();

        Run(OpenRepo repo, CommitRequests.Common req) {
            this.repo = repo;
            this.layout = repo.layout();
            this.req = req;
            this.incl = req.includeSecret;
        }

        // ------------------------------------------------------------------ hooks
        private void buildHooks() {
            runner = WriteSupport.runner(repo, req.hooks);
            hooks = new TxnHooks(runner, Map.of(), new io.github.search5.hg4j.internal.hooks.HookLog()).forOperation(kind).withCancel(this::cancelRequested);
            runner = hooks.runner();
        }

        private void runRejectable(String type, Map<String, String> env) throws IOException {
            HookResult r = runner.run(type, env, null, new io.github.search5.hg4j.internal.hooks.HookLog());
            if (r.rejected()) {
                throw refuse(HgErrorKind.HOOK, r.message() == null ? type + " hook failed" : r.message());
            }
        }

        // ------------------------------------------------------------------ execution
        /**
         * Runs a commit or tag request under the store locks.
         *
         * @implNote The locks are held for the whole request, including the transaction. {@link WriteGuard} refuses a leftover
         *     transaction or interrupted rollback, using the stale-lock result. Staged files and the filter chain are released in
         *     {@code finally}.
         */
        CommitRequests.Outcome run(CommitRequests.@Nullable Tag tagReq, CommitRequests.@Nullable Commit commitReq) throws IOException {
            if (tagReq != null) {
                kind = io.github.search5.hg4j.OperationKind.TAG;
            }
            buildHooks();
            try (StoreLocks locks = StoreLocks.acquire(layout, req.lockWaitMillis, hooks)) {
                WriteGuard.check(layout, locks.brokeStale());
                st = RepoState.of(repo);
                cl = st.revlog();
                changelog = st.changelog();
                try {
                    return tagReq != null ? doTag(tagReq) : doCommit(commitReq);
                } finally {
                    for (Stager.Staged s : staged) {
                        s.delete();
                    }
                    if (chain != null) {
                        chain.close();
                    }
                }
            }
        }

        /**
         * Runs a sign request; the same lock and cleanup sequence as {@link #run}, without a filter chain.
         */
        CommitRequests.Outcome runSign(CommitRequests.Sign sign) throws IOException {
            kind = io.github.search5.hg4j.OperationKind.SIGN;
            buildHooks();
            try (StoreLocks locks = StoreLocks.acquire(layout, req.lockWaitMillis, hooks)) {
                WriteGuard.check(layout, locks.brokeStale());
                st = RepoState.of(repo);
                cl = st.revlog();
                changelog = st.changelog();
                try {
                    return doSign(sign);
                } finally {
                    for (Stager.Staged s : staged) {
                        s.delete();
                    }
                }
            }
        }

        private static final byte[] SIGS = ".hgsigs".getBytes(StandardCharsets.US_ASCII);

        private CommitRequests.Outcome doSign(CommitRequests.Sign r) throws IOException {
            resolveParentAndConcurrency();
            checkUserMessageDate();
            int phase = newPhase();
            if (r.check != null) {
                r.check.check(st, incl, phase);
            }
            ManifestEntry pe = parentManifest().get(SIGS);
            if (pe != null && pe.flag().equals("l")) {
                throw refuse(HgErrorKind.SYMLINK, ".hgsigs is a symbolic link");
            }
            java.io.ByteArrayOutputStream added = new java.io.ByteArrayOutputStream();
            for (byte[] l : r.lines) {
                added.writeBytes(l);
            }
            Plan plan = appendPlan(SIGS, pe, added.toByteArray());
            String branch = branchOfParent();
            List<ExtraEntry> extra = branch.equals("default") ? List.of()
                    : List.of(new ExtraEntry("branch".getBytes(StandardCharsets.US_ASCII), branch.getBytes(StandardCharsets.UTF_8)));
            return land(plan, extra, r.message == null ? new byte[0] : r.message, phase, List.of(), null);
        }


        /**
         * Plans a revision that is the parent's {@code path} content with {@code added} appended.
         *
         * @implNote The parent content is never gathered on the heap: one pass over it finds the last byte (to decide whether a
         *     newline must be inserted first), and the new content is produced by streaming the parent again. The parent is
         *     read like {@code cat}: LFS revisions give the object content, and censored revisions are refused with the path.
         */
        private Plan appendPlan(byte[] path, @Nullable ManifestEntry pe, byte[] added) throws IOException {
            Filelog fl = null;
            int fr = -1;
            boolean needNewline = false;
            if (pe != null) {
                fl = st.filelog(path);
                fr = fl.revlog().find(parseHex(pe.node()));
                int[] last = {-1};
                java.io.OutputStream tail = new java.io.OutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        write(new byte[] {(byte) b}, 0, 1);
                    }

                    @Override
                    public void write(byte[] b, int off, int len) throws IOException {
                        if (len > 0) {
                            last[0] = b[off + len - 1] & 0xff;
                        }
                        checkCancelledEvery(len);
                    }
                };
                try {
                    FilelogReads.copy(st, fl, fr, path, tail);
                } catch (RepoFormatException e) {
                    throw named(e, path);
                }
                needNewline = last[0] >= 0 && last[0] != '\n';
            }
            byte[] addedBytes = needNewline ? java.util.Arrays.copyOf(new byte[] {'\n'}, 1 + added.length) : added;
            if (needNewline) {
                System.arraycopy(added, 0, addedBytes, 1, added.length);
            }
            Filelog parentLog = fl;
            int parentRev = fr;
            io.github.search5.hg4j.FileContent newContent = () -> {
                java.io.InputStream tailStream = new java.io.ByteArrayInputStream(addedBytes);
                if (parentLog == null) {
                    return tailStream;
                }
                return new java.io.SequenceInputStream(new io.github.search5.hg4j.internal.sig.ProducedStream(out -> FilelogReads
                        .copy(st, parentLog, parentRev, path, new CancelCheckingOut(out))), tailStream);
            };
            return plan(List.of(new CommitRequests.Change.Put(path, newContent, '-')));
        }

        private long sinceCancelCheck;

        /** Wraps an input so that every read reports its byte count to the cancellation check. */
        private java.io.InputStream cancelIn(java.io.InputStream in) {
            return new java.io.FilterInputStream(in) {
                @Override
                public int read() throws IOException {
                    int b = super.read();
                    if (b >= 0) {
                        checkCancelledEvery(1);
                    }
                    return b;
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    int n = super.read(b, off, len);
                    if (n > 0) {
                        checkCancelledEvery(n);
                    }
                    return n;
                }
            };
        }

        /** Asks for cancellation about every MiB of streamed bytes, so that large inputs stay cancellable. */
        private void checkCancelledEvery(long bytes) throws IOException {
            sinceCancelCheck += bytes;
            if (sinceCancelCheck >= (1 << 20)) {
                sinceCancelCheck = 0;
                checkCancelled();
            }
        }

        /** Passes bytes through and reports their count to the cancellation check. */
        private final class CancelCheckingOut extends OutputStream {
            private final OutputStream out;

            CancelCheckingOut(OutputStream out) {
                this.out = out;
            }

            @Override
            public void write(int b) throws IOException {
                out.write(b);
                checkCancelledEvery(1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                out.write(b, off, len);
                checkCancelledEvery(len);
            }
        }

        // ------------------------------------------------------------------ parent and concurrency
        private boolean visible(int rev) {
            return st.isVisibleSecretAxis(rev, incl);
        }

        private int checkedRev(int rev) throws IOException {
            return checkedRev(rev, rev < 0 || rev >= cl.count() ? "" : HexFormat.of().formatHex(cl.node(rev)));
        }

        /** {@code given} is the revision text the caller supplied; it is echoed in the error text. */
        private int checkedRev(int rev, String given) throws IOException {
            if (rev < 0 || rev >= cl.count()) {
                throw refuse(HgErrorKind.UNKNOWN, "unknown revision");
            }
            if (st.isHidden(rev)) {
                throw refuse(HgErrorKind.HIDDEN, io.github.search5.hg4j.internal.query.HiddenText.message(st, rev, given, incl));
            }
            if (!visible(rev)) {
                throw refuse(HgErrorKind.UNKNOWN, "unknown revision");
            }
            return rev;
        }

        private List<Bookmarks.Entry> bookmarks() {
            return st.bookmarks();
        }

        /**
         * Resolves the requested parent to a revision number ({@code -1} for the null revision).
         *
         * @implNote Hidden revisions raise {@code HIDDEN}; revisions that are not visible in the chosen view (secret ones when
         *     secret is excluded) raise {@code UNKNOWN}, like a revision that does not exist.
         */
        private int resolveParent(CommitRequests.Parent p) throws IOException {
            if (p instanceof CommitRequests.Parent.None) {
                if (req.bookmark == null) {
                    throw refuse(HgErrorKind.UNKNOWN, "no parent");
                }
                return bookmarkTarget(req.bookmark);
            }
            if (p instanceof CommitRequests.Parent.Null) {
                return -1;
            }
            if (p instanceof CommitRequests.Parent.Node n) {
                byte[] node = n.hex().length() == 40 ? parseHex(n.hex()) : null;
                int r = node == null ? -1 : cl.find(node);
                return checkedRev(r, n.hex());
            }
            if (p instanceof CommitRequests.Parent.Rev r) {
                return checkedRev(r.number() < 0 || r.number() >= cl.count() ? -1 : (int) r.number(), Long.toString(r.number()));
            }
            if (p instanceof CommitRequests.Parent.Bookmark b) {
                return bookmarkTarget(b.name());
            }
            return branchTip(((CommitRequests.Parent.Branch) p).name());
        }

        private static byte @Nullable [] parseHex(String h) {
            try {
                return HexFormat.of().parseHex(h);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }

        private int bookmarkTarget(byte[] name) throws IOException {
            for (Bookmarks.Entry e : bookmarks()) {
                if (Arrays.equals(e.name(), name)) {
                    return checkedRev(cl.find(e.node()));
                }
            }
            throw refuse(HgErrorKind.UNKNOWN, "unknown bookmark");
        }

        /** Open and closed heads of one branch in the default (or secret-inclusive) view. */
        private record BranchHeads(List<Integer> open, List<Integer> closed) {}

        private Map<String, BranchHeads> branchHeads;

        /**
         * Computes the heads of every branch, ascending by revision number; the result is cached for the request.
         *
         * @implNote A revision is a candidate for its branch and removes its parents from that set; ancestors that remain are
         *     then dropped by {@link #removeAncestors}. This makes a head of a branch also a branch head when its only child is
         *     on another branch.
         */
        private Map<String, BranchHeads> branchHeads() throws IOException {
            if (branchHeads != null) {
                return branchHeads;
            }
            Map<String, TreeSet<Integer>> cand = new TreeMap<>();
            Set<Integer> closedRevs = new java.util.HashSet<>();
            for (int r : st.visibleRevsSecretAxis(incl)) {
                ChangesetData d = changelog.read(r);
                TreeSet<Integer> set = cand.computeIfAbsent(Changelog.branchOf(d), k -> new TreeSet<>());
                set.remove(cl.p1(r));
                set.remove(cl.p2(r));
                set.add(r);
                if (Changelog.closes(d)) {
                    closedRevs.add(r);
                }
            }
            Map<String, BranchHeads> out = new TreeMap<>();
            for (Map.Entry<String, TreeSet<Integer>> e : cand.entrySet()) {
                TreeSet<Integer> set = e.getValue();
                removeAncestors(set);
                List<Integer> open = new ArrayList<>();
                List<Integer> closed = new ArrayList<>();
                for (int r : set) {
                    (closedRevs.contains(r) ? closed : open).add(r);
                }
                out.put(e.getKey(), new BranchHeads(open, closed));
            }
            branchHeads = out;
            return out;
        }

        /**
         * Removes from {@code cand} every revision that is an ancestor of another candidate.
         *
         * @implNote One backward sweep from the highest candidate down to the lowest, tracking reachability in a bit set.
         */
        private void removeAncestors(TreeSet<Integer> cand) {
            if (cand.size() < 2) {
                return;
            }
            int min = cand.first();
            BitSet reach = new BitSet();
            for (int r = cand.last(); r >= min; r--) {
                boolean isCand = cand.contains(r);
                boolean anc = reach.get(r);
                if (isCand && anc) {
                    cand.remove(r);
                }
                if (isCand || anc) {
                    for (int p : new int[] {cl.p1(r), cl.p2(r)}) {
                        if (p >= min) {
                            reach.set(p);
                        }
                    }
                }
            }
        }

        /**
         * Returns the tip of a branch: the newest open head, else the newest closed head.
         *
         * @throws CommitException {@code UNKNOWN} when the branch does not exist (an empty repository accepts {@code default})
         */
        private int branchTip(byte[] nameBytes) throws IOException {
            String name = new String(nameBytes, StandardCharsets.UTF_8);
            BranchHeads h = branchHeads().get(name);
            if (h == null) {
                if (name.equals("default") && cl.count() == 0) {
                    return -1;
                }
                throw refuse(HgErrorKind.UNKNOWN, "unknown branch");
            }
            if (!h.open().isEmpty()) {
                return h.open().get(h.open().size() - 1);
            }
            return h.closed().get(h.closed().size() - 1);
        }

        private String branchOfParent() throws IOException {
            return parentRev < 0 ? "default" : Changelog.branchOf(changelog.read(parentRev));
        }

        /**
         * Compares the expected parent of the request with the real one.
         *
         * @throws CommitException {@code CONCURRENT} when they differ
         */
        private void concurrency() throws IOException {
            if (req.expectedParentHex != null) {
                String want = req.expectedParentHex.equals(ZERO) ? ZERO : req.expectedParentHex;
                if (!want.equals(parentHex)) {
                    throw refuse(HgErrorKind.CONCURRENT, "the parent changed");
                }
            }
        }

        private Bookmarks.@Nullable Entry bookmarkEntry(byte[] name) {
            for (Bookmarks.Entry e : bookmarks()) {
                if (Arrays.equals(e.name(), name)) {
                    return e;
                }
            }
            return null;
        }

        private boolean bookmarkExists;

        /**
         * Checks the bookmark expectations of the request against the current bookmark state.
         *
         * @throws CommitException {@code CONCURRENT} when the bookmark moved, exists although it must be absent, or is gone,
         *     or does not point to the parent; {@code BOOKMARK} when an unchecked request names a bookmark that does not exist
         */
        private void bookmarkConcurrency() throws IOException {
            if (req.bookmark == null) {
                return;
            }
            Bookmarks.Entry e = bookmarkEntry(req.bookmark);
            bookmarkExists = e != null;
            if (e != null) {
                if (!hex(e.node()).equals(parentHex)) {
                    throw refuse(HgErrorKind.CONCURRENT, "the bookmark does not point to the parent");
                }
                if (req.expectedBookmark instanceof CommitRequests.BookmarkExpectation.Absent) {
                    throw refuse(HgErrorKind.CONCURRENT, "the bookmark already exists");
                }
                if (req.expectedBookmark instanceof CommitRequests.BookmarkExpectation.At at && !at.hex().equals(hex(e.node()))) {
                    throw refuse(HgErrorKind.CONCURRENT, "the bookmark moved");
                }
            } else if (req.expectedBookmark instanceof CommitRequests.BookmarkExpectation.At) {
                throw refuse(HgErrorKind.CONCURRENT, "the bookmark is gone");
            } else if (req.expectedBookmark instanceof CommitRequests.BookmarkExpectation.Unchecked) {
                throw refuse(HgErrorKind.BOOKMARK, "the bookmark does not exist");
            }
        }

        private void checkBookmarkName() throws IOException {
            if (req.bookmark == null || bookmarkExists) {
                return;
            }
            // the name rules are shared with the local bookmark operation
            try {
                io.github.search5.hg4j.internal.write.BookmarkWriter.checkName(req.bookmark, branchHeads().keySet());
            } catch (io.github.search5.hg4j.internal.txn.TxnException e) {
                throw refuse(HgErrorKind.BOOKMARK, e.getMessage());
            }
        }

        private void resolveParentAndConcurrency() throws IOException {
            parentRev = resolveParent(req.parent);
            parentHex = parentRev < 0 ? ZERO : hex(cl.node(parentRev));
            concurrency();
            bookmarkConcurrency();
            checkBookmarkName();
        }

        // ------------------------------------------------------------------ common input checks and phase
        private void checkUserMessageDate() throws IOException {
            byte[] user = io.github.search5.hg4j.internal.common.Whitespace.trim(req.user);
            if (user.length == 0) {
                throw refuse(HgErrorKind.USER, "empty username");
            }
            for (byte b : user) {
                if (b == '\n') {
                    throw refuse(HgErrorKind.USER, "username contains a newline");
                }
            }
            try {
                io.github.search5.hg4j.internal.common.HgDates.checkStored(req.time, req.tz);
            } catch (IllegalArgumentException e) {
                throw refuse(HgErrorKind.DATE, e.getMessage());
            }
        }

        private void checkMessage(byte @Nullable [] message) throws CommitException {
            if (message == null || io.github.search5.hg4j.internal.common.Whitespace.trim(message).length == 0) {
                throw refuse(HgErrorKind.MESSAGE, "empty commit message");
            }
        }

        private static int phaseNumber(String s) throws CommitException {
            return switch (s) {
                case "public", "0" -> 0;
                case "draft", "1" -> 1;
                case "secret", "2" -> 2;
                default -> throw refuse(HgErrorKind.CONFIG, "phases.new-commit: not a valid phase name ('" + s + "')");
            };
        }

        /**
         * Phase of the new changeset: the requested or configured {@code phases.new-commit} (default draft), but never lower than
         * the phase of the parent.
         *
         * @throws CommitException {@code CONFIG} for an unknown phase name
         */
        private int newPhase() throws CommitException {
            String want = req.phase != null ? req.phase : repo.config().get("phases", "new-commit");
            int base = want == null ? 1 : phaseNumber(want);
            int parent = parentRev < 0 ? 0 : st.phases()[parentRev];
            return Math.max(base, parent);
        }

        // ------------------------------------------------------------------ commit
        /**
         * Validates a commit request and lands it.
         *
         * @implNote Checks run in this order: parent and concurrency, user, message and date, extra keys, branch name and
         *     existing-branch collision, closing a branch head, then the file plan. An empty change is refused with
         *     {@code NOCHANGE} unless the branch changes, the head is closed, or empty commits are allowed by the request or
         *     {@code ui.allowemptycommit}.
         */
        private CommitRequests.Outcome doCommit(CommitRequests.Commit r) throws IOException {
            resolveParentAndConcurrency();
            checkUserMessageDate();
            checkMessage(r.message);
            int phase = newPhase();
            // extra, branch
            for (CommitRequests.ExtraItem x : r.extra) {
                if (!x.acceptable()) {
                    throw refuse(HgErrorKind.EXTRA, "invalid extra key");
                }
            }
            String parentBranch = branchOfParent();
            String branch = parentBranch;
            if (r.branch != null) {
                branch = checkBranchName(r.branch);
                if (!branch.equals(parentBranch) && !r.forceBranch && branchHeads().containsKey(branch)) {
                    throw refuse(HgErrorKind.BRANCH, "a branch of the same name already exists");
                }
            }
            if (r.close) {
                BranchHeads h = branchHeads().get(branch);
                boolean head = h != null && parentRev >= 0 && (h.open().contains(parentRev) || h.closed().contains(parentRev));
                if (!head) {
                    throw refuse(HgErrorKind.CLOSEHEAD, "can only close branch heads");
                }
            }
            Plan plan = plan(r, r.changes);
            if (r.close && plan.listed.isEmpty() && parentRev >= 0 && Changelog.closes(changelog.read(parentRev))) {
                throw refuse(HgErrorKind.CLOSEHEAD, "current revision is already a branch closing head");
            }
            boolean allowEmpty = r.allowEmpty || allowEmptyConfig();
            if (plan.listed.isEmpty() && branch.equals(parentBranch) && !r.close && !allowEmpty) {
                throw refuse(HgErrorKind.NOCHANGE, "nothing changed");
            }
            List<ExtraEntry> extra = new ArrayList<>();
            if (!branch.equals("default")) {
                extra.add(new ExtraEntry("branch".getBytes(StandardCharsets.US_ASCII), branch.getBytes(StandardCharsets.UTF_8)));
            }
            if (r.close) {
                extra.add(new ExtraEntry("close".getBytes(StandardCharsets.US_ASCII), "1".getBytes(StandardCharsets.US_ASCII)));
            }
            for (CommitRequests.ExtraItem x : r.extra) {
                extra.add(new ExtraEntry(x.key(), x.value()));
            }
            return land(plan, extra, r.message, phase, List.of(), null);
        }

        private boolean allowEmptyConfig() {
            try {
                return repo.config().getBoolean("ui", "allowemptycommit", false);
            } catch (io.github.search5.hg4j.errors.HgRepositoryException e) {
                return false;
            }
        }

        private static String checkBranchName(byte[] raw) throws CommitException {
            byte[] n = io.github.search5.hg4j.internal.common.Whitespace.trim(raw);
            String s = new String(n, StandardCharsets.UTF_8);
            boolean bad = n.length == 0 || s.equals("tip") || s.equals("null") || s.equals(".") || s.matches("[+-]?[0-9]+");
            for (byte b : n) {
                bad |= b == ':' || b == '\n' || b == '\r' || b == 0;
            }
            if (bad) {
                throw refuse(HgErrorKind.BRANCH, "invalid branch name");
            }
            return s;
        }

        // ------------------------------------------------------------------ file change plan
        private record Plan(Map<byte[], ManifestEntry> result, Map<byte[], Target> targets, TreeSet<byte[]> listed, Set<byte[]> deleted) {}

        /**
         * Reads the parent revision's manifest into a path-sorted map (empty for the null revision).
         */
        private Map<byte[], ManifestEntry> parentManifest() throws IOException {
            Map<byte[], ManifestEntry> m = new TreeMap<>(BYTES);
            if (parentRev >= 0) {
                ChangesetData d = changelog.read(parentRev);
                Revlog mr = st.manifestRevlog();
                int mrev = mr.find(parseHex(d.manifest()));
                if (mrev >= 0) {
                    for (ManifestEntry e : ManifestCodec.parse(mr.rawText(mrev))) {
                        m.put(e.path(), e);
                    }
                }
            }
            return m;
        }

        /**
         * Upper bound, in bytes, on the length of a newly created path.
         *
         * @implNote Mercurial 7.2 still reads a repository with a 5100-byte path but fails with {@code ValueError: string too long}
         *     from 5500 bytes. The Linux path limit of 4096 is stricter and widely used, so it is the limit here.
         */
        static final int MAX_PATH_BYTES = 4096;

        private static boolean pathOk(byte[] p) {
            if (p.length > MAX_PATH_BYTES || !RepoPathRules.isValidPath(p)) {
                return false;
            }
            for (byte b : p) {
                if (b >= 0 && b < 0x20 || b == 0x7f) {
                    return false;
                }
            }
            return !RepoPathRules.isSubrepoReserved(p);
        }

        private Plan plan(List<CommitRequests.Change> changes) throws IOException {
            return plan(null, changes);
        }

        /**
         * Turns the change list into the new manifest, the files listed in the changeset and the file revisions to write.
         *
         * @implNote Steps: resolve text paths against the parent, validate sources and targets (same source and destination,
         *     two changes to one path, delete plus write), apply content filters, stage every input once, decide per file
         *     whether a new revision is needed, then check that no file and folder share a name. Stored data is unchanged here;
         *     only staging files are created.
         */
        private Plan plan(CommitRequests.@Nullable Commit commitReq, List<CommitRequests.Change> changes) throws IOException {
            Map<byte[], ManifestEntry> parent = parentManifest();
            changes = resolveTextPaths(parent, changes);
            Map<byte[], ManifestEntry> result = new TreeMap<>(BYTES);
            result.putAll(parent);
            lfsOn = extensionOrRequirement("lfs");
            largeOn = extensionOrRequirement("largefiles");
            Set<byte[]> deleted = new TreeSet<>(BYTES);
            Set<byte[]> targetPaths = new TreeSet<>(BYTES);
            Set<byte[]> logicalDeleted = new TreeSet<>(BYTES);
            for (CommitRequests.Change c : changes) {
                byte[] to = null;
                if (c instanceof CommitRequests.Change.Put p) {
                    to = p.path();
                } else if (c instanceof CommitRequests.Change.Rename m) {
                    to = m.to();
                    needSource(parent, m.from());
                    if (Arrays.equals(m.from(), to)) {
                        throw refuse(HgErrorKind.PATH, "the source and the destination are the same");
                    }
                    deleted.add(manifestPath(parent, m.from()));
                    logicalDeleted.add(m.from());
                } else if (c instanceof CommitRequests.Change.Copy m) {
                    to = m.to();
                    needSource(parent, m.from());
                    if (Arrays.equals(m.from(), to)) {
                        throw refuse(HgErrorKind.PATH, "the source and the destination are the same");
                    }
                } else if (c instanceof CommitRequests.Change.Delete d) {
                    needSource(parent, d.path());
                    deleted.add(manifestPath(parent, d.path()));
                    logicalDeleted.add(d.path());
                }
                if (to != null) {
                    if (!pathOk(to)) {
                        throw refuse(HgErrorKind.PATH, "invalid path");
                    }
                    if (!targetPaths.add(to)) {
                        throw refuse(HgErrorKind.CONFLICT, "a path is the target of two changes");
                    }
                }
            }
            for (CommitRequests.Change c : changes) {
                if (c instanceof CommitRequests.Change.Delete d && targetPaths.contains(d.path())) {
                    throw refuse(HgErrorKind.CONFLICT, "a path is deleted and written");
                }
            }
            for (byte[] d : deleted) {
                result.remove(d);
            }
            // content filters apply only when the request enables them, and only to input being turned into stored form
            ContentFilters filters = commitReq == null ? null : commitReq.filters;
            if (filters != null && (filters.builtinEol() || !filters.rules().isEmpty())) {
                EolRules eol = filters.builtinEol() ? eolRules(parent, changes, logicalDeleted) : null;
                chain = new FilterChain(filters, eol != null && !eol.isEmpty() ? eol : null, layout.hgDir());
            }
            if (largeOn && layout.has("largefiles")) {
                largeRules = largeRules();
            }
            List<Pre> pres = new ArrayList<>();
            for (CommitRequests.Change c : changes) {
                switch (c) {
                    case CommitRequests.Change.Put p -> pres.add(prePut(parent, p));
                    case CommitRequests.Change.Rename m -> pres.add(preCopy(parent, m.from(), m.to(), m.content(), m.mode()));
                    case CommitRequests.Change.Copy m -> pres.add(preCopy(parent, m.from(), m.to(), m.content(), m.mode()));
                    case CommitRequests.Change.Delete d -> {
                    }
                }
            }
            allPre = pres;
            this.deletedPaths = deleted;
            this.parentForResult = parent;
            Map<byte[], Target> targets = new TreeMap<>(BYTES);
            TreeSet<byte[]> listed = new TreeSet<>(BYTES);
            listed.addAll(deleted);
            // a path moved away and put back follows the put: it is not listed when content and flag equal the parent's
            for (Pre p : pres) {
                listed.remove(p.path());
            }
            for (Pre p : pres) {
                Target t = decide(p);
                targets.put(t.path(), t);
                result.put(t.path(), new ManifestEntry(t.path(), t.node(), t.flag()));
                if (t.listed()) {
                    listed.add(t.path());
                }
            }
            for (byte[] p : targets.keySet()) {
                checkTree(result, p);
                if (Standin.isStandinPath(p) && result.containsKey(Standin.largePath(p))) {
                    throw refuse(HgErrorKind.CONFLICT, "a large file and a normal file share a name");
                }
            }
            return new Plan(result, targets, listed, deleted);
        }

        // ------------------------------------------------------------------ LFS, largefiles and filter inputs
        private boolean extensionOrRequirement(String name) {
            return Extensions.isOn(name, repo.requirements(), repo.config().toConfigSet());
        }

        private @Nullable LargefileRules largeRules() throws IOException {
            List<String> patterns = repo.config().getList("largefiles", "patterns");
            double min = 10;
            String raw = repo.config().get("largefiles", "minsize");
            if (raw != null) {
                try {
                    min = LargefileRules.parseMinSize(raw);
                } catch (IllegalArgumentException e) {
                    throw refuse(HgErrorKind.CONFIG, e.getMessage());
                }
            }
            try {
                return LargefileRules.of(patterns, min);
            } catch (io.github.search5.hg4j.internal.common.HgInputException e) {
                throw refuse(HgErrorKind.CONFIG, "invalid largefiles.patterns: " + e.getMessage());
            }
        }

        /**
         * Chooses the stored bytes of paths given as text: the UTF-8 form if the parent manifest has it, else the ISO-8859-1 form
         * if the parent has that (so changing an existing file keeps the bytes found), else UTF-8 for a new path.
         */
        private List<CommitRequests.Change> resolveTextPaths(Map<byte[], ManifestEntry> parent, List<CommitRequests.Change> changes) {
            boolean any = false;
            for (CommitRequests.Change c : changes) {
                any |= c instanceof CommitRequests.Change.Put p && p.alt() != null || c instanceof CommitRequests.Change.Delete d && d.alt() != null
                        || c instanceof CommitRequests.Change.Rename m && (m.altFrom() != null || m.altTo() != null)
                        || c instanceof CommitRequests.Change.Copy m && (m.altFrom() != null || m.altTo() != null);
            }
            if (!any) {
                return changes;
            }
            List<CommitRequests.Change> out = new ArrayList<>(changes.size());
            for (CommitRequests.Change c : changes) {
                out.add(switch (c) {
                    case CommitRequests.Change.Put p -> new CommitRequests.Change.Put(existing(parent, p.path(), p.alt()), p.content(), p.mode());
                    case CommitRequests.Change.Delete d -> new CommitRequests.Change.Delete(existing(parent, d.path(), d.alt()));
                    case CommitRequests.Change.Rename m -> new CommitRequests.Change.Rename(existing(parent, m.from(), m.altFrom()),
                            existing(parent, m.to(), m.altTo()), m.content(), m.mode());
                    case CommitRequests.Change.Copy m -> new CommitRequests.Change.Copy(existing(parent, m.from(), m.altFrom()),
                            existing(parent, m.to(), m.altTo()), m.content(), m.mode());
                });
            }
            return out;
        }

        private byte[] existing(Map<byte[], ManifestEntry> parent, byte[] utf8, byte @Nullable [] latin1) {
            if (latin1 == null || has(parent, utf8) || !has(parent, latin1)) {
                return utf8;
            }
            return latin1;
        }

        private boolean has(Map<byte[], ManifestEntry> parent, byte[] path) {
            return parent.containsKey(path) || extensionOrRequirement("largefiles") && parent.containsKey(Standin.standinPath(path));
        }

        /** Manifest path of a logical path: the plain file if the parent has it, else its largefile standin. */
        private byte[] manifestPath(Map<byte[], ManifestEntry> parent, byte[] path) {
            if (!parent.containsKey(path) && largeOn && parent.containsKey(Standin.standinPath(path))) {
                return Standin.standinPath(path);
            }
            return path;
        }

        private static final long HGEOL_LIMIT = 8L << 20;

        /** The {@code .hgeol} rules of the tree being built (empty if none): the file written by this request, else the parent's. Reads unfiltered input. */
        private EolRules eolRules(Map<byte[], ManifestEntry> parent, List<CommitRequests.Change> changes, Set<byte[]> logicalDeleted)
                throws IOException {
            byte[] name = ".hgeol".getBytes(StandardCharsets.US_ASCII);
            byte[] text = null;
            boolean found = false;
            for (CommitRequests.Change c : changes) {
                io.github.search5.hg4j.FileContent fc = null;
                byte[] src = null;
                if (c instanceof CommitRequests.Change.Put p && Arrays.equals(p.path(), name)) {
                    fc = p.content();
                    found = true;
                } else if (c instanceof CommitRequests.Change.Rename m && Arrays.equals(m.to(), name)) {
                    fc = m.content();
                    src = m.from();
                    found = true;
                } else if (c instanceof CommitRequests.Change.Copy m && Arrays.equals(m.to(), name)) {
                    fc = m.content();
                    src = m.from();
                    found = true;
                }
                if (found) {
                    if (fc != null) {
                        try (java.io.InputStream in = fc.open()) {
                            text = in.readNBytes((int) HGEOL_LIMIT + 1);
                        }
                        // the input may be readable only once, so the stored-form step reuses the bytes read here
                        eolSource = fc;
                        eolBytes = text;
                    } else {
                        text = readParentFile(parent, src);
                    }
                    break;
                }
            }
            if (!found && !logicalDeleted.contains(name) && parent.containsKey(name)) {
                text = readParentFile(parent, name);
            }
            if (text != null && text.length > HGEOL_LIMIT) {
                throw refuse(HgErrorKind.CONFIG, ".hgeol is too large");
            }
            String only = repo.config().get("eol", "only-consistent");
            String fix = repo.config().get("eol", "fix-trailing-newline");
            try {
                return EolRules.parse(text, only, fix);
            } catch (io.github.search5.hg4j.internal.common.HgInputException e) {
                throw refuse(HgErrorKind.CONFIG, "invalid pattern in .hgeol: " + e.getMessage());
            }
        }

        /** Whole content of a parent file; for small settings files, limited to {@link #HGEOL_LIMIT}. */
        private byte[] readParentFile(Map<byte[], ManifestEntry> parent, byte[] logical) throws IOException {
            byte[] mp = manifestPath(parent, logical);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            parentContent(mp, parent.get(mp), new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    write(new byte[] {(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    if (out.size() + (long) len > HGEOL_LIMIT) {
                        throw refuse(HgErrorKind.CONFIG, "a settings file is too large");
                    }
                    out.write(b, off, len);
                }
            });
            return out.toByteArray();
        }

        /** Streams a parent file revision. LFS revisions give the object content and are refused with {@code LFS_MISSING} when the object is absent. */
        private void parentContent(byte[] manifestPath, ManifestEntry e, OutputStream out) throws IOException {
            Filelog fl = st.filelog(manifestPath);
            int rev = fl.revlog().find(parseHex(e.node()));
            if ((fl.revlog().flags(rev) & Revlog.FLAG_EXTSTORED) != 0) {
                LfsPointer ptr;
                try {
                    ptr = LfsPointer.parse(fl.content(rev));
                } catch (PointerFormatException ex) {
                    throw refuse(HgErrorKind.CORRUPT, "an LFS pointer cannot be read: " + io.github.search5.hg4j.internal.common.TextDecoding.decode(manifestPath, java.nio.charset.StandardCharsets.ISO_8859_1));
                }
                LfsObjectDir dir = LfsObjectDir.of(layout);
                if (!Files.isRegularFile(dir.path(ptr.oid()))) {
                    throw refuse(HgErrorKind.LFS_MISSING, "lfs object is missing: " + ptr.oid() + " ("
                            + io.github.search5.hg4j.internal.common.TextDecoding.decode(manifestPath, java.nio.charset.StandardCharsets.ISO_8859_1) + ")");
                }
                try (java.io.InputStream in = LfsContent.open(dir, ptr.oid(), ptr.size())) {
                    in.transferTo(out);
                }
            } else {
                try {
                    fl.content(rev, out);
                } catch (RepoFormatException ex) {
                    throw named(ex, manifestPath);
                }
            }
        }

        private io.github.search5.hg4j.@Nullable FileContent eolSource;
        private byte @Nullable [] eolBytes;

        /** Passes input through the content filters when the request enabled them. */
        private io.github.search5.hg4j.FileContent filtered(byte[] logical, io.github.search5.hg4j.FileContent given) throws IOException {
            io.github.search5.hg4j.FileContent in = given == eolSource && eolBytes != null
                    ? io.github.search5.hg4j.FileContent.of(eolBytes) : given;
            return chain != null && chain.touches(logical) ? chain.apply(logical, in) : in;
        }

        /** First-stage result of collecting an input, before the storage form is decided. */
        private record Pre(byte[] logical, byte[] path, @Nullable ManifestEntry parentEntry, boolean isCopy, byte @Nullable [] copySrc,
                @Nullable ManifestEntry srcEntry, Stager.Staged sd, char mode, boolean largeContent, boolean parentContent) {}

        private Stager newStager(List<ExtraEntry> meta, long maxLength) {
            return new Stager(layout.hgDir(), meta, maxLength, stagedInMemory < STAGED_MEMORY_BUDGET ? Stager.MEMORY_LIMIT : STAGED_SMALL);
        }

        private void keepStaged(Stager.Staged sd) {
            staged.add(sd);
            byte[] mem = sd.mem();
            stagedInMemory += mem == null ? 0 : mem.length;
        }

        /**
         * Copies an input into a staging buffer, checking cancellation while streaming.
         *
         * @implNote Without LFS or largefiles the size is capped at {@link Stager#MAX_LENGTH}. A failed copy abandons the buffer.
         */
        private Stager.Staged stage(io.github.search5.hg4j.FileContent content, List<ExtraEntry> meta, boolean unlimited) throws IOException {
            Stager s = newStager(meta, unlimited ? Long.MAX_VALUE : Stager.MAX_LENGTH);
            Stager.Staged sd;
            try {
                try (java.io.InputStream in = content.open()) {
                    in.transferTo(new CancelCheckingOut(s));
                }
                sd = s.finish();
            } catch (IOException | RuntimeException e) {
                s.abandon();
                throw e;
            }
            keepStaged(sd);
            return sd;
        }

        private Pre prePut(Map<byte[], ManifestEntry> parent, CommitRequests.Change.Put p) throws IOException {
            byte[] standin = Standin.standinPath(p.path());
            boolean large = largeOn && !parent.containsKey(p.path()) && parent.containsKey(standin);
            io.github.search5.hg4j.FileContent content = filtered(p.path(), p.content());
            boolean unlimited = lfsOn || largeOn;
            Stager.Staged sd = stage(content, List.of(), unlimited);
            if (large) {
                return new Pre(p.path(), standin, parent.get(standin), false, null, null, sd, p.mode(), true, false);
            }
            if (largeRules != null && !parent.containsKey(p.path()) && largeRules.isLarge(p.path(), sd.length() - sd.headerLen())) {
                return new Pre(p.path(), standin, null, false, null, null, sd, p.mode(), true, false);
            }
            return new Pre(p.path(), p.path(), parent.get(p.path()), false, null, null, sd, p.mode(), false, false);
        }

        private Pre preCopy(Map<byte[], ManifestEntry> parent, byte[] from, byte[] to, io.github.search5.hg4j.@Nullable FileContent content,
                char mode) throws IOException {
            byte[] srcPath = manifestPath(parent, from);
            boolean srcLarge = !Arrays.equals(srcPath, from);
            ManifestEntry se = parent.get(srcPath);
            byte[] dest = srcLarge ? Standin.standinPath(to) : to;
            List<ExtraEntry> meta = List.of(new ExtraEntry("copy".getBytes(StandardCharsets.US_ASCII), srcPath),
                    new ExtraEntry("copyrev".getBytes(StandardCharsets.US_ASCII), se.node().getBytes(StandardCharsets.US_ASCII)));
            boolean unlimited = lfsOn || largeOn;
            if (content != null) {
                io.github.search5.hg4j.FileContent fc = filtered(to, content);
                if (srcLarge) {
                    // the new content is a large file: the content becomes an object and the standin carries the copy info
                    return new Pre(to, dest, null, true, srcPath, se, stage(fc, List.of(), true), mode, true, false);
                }
                return new Pre(to, dest, null, true, srcPath, se, stage(fc, meta, unlimited), mode, false, false);
            }
            Stager s = newStager(meta, unlimited ? Long.MAX_VALUE : Stager.MAX_LENGTH);
            Stager.Staged sd;
            try {
                parentContent(srcPath, se, new CancelCheckingOut(s));
                sd = s.finish();
            } catch (IOException | RuntimeException e) {
                s.abandon();
                throw e;
            }
            keepStaged(sd);
            return new Pre(to, dest, null, true, srcPath, se, sd, mode, false, true);
        }

        /** Decides the storage form: large file (standin and object), LFS (pointer and object), or plain. */
        private Target decide(Pre p) throws IOException {
            Stager.Staged sd = p.sd();
            @Nullable LfsPointer pointer = null;
            Stager.@Nullable Staged largeSource = null;
            Stager.Staged text = sd;
            ManifestEntry keep = p.isCopy() ? p.srcEntry() : p.parentEntry();
            String flag = flagOf(p.mode(), keep);
            if (p.largeContent()) {
                ObjectDir.Stored m;
                try (java.io.InputStream in = cancelIn(sd.openContent())) {
                    m = LargefileDir.of(layout).measure(in);
                }
                List<ExtraEntry> meta = !p.isCopy() ? List.of()
                        : List.of(new ExtraEntry("copy".getBytes(StandardCharsets.US_ASCII), p.copySrc()),
                                new ExtraEntry("copyrev".getBytes(StandardCharsets.US_ASCII), p.srcEntry().node().getBytes(StandardCharsets.US_ASCII)));
                Stager ss = newStager(meta, Stager.MAX_LENGTH);
                ss.write((m.name() + "\n").getBytes(StandardCharsets.US_ASCII));
                text = ss.finish();
                keepStaged(text);
                largeSource = sd;
                pointer = lfsPointerFor(p, text);
            } else {
                // check the target text unless a parent symlink is moved unchanged (also for rename and copy)
                if (flag.equals("l") && !(p.parentContent() && p.srcEntry().flag().equals("l"))) {
                    checkSymlink(sd);
                }
                pointer = lfsPointerFor(p, sd);
                if (pointer == null && sd.length() > Stager.MAX_LENGTH) {
                    throw refuse(HgErrorKind.TOO_BIG, "a file is larger than 2 GiB");
                }
            }
            ManifestEntry pe = p.parentEntry();
            if (!p.isCopy() && pe != null) {
                Filelog fl = st.filelog(p.path());
                int prev = fl.revlog().find(parseHex(pe.node()));
                if (prev >= 0 && sameContent(p.path(), text, pointer, fl, prev)) {
                    return new Target(p.path(), flag, pe.node(), null, -1, null, !flag.equals(pe.flag()), null, largeSource);
                }
                return new Target(p.path(), flag, null, text, prev, null, true, pointer, largeSource);
            }
            return new Target(p.path(), flag, null, text, -1, p.copySrc(), true, pointer, largeSource);
        }

        /** The LFS pointer if the new revision {@code text} must be stored as LFS, else null; rules are applied to the stored path (the standin for a large file). */
        private @Nullable LfsPointer lfsPointerFor(Pre p, Stager.Staged text) throws IOException {
            byte[] tracked = Standin.isStandinPath(p.path()) ? p.path() : p.logical();
            if (!lfsOn || !lfsTrack().isLfs(tracked, text.length() - text.headerLen())) {
                return null;
            }
            ObjectDir.Stored m;
            try (java.io.InputStream in = cancelIn(text.openContent())) {
                m = LfsObjectDir.of(layout).measure(in);
            }
            return LfsPointer.forContent(m.name(), m.size(), m.containsNul(), p.isCopy() ? p.copySrc() : null,
                    p.isCopy() ? p.srcEntry().node() : null);
        }

        /**
         * Refuses a symbolic-link target that is empty or contains a NUL byte.
         *
         * @implNote A short target may be on disk because of the request-wide memory budget, so it is read back here.
         */
        private void checkSymlink(Stager.Staged sd) throws IOException {
            byte[] c = sd.mem();
            if (c == null && sd.length() <= Stager.MEMORY_LIMIT) {
                c = Files.readAllBytes(sd.file());
            }
            boolean bad = c == null || c.length - sd.headerLen() == 0;
            if (!bad) {
                for (int i = sd.headerLen(); i < c.length; i++) {
                    bad |= c[i] == 0;
                }
            }
            if (bad) {
                throw refuse(HgErrorKind.SYMLINK, "invalid symlink target");
            }
        }

        /** Whether the new text equals the parent revision's content. An LFS parent is compared by pointer oid and size; the object is not read unless a measurement is needed. */
        private boolean sameContent(byte[] path, Stager.Staged text, @Nullable LfsPointer pointer, Filelog fl, int prev) throws IOException {
            if ((fl.revlog().flags(prev) & Revlog.FLAG_EXTSTORED) == 0) {
                try {
                    return text.sameAs(fl, prev, this::checkCancelled);
                } catch (RepoFormatException e) {
                    throw named(e, path);
                }
            }
            LfsPointer old;
            try {
                old = LfsPointer.parse(fl.content(prev));
            } catch (PointerFormatException e) {
                return false;
            }
            LfsPointer now = pointer;
            if (now == null) {
                ObjectDir.Stored m;
                try (java.io.InputStream in = cancelIn(text.openContent())) {
                    m = LfsObjectDir.of(layout).measure(in);
                }
                return m.name().equals(old.oid()) && m.size() == old.size();
            }
            return now.oid().equals(old.oid()) && now.size() == old.size();
        }

        private @Nullable LfsTrack track;

        /** The rule deciding which new revisions are stored as LFS: {@code .hglfs} of the tree being built, else the configuration. */
        private LfsTrack lfsTrack() throws IOException {
            if (track == null) {
                byte[] name = ".hglfs".getBytes(StandardCharsets.US_ASCII);
                byte[] text = null;
                boolean found = false;
                for (Pre q : allPre) {
                    if (Arrays.equals(q.path(), name)) {
                        found = true;
                        try (java.io.InputStream in = q.sd().openContent()) {
                            text = in.readNBytes((int) HGEOL_LIMIT + 1);
                        }
                    }
                }
                if (!found && parentForResult.containsKey(name) && !deletedPaths.contains(name)) {
                    text = readParentFile(parentForResult, name);
                }
                if (text != null && text.length > HGEOL_LIMIT) {
                    throw refuse(HgErrorKind.CONFIG, ".hglfs is too large");
                }
                try {
                    track = LfsTrack.compile(text, repo.config().get("lfs", "track"), repo.config().get("lfs", "threshold"));
                } catch (RepoFormatException e) {
                    throw refuse(e.kind(), e.getMessage());
                }
            }
            return track;
        }

        private void needSource(Map<byte[], ManifestEntry> parent, byte[] path) throws CommitException {
            if (!parent.containsKey(path) && !(largeOn && parent.containsKey(Standin.standinPath(path)))) {
                throw refuse(HgErrorKind.MISSING, "the file does not exist in the parent");
            }
        }

        /**
         * Refuses a path that would make a file and a folder share a name, in either direction.
         */
        private static void checkTree(Map<byte[], ManifestEntry> result, byte[] p) throws CommitException {
            for (int i = 0; i < p.length; i++) {
                if (p[i] == '/' && result.containsKey(Arrays.copyOf(p, i))) {
                    throw refuse(HgErrorKind.CONFLICT, "a file and a folder share a name");
                }
            }
            byte[] dir = Arrays.copyOf(p, p.length + 1);
            dir[p.length] = '/';
            byte[] next = ((TreeMap<byte[], ManifestEntry>) result).ceilingKey(dir);
            if (next != null && next.length >= dir.length && Arrays.equals(next, 0, dir.length, dir, 0, dir.length)) {
                throw refuse(HgErrorKind.CONFLICT, "a file and a folder share a name");
            }
        }

        private static String flagOf(char mode, @Nullable ManifestEntry keep) {
            return switch (mode) {
                case 'x' -> "x";
                case 'l' -> "l";
                case 'f' -> "";
                default -> keep == null ? "" : keep.flag();
            };
        }

        // ------------------------------------------------------------------ write (one transaction)
        private record BookmarkChange(byte[] name, @Nullable String oldHex, @Nullable String newHex) {}

        /**
         * Writes the planned changeset in one store transaction and runs the hooks around it.
         *
         * @implNote Order: cancellation check, {@code precommit} hook, LFS and large-file objects (outside the transaction; they are
         *     content addressed and may stay behind after a failure), then the transaction: new file revisions, the manifest
         *     (reused from the parent when nothing is listed), the changelog entry, phase roots, bookmarks, and the
         *     {@code pretxncommit} hook with the pending files visible. The {@code lfs} requirement is added after the hooks
         *     and before the commit point. The outcome is built before {@code commit()}. After the commit point the
         *     {@code commit} hook and the repository's written-marker run as a committed step, so their failures do not change
         *     the result. Any exception before the commit point rolls the transaction back.
         * @param plan the planned manifest and file revisions
         * @param extra the changeset extra entries, sorted by key before writing
         * @param message the changeset message
         * @param phase the phase of the new changeset (0 public, 1 draft, 2 secret)
         * @param tagNames the tag names, for the hook context
         * @param tagInfos the tag changes, or null when this is not a tag commit
         * @return the outcome
         * @throws IOException on I/O failure or a refusal
         */
        private CommitRequests.Outcome land(Plan plan, List<ExtraEntry> extra, byte[] message, int phase, List<byte[]> tagNames,
                @Nullable List<TagInfo> tagInfos) throws IOException {
            checkCancelled();
            Map<String, String> pre = new LinkedHashMap<>();
            pre.put("HG_PARENT1", parentHex);
            pre.put("HG_PARENT2", "");
            runRejectable("precommit", pre);
            checkCancelled();
            boolean anyLfs = placeObjects(plan);
            try (Transaction tx = Transaction.open(layout, "commit", List.of(), req.lockWaitMillis, hooks)) {
                tx.onCommittedLocked(t -> io.github.search5.hg4j.internal.query.BranchCache.refresh(repo));
                StoreWriter sw = new StoreWriter(tx, repo.environment().strictNodemap());
                sw.setLevels(io.github.search5.hg4j.internal.write.CompressionLevels.read(repo.config()::get));
                sw.setCancel(this::cancelRequested);
                int link = sw.count("00changelog.i");
                // file revisions
                for (Target t : plan.targets().values()) {
                    if (t.staged() == null) {
                        continue;
                    }
                    String idx = StoreWriter.fileIndex(t.path());
                    byte[] node;
                    Stager.Staged sd = t.staged();
                    if (t.pointer() != null) {
                        byte[] n1 = t.p1() < 0 ? new byte[20] : sw.node(idx, t.p1());
                        java.security.MessageDigest md = NodeHash.start(n1, new byte[20]);
                        try (java.io.InputStream in = sd.openFull()) {
                            byte[] buf = new byte[1 << 16];
                            int n;
                            while ((n = in.read(buf)) >= 0) {
                                md.update(buf, 0, n);
                            }
                        }
                        node = sw.addExternalRevision(idx, md.digest(), t.pointer().toBytes(), t.p1(), -1, link);
                    } else if (sd.mem() != null) {
                        node = sw.addRevision(idx, sd.mem(), t.p1(), -1, link);
                    } else {
                        node = sw.addRevisionFromFile(idx, sd.file(), sd.length(), t.p1(), -1, link);
                    }
                    ManifestEntry e = plan.result().get(t.path());
                    plan.result().put(t.path(), new ManifestEntry(t.path(), hex(node), e.flag()));
                    checkCancelled();
                }
                // manifest
                String manifestHex;
                if (plan.listed().isEmpty() && parentRev >= 0) {
                    manifestHex = changelog.read(parentRev).manifest();
                } else if (plan.listed().isEmpty()) {
                    manifestHex = ZERO;
                } else {
                    byte[] text = ManifestCodec.serialize(new ArrayList<>(plan.result().values()));
                    int pm = parentRev < 0 ? -1 : st.manifestRevlog().find(parseHex(changelog.read(parentRev).manifest()));
                    manifestHex = hex(sw.addRevision("00manifest.i", text, pm, -1, link));
                }
                List<byte[]> files = new ArrayList<>(plan.listed());
                files.sort(BYTES);
                List<ExtraEntry> sortedExtra = new ArrayList<>(extra);
                sortedExtra.sort((a, b) -> BYTES.compare(a.key(), b.key()));
                ChangesetData cd = new ChangesetData(manifestHex, req.user, req.time, req.tz, sortedExtra, files, message);
                byte[] text;
                try {
                    text = ChangesetCodec.serialize(cd);
                } catch (RepoFormatException e) {
                    throw refuse(e.kind(), e.getMessage());
                }
                int before = sw.count("00changelog.i");
                byte[] node = sw.addRevision("00changelog.i", text, parentRev, -1, link);
                boolean existed = sw.count("00changelog.i") == before;
                String nodeHex = hex(node);
                int newRev = sw.find("00changelog.i", node);
                // phase
                int curPhase = existed ? st.phases()[newRev] : 0;
                String oldPhaseName = "";
                boolean writePhase = existed ? (curPhase == 1 && phase == 2) : phase > parentPhase();
                if (writePhase) {
                    io.github.search5.hg4j.internal.write.PhaseWriter.publish(tx, rootsWith(newRev, node, phase));
                }
                // bookmark
                List<BookmarkChange> moves = bookmarkChanges(nodeHex, newRev);
                if (!moves.isEmpty()) {
                    tx.publishReplace(Transaction.ORDER_BOOKMARKS, layout.has("bookmarksinstore") ? "" : "plain", "bookmarks",
                            bookmarkFile(moves), "bookmarks.pending");
                }
                // hooks
                var th = tx.hooks();
                int effective = Math.max(phase, existed ? curPhase : 0);
                Map<String, String> commitEnv = new LinkedHashMap<>();
                commitEnv.put("HG_NODE", nodeHex);
                commitEnv.put("HG_PARENT1", parentHex);
                commitEnv.put("HG_PARENT2", "");
                if (th != null) {
                    sw.preparePublications();
                    tx.writePendingFiles();
                    if (!moves.isEmpty()) {
                        th.bookmarkMoved();
                    }
                    if (writePhase || phase > 0) {
                        th.phasesMoved();
                    }
                    HookResult hr;
                    try (var view = runner.view(true)) {
                        hr = th.fire("pretxncommit", commitEnv, hookContext(view::hg, commitEnv, nodeHex, extra, moves, tagNames));
                    }
                    if (hr.rejected()) {
                        throw refuse(HgErrorKind.HOOK, hr.message() == null ? "pretxncommit hook failed" : hr.message());
                    }
                    tx.beforePretxnclose(t -> {
                        for (BookmarkChange m : moves) {
                            rejectIf(th.fire("pretxnclose-bookmark", bmEnv(m), null), "pretxnclose-bookmark");
                        }
                        if (effective > 0) {
                            rejectIf(th.fire("pretxnclose-phase", phaseEnv(nodeHex, oldPhaseName, effective), null), "pretxnclose-phase");
                        }
                    });
                    if (tagInfos != null) {
                        tx.afterPretxnclose(t -> {
                            for (TagInfo ti : tagInfos) {
                                th.fire("tag", tagEnv(ti), null);
                            }
                        });
                    }
                    tx.beforeTxnclose(t -> {
                        for (BookmarkChange m : moves) {
                            th.fire("txnclose-bookmark", Map.of("HG_BOOKMARK", new String(m.name(), StandardCharsets.UTF_8)), null);
                        }
                        if (effective > 0) {
                            th.fire("txnclose-phase", phaseEnv(nodeHex, oldPhaseName, effective), null);
                        }
                    });
                }
                checkCancelled();
                if (anyLfs) {
                    RequirementsFile.add(layout, "lfs");
                }
                List<CommitRequests.BookmarkMove> out = new ArrayList<>();
                for (BookmarkChange m : moves) {
                    out.add(new CommitRequests.BookmarkMove(m.name(), m.oldHex(), m.newHex()));
                }
                List<CommitRequests.TagChange> tc = new ArrayList<>();
                if (tagInfos != null) {
                    for (TagInfo ti : tagInfos) {
                        tc.add(new CommitRequests.TagChange(ti.name(), ti.previous(), ti.written()));
                    }
                }
                CommitRequests.Outcome outcome = new CommitRequests.Outcome(nodeHex, existed, out, tc);
                tx.commit();
                io.github.search5.hg4j.internal.txn.Transaction.committedStep(() -> {
                    io.github.search5.hg4j.internal.query.HeapInjection.point("write.committed");
                    repo.markWritten(kind);
                    if (th != null) {
                        th.fire("commit", commitEnv, null);
                    }
                });
                return outcome;
            }
        }

        /**
         * Stores the LFS and large-file objects before the changeset is made final.
         *
         * @implNote Objects are content addressed and belong to no transaction, so they may remain after a failure or rollback.
         *     A mismatch between the measured and the stored object name raises an {@code IOException}.
         * @return whether this request creates an LFS revision
         */
        private boolean placeObjects(Plan plan) throws IOException {
            boolean lfs = false;
            for (Target t : plan.targets().values()) {
                if (t.pointer() != null) {
                    lfs = true;
                    if (t.staged() != null) {
                        try (java.io.InputStream in = cancelIn(t.staged().openContent())) {
                            ObjectDir.Stored o = LfsObjectDir.of(layout).store(in, -1);
                            if (!o.name().equals(t.pointer().oid())) {
                                throw new IOException("the content changed while it was being stored");
                            }
                        }
                        checkCancelled();
                    }
                }
                if (t.largeSource() != null) {
                    try (java.io.InputStream in = cancelIn(t.largeSource().openContent())) {
                        LargefileDir.of(layout).store(in, -1);
                    }
                    checkCancelled();
                }
            }
            return lfs;
        }

        /** Builds the context handed to the application's {@code PRE_COMMIT_CHANGESET} hook. */
        private io.github.search5.hg4j.hooks.CommitContext hookContext(java.util.function.Supplier<io.github.search5.hg4j.api.Hg> repo,
                Map<String, String> env, String nodeHex, List<ExtraEntry> extra, List<BookmarkChange> moves, List<byte[]> tagNames) {
            String branch = "default";
            for (ExtraEntry x : extra) {
                if (new String(x.key(), StandardCharsets.US_ASCII).equals("branch")) {
                    branch = new String(x.value(), StandardCharsets.UTF_8);
                }
            }
            List<io.github.search5.hg4j.BookmarkMove> bm = new ArrayList<>();
            for (BookmarkChange m : moves) {
                bm.add(new io.github.search5.hg4j.BookmarkMove(new String(m.name(), StandardCharsets.UTF_8),
                        m.oldHex() == null ? null : io.github.search5.hg4j.NodeId.fromHex(m.oldHex()),
                        m.newHex() == null ? null : io.github.search5.hg4j.NodeId.fromHex(m.newHex())));
            }
            List<String> names = new ArrayList<>();
            for (byte[] n : tagNames) {
                names.add(new String(n, StandardCharsets.UTF_8));
            }
            return io.github.search5.hg4j.internal.hooks.CommitContexts.of(repo, env, nodeHex, parentHex, null, branch,
                    new String(req.user, StandardCharsets.UTF_8), kind, bm, names, tagTargetHex);
        }

        private void rejectIf(HookResult r, String type) throws CommitException {
            if (r.rejected()) {
                throw refuse(HgErrorKind.HOOK, r.message() == null ? type + " hook failed" : r.message());
            }
        }

        /** The complete {@code phaseroots} content with the new changeset at {@code phase}: minimal roots in revision order; raising an existing changeset also raises its descendants. */
        private byte[] rootsWith(int rev, byte[] node, int phase) {
            var cl = st.revlog();
            int n = st.count();
            byte[] all = java.util.Arrays.copyOf(st.phases(), Math.max(n, rev + 1));
            all[rev] = (byte) Math.max(all[rev], phase);
            for (int r = rev + 1; r < n; r++) {
                int p1 = cl.p1(r);
                int p2 = cl.p2(r);
                if (p1 >= 0 && all[p1] > all[r]) {
                    all[r] = all[p1];
                }
                if (p2 >= 0 && all[p2] > all[r]) {
                    all[r] = all[p2];
                }
            }
            return io.github.search5.hg4j.internal.write.PhaseWriter.<RuntimeException>rootsFile(all.length, all,
                    r -> r < n ? cl.p1(r) : parentRev, r -> r < n ? cl.p2(r) : -1, r -> r < n ? cl.node(r) : node);
        }


        private int parentPhase() {
            return parentRev < 0 ? 0 : st.phases()[parentRev];
        }

        private void checkCancelled() throws IOException {
            if (cancelRequested()) {
                throw cancelledError();
            }
        }

        private boolean cancelRequested() {
            return req.cancelled != null && req.cancelled.getAsBoolean();
        }

        private IOException cancelledError() {
            return new io.github.search5.hg4j.internal.txn.TxnException(HgErrorKind.CANCELLED, "cancelled");
        }

        private static Map<String, String> phaseEnv(String node, String old, int phase) {
            Map<String, String> e = new LinkedHashMap<>();
            e.put("HG_NODE", node);
            e.put("HG_OLDPHASE", old);
            e.put("HG_PHASE", phase == 2 ? "secret" : phase == 1 ? "draft" : "public");
            return e;
        }

        private static Map<String, String> bmEnv(BookmarkChange m) {
            Map<String, String> e = new LinkedHashMap<>();
            e.put("HG_BOOKMARK", new String(m.name(), StandardCharsets.UTF_8));
            e.put("HG_OLDNODE", m.oldHex() == null ? "" : m.oldHex());
            e.put("HG_NODE", m.newHex() == null ? "" : m.newHex());
            return e;
        }

        private static Map<String, String> tagEnv(TagInfo t) {
            Map<String, String> e = new LinkedHashMap<>();
            e.put("HG_NODE", t.written());
            e.put("HG_TAG", new String(t.name(), StandardCharsets.UTF_8));
            e.put("HG_LOCAL", "0");
            return e;
        }

        private static byte[] readOrEmpty(Path p) throws IOException {
            try {
                return Files.readAllBytes(p);
            } catch (NoSuchFileException e) {
                return new byte[0];
            }
        }

        // ------------------------------------------------------------------ bookmark
        /**
         * Bookmark changes of a commit: the named bookmark moves to the new changeset, and divergent bookmarks of the same base
         * name that point to an ancestor of the parent are deleted. The result is sorted by name.
         */
        private List<BookmarkChange> bookmarkChanges(String nodeHex, int newRev) {
            if (req.bookmark == null) {
                return List.of();
            }
            List<BookmarkChange> out = new ArrayList<>();
            byte[] name = req.bookmark;
            Bookmarks.Entry cur = bookmarkEntry(name);
            out.add(new BookmarkChange(name, cur == null ? null : hex(cur.node()), nodeHex));
            BitSet anc = new BitSet();
            if (parentRev >= 0) {
                anc.set(parentRev);
                for (int r = parentRev; r >= 0; r--) {
                    if (anc.get(r)) {
                        for (int p : new int[] {cl.p1(r), cl.p2(r)}) {
                            if (p >= 0) {
                                anc.set(p);
                            }
                        }
                    }
                }
            }
            String body = body(new String(name, StandardCharsets.UTF_8));
            for (Bookmarks.Entry e : bookmarks()) {
                String n = new String(e.name(), StandardCharsets.UTF_8);
                if (!Arrays.equals(e.name(), name) && diverged(n) && body(n).equals(body)) {
                    int r = cl.find(e.node());
                    if (r >= 0 && anc.get(r)) {
                        out.add(new BookmarkChange(e.name(), hex(e.node()), null));
                    }
                }
            }
            out.sort((a, b) -> BYTES.compare(a.name(), b.name()));
            return out;
        }

        private static boolean diverged(String n) {
            return n.contains("@") && !n.endsWith("@");
        }

        private static String body(String n) {
            if (!diverged(n)) {
                return n;
            }
            return n.startsWith("@") ? "@" : n.substring(0, n.indexOf('@'));
        }

        /**
         * Builds the new {@code bookmarks} file text: all current bookmarks with the moves applied, sorted by name, one {@code <hex> <name>} line each.
         */
        private byte[] bookmarkFile(List<BookmarkChange> moves) {
            TreeMap<byte[], String> all = new TreeMap<>(BYTES);
            for (Bookmarks.Entry e : bookmarks()) {
                all.put(e.name(), hex(e.node()));
            }
            for (BookmarkChange m : moves) {
                if (m.newHex() == null) {
                    all.remove(m.name());
                } else {
                    all.put(m.name(), m.newHex());
                }
            }
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            all.forEach((n, h) -> {
                o.writeBytes(h.getBytes(StandardCharsets.US_ASCII));
                o.write(' ');
                o.writeBytes(n);
                o.write('\n');
            });
            return o.toByteArray();
        }

        // ------------------------------------------------------------------ tags
        private record TagInfo(byte[] name, @Nullable String previous, String written) {}

        private static final java.util.regex.Pattern INT = java.util.regex.Pattern.compile("[+-]?[0-9]+");

        private static byte[] trimTagName(byte[] raw) {
            int a = 0;
            int b = raw.length;
            while (a < b && isTagSpace(raw[a])) {
                a++;
            }
            while (b > a && isTagSpace(raw[b - 1])) {
                b--;
            }
            return Arrays.copyOfRange(raw, a, b);
        }

        private static boolean isTagSpace(byte c) {
            return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == 0x0b || c == 0x0c;
        }

        /** The global tag table of one view: the {@code .hgtags} of every visible head, merged in revision order. */
        private Map<GlobalTags.Key, GlobalTags.Entry> tagTable(boolean withSecret) throws IOException {
            int[] revs = st.visibleRevsSecretAxis(withSecret);
            BitSet hasChild = new BitSet(cl.count());
            for (int r : revs) {
                if (cl.p1(r) >= 0) {
                    hasChild.set(cl.p1(r));
                }
                if (cl.p2(r) >= 0) {
                    hasChild.set(cl.p2(r));
                }
            }
            Map<GlobalTags.Key, GlobalTags.Entry> acc = new LinkedHashMap<>();
            Set<String> seen = new LinkedHashSet<>();
            Filelog hgtags = null;
            for (int h : revs) {
                if (hasChild.get(h)) {
                    continue;
                }
                var mf = st.manifest(h);
                int line = mf.find(HGTAGS);
                if (line < 0 || !seen.add(mf.nodeHex(line))) {
                    continue;
                }
                if (hgtags == null) {
                    hgtags = st.filelog(HGTAGS);
                }
                int frev = hgtags.revlog().find(parseHex(mf.nodeHex(line)));
                if (frev < 0) {
                    throw new RepoFormatException(HgErrorKind.CORRUPT, ".hgtags revision is missing from its history");
                }
                Filelog file = hgtags;
                int fileRev = frev;
                try {
                    acc = GlobalTags.combine(acc, GlobalTags.readFile(out -> FilelogReads.copy(st, file, fileRev, HGTAGS, out),
                            repo.environment().limits().hgtagsLineMaxBytes(), tagFallback(), this::cancelRequested,
                            this::cancelledError));
                } catch (RepoFormatException e) {
                    throw named(e, HGTAGS);
                }
            }
            return acc;
        }

        /** The merged value as a node usable in this view; unknown and invisible values give null. */
        private @Nullable String knownValue(GlobalTags.Entry v, boolean withSecret) {
            byte[] n = v.value();
            if (n.length != 20 || isZero(n)) {
                return null;
            }
            int rev = cl.find(n);
            return rev >= 0 && st.isVisibleSecretAxis(rev, withSecret) ? hex(n) : null;
        }

        private static boolean isZero(byte[] n) {
            for (byte b : n) {
                if (b != 0) {
                    return false;
                }
            }
            return true;
        }

        /** Character set for decoding tag names that are not UTF-8. */
        private java.nio.charset.Charset tagFallback() {
            return io.github.search5.hg4j.internal.common.TextDecoding.fallbackCharset(repo.config().get("ui", "fallbackencoding"),
                    w -> { });
        }

        /** The tag table of one view: the global table overlaid with the local tag file (read only, never created). */
        private GlobalTags.Overlay effectiveTags(boolean withSecret) throws IOException {
            Map<GlobalTags.Key, GlobalTags.Entry> global = tagTable(withSecret);
            byte[] text = readOrEmpty(layout.hgDir().resolve("localtags"));
            Map<GlobalTags.Key, GlobalTags.Entry> localFile = GlobalTags.readFile(o -> o.write(text), Long.MAX_VALUE, tagFallback(), () -> false,
                    this::cancelledError);
            return GlobalTags.overlayLocal(global, localFile, n -> cl.find(n) >= 0);
        }

        /**
         * Validates a tag request and lands it.
         *
         * @implNote Order: parent and concurrency, tag names, target (null revision refused; a target more secret than the new
         *     commit refused), user, message and date, {@code .hgtags} symlink or folder conflicts, the current value of each name,
         *     branch-head rule, the lines to append, and the {@code pretag} hooks. Refusals caused by an unreadable parent
         *     {@code .hgtags} are decided before any hook runs. With {@code remove}, a name whose winning value is local counts as
         *     missing, and removing a tag that is visible only in the secret view needs a secret commit.
         */
        private CommitRequests.Outcome doTag(CommitRequests.Tag r) throws IOException {
            resolveParentAndConcurrency();
            // names
            if (r.names.isEmpty()) {
                throw refuse(HgErrorKind.TAGNAME, "no tag names");
            }
            List<byte[]> names = new ArrayList<>();
            Set<GlobalTags.Key> seenNames = new java.util.HashSet<>();
            for (byte[] raw : r.names) {
                byte[] n = trimTagName(raw);
                String s = new String(n, StandardCharsets.UTF_8);
                boolean bad = n.length == 0 || s.equals("tip") || s.equals(".") || s.equals("null") || INT.matcher(s).matches();
                for (byte b : n) {
                    bad |= b == ':' || b == '\n' || b == '\r' || b == 0;
                }
                if (bad || !seenNames.add(new GlobalTags.Key(n)) || n.length + 42 > repo.environment().limits().hgtagsLineMaxBytes()) {
                    throw refuse(HgErrorKind.TAGNAME, "invalid tag name");
                }
                names.add(n);
            }
            // target
            int phase = newPhase();
            String targetHex = null;
            if (!r.remove) {
                targetHex = r.targetHex != null ? r.targetHex : parentHex;
                if (targetHex.equals(ZERO)) {
                    throw refuse(HgErrorKind.NULL, "cannot tag the null revision");
                }
                int trev = checkedRev(cl.find(parseHex(targetHex)), targetHex);
                if (st.phases()[trev] > phase) {
                    throw refuse(HgErrorKind.SECRET, "the tag target is more secret than the tag commit");
                }
            }
            checkUserMessageDate();
            kind = io.github.search5.hg4j.OperationKind.TAG;
            tagTargetHex = targetHex;
            if (r.message != null && r.message.length > 0) {
                checkMessage(r.message);
            }
            // the parent's .hgtags
            Map<byte[], ManifestEntry> parent = parentManifest();
            ManifestEntry pe = parent.get(HGTAGS);
            if (pe != null && pe.flag().equals("l")) {
                throw refuse(HgErrorKind.SYMLINK, ".hgtags is a symlink");
            }
            if (pe == null) {
                byte[] dir = ".hgtags/".getBytes(StandardCharsets.US_ASCII);
                byte[] next = ((TreeMap<byte[], ManifestEntry>) parent).ceilingKey(dir);
                if (next != null && next.length >= dir.length && Arrays.equals(next, 0, dir.length, dir, 0, dir.length)) {
                    throw refuse(HgErrorKind.CONFLICT, ".hgtags is a folder");
                }
            }
            // current value of each name
            GlobalTags.Overlay view = effectiveTags(incl);
            Map<GlobalTags.Key, GlobalTags.Entry> table = view.table();
            Map<GlobalTags.Key, GlobalTags.Entry> open = incl && r.remove ? effectiveTags(false).table() : table;
            List<String> previous = new ArrayList<>();
            for (byte[] n : names) {
                GlobalTags.Key k = new GlobalTags.Key(n);
                GlobalTags.Entry v = table.get(k);
                if (r.remove) {
                    // a name whose winning value is local is not a global tag
                    if (v == null || isZero(v.value()) || view.local().contains(k)) {
                        throw refuse(HgErrorKind.TAGMISSING, "the tag does not exist");
                    }
                    String known = knownValue(v, incl);
                    GlobalTags.Entry ov = open.get(k);
                    String openKnown = ov == null ? null : knownValue(ov, false);
                    if (incl && !java.util.Objects.equals(known, openKnown) && phase != 2) {
                        throw refuse(HgErrorKind.SECRET, "removing a private tag needs a secret commit");
                    }
                    previous.add(known);
                } else {
                    String known = v == null ? null : knownValue(v, incl);
                    if (!r.force && known != null) {
                        throw refuse(HgErrorKind.TAGEXISTS, "the tag already exists");
                    }
                    previous.add(known);
                }
            }
            String parentBranch = branchOfParent();
            if (!r.force) {
                BranchHeads h = branchHeads().get(parentBranch);
                if (h != null && !h.open().isEmpty() && !h.open().contains(parentRev)) {
                    throw refuse(HgErrorKind.TAGHEAD, "the parent is not a branch head");
                }
            }
            // lines per name state
            java.io.ByteArrayOutputStream add = new java.io.ByteArrayOutputStream();
            String written = r.remove ? ZERO : targetHex;
            List<TagInfo> infos = new ArrayList<>();
            for (int i = 0; i < names.size(); i++) {
                byte[] n = names.get(i);
                GlobalTags.Entry v = table.get(new GlobalTags.Key(n));
                if (v != null || previous.get(i) != null) {
                    String old = previous.get(i) == null ? ZERO : previous.get(i);
                    add.writeBytes(old.getBytes(StandardCharsets.US_ASCII));
                    add.write(' ');
                    add.writeBytes(n);
                    add.write('\n');
                }
                add.writeBytes(written.getBytes(StandardCharsets.US_ASCII));
                add.write(' ');
                add.writeBytes(n);
                add.write('\n');
                infos.add(new TagInfo(n, previous.get(i), written));
            }
            // new .hgtags content, streamed; stored as an LFS pointer if the file must be LFS. Refusals about an unreadable
            // parent are decided before the hooks run.
            Plan plan = appendPlan(HGTAGS, pe, add.toByteArray());
            for (TagInfo ti : infos) {
                runRejectable("pretag", tagEnv(ti));
            }
            byte[] message = r.message;
            if (message == null || message.length == 0) {
                StringBuilder sb = new StringBuilder(r.remove ? "Removed tag " : "Added tag ");
                for (int i = 0; i < names.size(); i++) {
                    sb.append(i > 0 ? ", " : "").append(new String(names.get(i), StandardCharsets.UTF_8));
                }
                if (!r.remove) {
                    sb.append(" for changeset ").append(targetHex, 0, 12);
                }
                message = sb.toString().getBytes(StandardCharsets.UTF_8);
            }
            List<ExtraEntry> extra = new ArrayList<>();
            if (!parentBranch.equals("default")) {
                extra.add(new ExtraEntry("branch".getBytes(StandardCharsets.US_ASCII), parentBranch.getBytes(StandardCharsets.UTF_8)));
            }
            return land(plan, extra, message, phase, names, infos);
        }


    }
}
