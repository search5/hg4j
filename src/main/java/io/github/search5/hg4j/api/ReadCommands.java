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
package io.github.search5.hg4j.api;

import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.RepoPath;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.format.ExtraEntry;
import io.github.search5.hg4j.internal.query.Query;
import io.github.search5.hg4j.internal.query.QueryException;
import io.github.search5.hg4j.model.BookmarkInfo;
import io.github.search5.hg4j.model.BranchHead;
import io.github.search5.hg4j.model.Changeset;
import io.github.search5.hg4j.model.CopySource;
import io.github.search5.hg4j.model.FileKind;
import io.github.search5.hg4j.model.FileStatus;
import io.github.search5.hg4j.model.ManifestEntry;
import io.github.search5.hg4j.model.PathEntry;
import io.github.search5.hg4j.model.RawChangeset;
import io.github.search5.hg4j.model.TagInfo;
import io.github.search5.hg4j.model.TreeEntry;
import io.github.search5.hg4j.query.FileStatusKind;
import io.github.search5.hg4j.query.TagVisibility;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.PrimitiveIterator;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * Implementations of the public read command interfaces.
 *
 * @implNote Every command delegates to {@code internal.query} and converts errors into public exceptions. A command object is
 * called once on the thread that created it, and none of them writes to the repository.
 */
@SuppressWarnings("try")
final class ReadCommands {
    private ReadCommands() {}

    private abstract static class Base {
        final HgImpl hg;

        Base(HgImpl hg) {
            this.hg = hg;
        }

        Query query() throws HgRepositoryException {
            return hg.query();
        }

        /** Deadline set with {@code setTimeout}, or {@code null} for none. */
        java.time.@Nullable Duration timeout;

        void setTimeoutValue(java.time.Duration t) {
            if (t.isZero() || t.isNegative()) {
                throw new IllegalArgumentException("the timeout must be positive");
            }
            this.timeout = t;
        }

        /** Deadline slot counted from now, the start of the call, or {@code null} if there is no deadline. */
        io.github.search5.hg4j.internal.query.StopCheck.@Nullable Deadline deadline() {
            return io.github.search5.hg4j.internal.query.StopCheck.deadlineAfter(timeout);
        }
    }

    /**
     * Wraps a lazy cursor so that every {@code hasNext} and {@code next} reopens and checks the deadline slot fixed at
     * {@code call()}. A cursor may be read from another thread and the deadline is bound to a thread, so it must be reopened on
     * each read.
     */
    @SuppressWarnings("try")
    static <T> Iterator<T> bound(Iterator<T> it, io.github.search5.hg4j.internal.query.StopCheck.@Nullable Deadline dl) {
        return new Iterator<>() {
            @Override
            public boolean hasNext() {
                try (var s = io.github.search5.hg4j.internal.query.StopCheck.openAt(dl)) {
                    io.github.search5.hg4j.internal.query.StopCheck.poll();
                    return it.hasNext();
                }
            }

            @Override
            public T next() {
                try (var s = io.github.search5.hg4j.internal.query.StopCheck.openAt(dl)) {
                    io.github.search5.hg4j.internal.query.StopCheck.poll();
                    return it.next();
                }
            }
        };
    }

    private static @Nullable RevisionSelector sel(NodeId n) {
        return n == null ? null : new RevisionSelector.Node(n);
    }

    // ---------------------------------------------------------------- resolve, tip

    static final class Resolve extends Base implements ResolveCommand {
        private @Nullable RevisionSelector selector;

        Resolve(HgImpl hg) {
            super(hg);
        }

        @Override
        public ResolveCommand setSelector(RevisionSelector selector) {
            if (selector == null) {
                throw new IllegalArgumentException("the selector must not be null");
            }
            this.selector = selector;
            return this;
        }

        @Override
        public ResolveCommand setName(String text) {
            if (text == null) {
                throw new IllegalArgumentException("the name must not be null"); // a null argument is a programming error
            }
            this.selector = new RevisionSelector.Any(text);
            return this;
        }

        @Override
        public ResolveCommand setHexPrefixOnly(String hex) {
            if (hex == null) {
                throw new IllegalArgumentException("the prefix must not be null");
            }
            this.selector = new RevisionSelector.HexPrefix(hex);
            return this;
        }

        @Override
        public NodeId call() throws HgLookupException, HgRepositoryException {
            if (selector == null) {
                throw new IllegalArgumentException("a selector is required");
            }
            try {
                return ApiSupport.id(ApiSupport.resolve(query(), selector).node());
            } catch (IOException | RuntimeException e) {
                throw lookup(e);
            }
        }
    }

    static final class Tip extends Base implements TipCommand {
        Tip(HgImpl hg) {
            super(hg);
        }

        @Override
        public NodeId call() throws HgRepositoryException {
            return ApiSupport.id(query().tip());
        }
    }

    /** Converts a query error into an {@code HgLookupException} or an {@code HgRepositoryException}. */
    static HgLookupException lookup(Throwable e) throws HgRepositoryException {
        HgException h = ApiSupport.map(e);
        if (h instanceof HgLookupException l) {
            return l;
        }
        if (h instanceof HgRepositoryException r) {
            throw r;
        }
        if (h instanceof HgLimitException) {
            throw new HgRepositoryException(h.getMessage(), h.kind(), h); // out of memory: this path declares no limit exception
        }
        throw new HgRepositoryException(h.getMessage(), HgErrorKind.IO, h);
    }

    // ---------------------------------------------------------------- changesets

    static Changeset changeset(Query q, int rev, boolean raw) throws IOException {
        Query.Info i = q.info(rev);
        int tz = i.tz();
        ZoneOffset off = Math.abs(tz) <= 18 * 3600 ? ZoneOffset.ofTotalSeconds(-tz) : ZoneOffset.UTC;
        OffsetDateTime date = OffsetDateTime.ofInstant(Instant.ofEpochSecond(i.time()), off);
        List<String> files = new ArrayList<>();
        for (byte[] f : i.files()) {
            files.add(q.text(f));
        }
        Map<String, String> extra = new TreeMap<>();
        Map<String, byte[]> rawExtra = new TreeMap<>();
        for (ExtraEntry e : i.extra()) {
            extra.put(q.text(e.key()), q.text(e.value()));
            rawExtra.put(q.text(e.key()), e.value());
        }
        Phase phase = switch (i.phase()) {
            case "public" -> Phase.PUBLIC;
            case "draft" -> Phase.DRAFT;
            default -> Phase.SECRET;
        };
        RawChangeset rc = null;
        if (raw) {
            List<RepoPath> rp = new ArrayList<>();
            for (byte[] f : i.files()) {
                rp.add(RepoPath.ofBytes(f));
            }
            rc = new RawChangeset(i.user(), i.description(), i.branchBytes(), rp, rawExtra);
        }
        return new Changeset(ApiSupport.id(i.node()), ApiSupport.id(i.p1()), ApiSupport.id(i.p2()), new HgUser(q.text(i.user())),
                date, tz, files, q.text(i.description()), new BranchName(i.branch()), extra, phase, i.obsolete(), rc);
    }

    static final class Changesets extends Base implements ChangesetsCommand {
        private final List<NodeId> nodes = new ArrayList<>();
        private boolean raw;

        Changesets(HgImpl hg) {
            super(hg);
        }

        @Override
        public ChangesetsCommand addNode(NodeId node) {
            nodes.add(node);
            return this;
        }

        @Override
        public ChangesetsCommand setNodes(Collection<NodeId> n) {
            nodes.clear();
            nodes.addAll(n);
            return this;
        }

        @Override
        public ChangesetsCommand setIncludeRaw(boolean includeRaw) {
            this.raw = includeRaw;
            return this;
        }

        @Override
        public Map<NodeId, Changeset> call() throws HgRepositoryException {
            Query q = query();
            Map<NodeId, Changeset> out = new LinkedHashMap<>();
            for (NodeId n : nodes) {
                try {
                io.github.search5.hg4j.internal.query.HeapInjection.point("read.changesets");
                    Query.Resolved r = q.resolveNode(n.toBytes());
                    if (r.rev() >= 0) {
                        out.put(n, changeset(q, r.rev(), raw));
                    }
                } catch (QueryException e) {
                    // missing and invisible changesets are left out
                } catch (IOException | RuntimeException e) {
                    throw repo(e);
                }
            }
            return out;
        }
    }

    static HgRepositoryException repo(Throwable e) {
        HgException h = ApiSupport.map(e);
        if (h instanceof HgRepositoryException r) {
            return r;
        }
        return new HgRepositoryException(h.getMessage(), HgErrorKind.IO, h);
    }

    // ---------------------------------------------------------------- history

    private static <T> Iterator<T> mapped(PrimitiveIterator.OfInt revs, long skip, long limit, RevFunction<T> f) {
        return new Iterator<>() {
            private long skipped;
            private long given;

            @Override
            public boolean hasNext() {
                while (skipped < skip && revs.hasNext()) {
                    revs.nextInt();
                    skipped++;
                }
                return (limit < 0 || given < limit) && revs.hasNext();
            }

            @Override
            public T next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                given++;
                try {
                    return f.apply(revs.nextInt());
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
        };
    }

    @FunctionalInterface
    private interface RevFunction<T> {
        T apply(int rev) throws IOException;
    }

    static final class Log extends Base implements LogCommand {
        private @Nullable NodeId start;
        private @Nullable String path;
        private @Nullable RepoPath rawPath;
        private boolean raw;
        private boolean follow;
        private long skip;
        private int max = -1;

        Log(HgImpl hg) {
            super(hg);
        }

        @Override
        public LogCommand setStart(NodeId start) {
            this.start = start;
            return this;
        }

        @Override
        public LogCommand setPath(String path) {
            this.path = path;
            this.rawPath = null;
            return this;
        }

        @Override
        public LogCommand setPath(RepoPath path) {
            this.rawPath = path;
            this.path = null;
            return this;
        }

        @Override
        public LogCommand setIncludeRaw(boolean includeRaw) {
            this.raw = includeRaw;
            return this;
        }

        @Override
        public LogCommand setFollow(boolean follow) {
            this.follow = follow;
            return this;
        }

        @Override
        public LogCommand setSkip(long skip) {
            if (skip < 0) {
                throw new IllegalArgumentException("skip must be >= 0");
            }
            this.skip = skip;
            return this;
        }

        @Override
        public LogCommand setMaxCount(int maxCount) {
            if (maxCount <= 0) {
                throw new IllegalArgumentException("maxCount must be positive");
            }
            this.max = maxCount;
            return this;
        }

        @Override
        public HgCursor<Changeset> call() throws HgLookupException, HgRepositoryException {
            if (start == null) {
                throw new IllegalArgumentException("a start changeset is required");
            }
            Query q = query();
            io.github.search5.hg4j.internal.query.StopCheck.@Nullable Deadline dl = deadline();
            try (var stop = io.github.search5.hg4j.internal.query.StopCheck.openAt(dl)) {
                Query.Resolved r = q.resolveNode(start.toBytes());
                byte[] p = ApiSupport.checkedPath(path, rawPath, q, r.rev());
                PrimitiveIterator.OfInt it = q.log(r.rev(), p, follow);
                return ApiSupport.cursor(bound(mapped(it, skip, max, rev -> changeset(q, rev, raw)), dl), () -> { });
            } catch (IOException | RuntimeException e) {
                throw lookup(e);
            }
        }

        @Override
        public LogCommand setTimeout(java.time.Duration timeout) {
            setTimeoutValue(timeout);
            return this;
        }

    }

    static final class Range extends Base implements RangeCommand {
        private @Nullable NodeId include;
        private final List<NodeId> exclude = new ArrayList<>();

        Range(HgImpl hg) {
            super(hg);
        }

        @Override
        public RangeCommand setInclude(NodeId include) {
            this.include = include;
            return this;
        }

        @Override
        public RangeCommand setExclude(NodeId exclude) {
            this.exclude.clear();
            this.exclude.add(exclude);
            return this;
        }

        @Override
        public RangeCommand setExclude(Collection<NodeId> exclude) {
            this.exclude.clear();
            this.exclude.addAll(exclude);
            return this;
        }

        @Override
        public HgCursor<Changeset> call() throws HgLookupException, HgRepositoryException {
            if (include == null) {
                throw new IllegalArgumentException("an include changeset is required");
            }
            Query q = query();
            io.github.search5.hg4j.internal.query.StopCheck.@Nullable Deadline dl = deadline();
            try (var stop = io.github.search5.hg4j.internal.query.StopCheck.openAt(dl)) {
                int b = q.resolveNode(include.toBytes()).rev();
                int[] ex = new int[exclude.size()];
                for (int i = 0; i < ex.length; i++) {
                    ex[i] = q.resolveNode(exclude.get(i).toBytes()).rev();
                }
                return ApiSupport.cursor(bound(mapped(q.range(b, ex), 0, -1, rev -> changeset(q, rev, false)), dl), () -> { });
            } catch (IOException | RuntimeException e) {
                throw lookup(e);
            }
        }

        @Override
        public RangeCommand setTimeout(java.time.Duration timeout) {
            setTimeoutValue(timeout);
            return this;
        }

    }

    static final class Ancestry extends Base implements AncestryCommand {
        private @Nullable NodeId ancestor;
        private @Nullable NodeId descendant;

        Ancestry(HgImpl hg) {
            super(hg);
        }

        @Override
        public AncestryCommand setAncestor(NodeId ancestor) {
            this.ancestor = ancestor;
            return this;
        }

        @Override
        public AncestryCommand setDescendant(NodeId descendant) {
            this.descendant = descendant;
            return this;
        }

        @Override
        public Boolean call() throws HgLookupException, HgRepositoryException {
            if (ancestor == null || descendant == null) {
                throw new IllegalArgumentException("ancestor and descendant are required");
            }
            Query q = query();
            try (var stop = io.github.search5.hg4j.internal.query.StopCheck.openAt(deadline())) {
                int a = q.resolveNode(ancestor.toBytes()).rev();
                int d = q.resolveNode(descendant.toBytes()).rev();
                // equal nodes are ancestors of each other, also the null node with itself (Mercurial's null and ::null); the null node is in no other changeset's ancestor set
                return a == d || a >= 0 && d >= 0 && Query.ancestors(q.state().revlog(), d).get(a);
            } catch (IOException | RuntimeException e) {
                throw lookup(e);
            }
        }

        @Override
        public AncestryCommand setTimeout(java.time.Duration timeout) {
            setTimeoutValue(timeout);
            return this;
        }

    }

    // ---------------------------------------------------------------- files and manifest

    private abstract static class AtRevision extends Base {
        @Nullable RevisionSelector revision;
        @Nullable String path;
        @Nullable RepoPath rawPath;

        AtRevision(HgImpl hg) {
            super(hg);
        }

        void setSelector(@Nullable RevisionSelector r) {
            this.revision = r;
        }

        void setPathText(@Nullable String p) {
            this.path = p;
            this.rawPath = null;
        }

        void setRaw(RepoPath p) {
            this.rawPath = p;
            this.path = null;
        }
    }

    private static FileKind kind(char flag) {
        return flag == 'x' ? FileKind.EXECUTABLE : flag == 'l' ? FileKind.SYMLINK : FileKind.REGULAR;
    }

    private static FileKind kindOfItem(char k) {
        return k == 'x' ? FileKind.EXECUTABLE : k == 'l' ? FileKind.SYMLINK : FileKind.REGULAR;
    }

    static final class Cat extends AtRevision implements CatCommand {
        Cat(HgImpl hg) {
            super(hg);
        }

        @Override
        public CatCommand setRevision(RevisionSelector revision) {
            setSelector(revision);
            return this;
        }

        @Override
        public CatCommand setRevision(NodeId revision) {
            setSelector(sel(revision));
            return this;
        }

        @Override
        public CatCommand setPath(String path) {
            setPathText(path);
            return this;
        }

        @Override
        public CatCommand setPath(RepoPath path) {
            setRaw(path);
            return this;
        }

        /** The changeset resolved last; it is attached to a missing-object error. */
        private byte @Nullable [] changeset;

        private record Target(Query q, int rev, byte[] path) {}

        private Target target() throws IOException, HgRepositoryException {
            Query q = query();
            int rev = ApiSupport.resolve(q, revision).rev();
            byte[] p = ApiSupport.checkedPath(path, rawPath, q, rev);
            if (p.length == 0) {
                throw new QueryException(HgErrorKind.UNKNOWN, "no such file in the revision");
            }
            changeset = rev < 0 ? null : q.state().revlog().node(rev);
            return new Target(q, rev, p);
        }

        @Override
        public byte[] call() throws HgLookupException, HgLimitException, HgRepositoryException {
            try (var stop = io.github.search5.hg4j.internal.query.StopCheck.openAt(deadline())) {
                Target t = target();
                long limit = hg.environment().limits().catInMemoryMaxBytes();
                long size = t.q().size(t.rev(), t.path());
                if (size > limit) {
                    throw new HgLimitException("file is larger than the in-memory limit", HgErrorKind.TOO_LARGE);
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.max(0, Math.min(size, 1 << 20)));
                t.q().cat(t.rev(), t.path(), out);
                return out.toByteArray();
            } catch (IOException | RuntimeException e) {
                throw ApiSupport.missingAt(limitOrLookup(e), changeset);
            }
        }

        @Override
        public long copyTo(OutputStream out) throws HgLookupException, HgRepositoryException {
            try (var stop = io.github.search5.hg4j.internal.query.StopCheck.openAt(deadline())) {
                Target t = target();
                OutputStream guard = new OutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        try {
                            out.write(b);
                        } catch (IOException e) {
                            throw new CallerFailure(e);
                        }
                    }

                    @Override
                    public void write(byte[] b, int off, int len) throws IOException {
                        try {
                            out.write(b, off, len);
                        } catch (IOException e) {
                            throw new CallerFailure(e);
                        }
                    }
                };
                return t.q().cat(t.rev(), t.path(), guard);
            } catch (CallerFailure e) {
                throw new HgRepositoryException("cannot write to the output", HgErrorKind.IO, e.getCause());
            } catch (IOException | RuntimeException e) {
                throw ApiSupport.missingAt(lookup(e), changeset);
            }
        }

        @Override
        public InputStream openStream() throws HgLookupException, HgRepositoryException {
            // Missing objects and similar failures are thrown before the stream is opened (by asking for the size). The worker thread streams the content through a small queue, so heap use does not grow with the length.
            io.github.search5.hg4j.internal.query.StopCheck.@Nullable Deadline dl = deadline();
            try (var stop = io.github.search5.hg4j.internal.query.StopCheck.openAt(dl)) {
                Target t = target();
                t.q().size(t.rev(), t.path());
                // the worker thread observes the same deadline slot (the caller's deadline is bound to its thread, so it is passed on)
                PumpedInputStream in = new PumpedInputStream(out -> {
                    try (var inner = io.github.search5.hg4j.internal.query.StopCheck.openAt(dl)) {
                        t.q().cat(t.rev(), t.path(), out);
                    }
                });
                Throwable early = in.awaitStart();
                if (early != null) {
                    in.close();
                    throw ApiSupport.missingAt(lookup(early), changeset); // a failure before any data (censorship, missing object, corruption) is opened as an exception with a kind
                }
                return in;
            } catch (IOException | RuntimeException e) {
                throw ApiSupport.missingAt(lookup(e), changeset);
            }
        }

        @Override
        public byte[] readHead(int maxBytes) throws HgLookupException, HgRepositoryException {
            if (maxBytes < 0) {
                throw new IllegalArgumentException("maxBytes must be >= 0");
            }
            try (var stop = io.github.search5.hg4j.internal.query.StopCheck.openAt(deadline())) {
                Target t = target();
                ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 1 << 16));
                OutputStream head = new OutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        if (out.size() >= maxBytes) {
                            throw new HeadDone();
                        }
                        out.write(b);
                    }

                    @Override
                    public void write(byte[] b, int off, int len) throws IOException {
                        int room = maxBytes - out.size();
                        out.write(b, off, Math.min(room, len));
                        if (len >= room) {
                            throw new HeadDone();
                        }
                    }
                };
                try {
                    t.q().cat(t.rev(), t.path(), head);
                } catch (HeadDone done) {
                    // the leading part has been obtained
                }
                return out.toByteArray();
            } catch (IOException | RuntimeException e) {
                throw ApiSupport.missingAt(lookup(e), changeset);
            }
        }

        @Override
        public CatCommand setTimeout(java.time.Duration timeout) {
            setTimeoutValue(timeout);
            return this;
        }

        @Override
        public long size() throws HgLookupException, HgRepositoryException {
            try (var stop = io.github.search5.hg4j.internal.query.StopCheck.openAt(deadline())) {
                Target t = target();
                return t.q().size(t.rev(), t.path());
            } catch (IOException | RuntimeException e) {
                throw ApiSupport.missingAt(lookup(e), changeset);
            }
        }
    }

    private static final class CallerFailure extends IOException {
        private static final long serialVersionUID = 1L;

        CallerFailure(IOException cause) {
            super(cause);
        }
    }

    private static final class HeadDone extends IOException {
        private static final long serialVersionUID = 1L;

        HeadDone() {
            super("head done");
        }
    }

    /** For {@code call()}: a limit exception is passed through, anything else becomes a lookup or repository exception. */
    static HgLookupException limitOrLookup(Throwable e) throws HgLimitException, HgRepositoryException {
        Throwable c = e;
        if (c instanceof HgLimitException l) {
            throw l;
        }
        if (ApiSupport.map(e) instanceof HgLimitException l) {
            throw l;
        }
        return lookup(e);
    }

    static final class Manifest extends AtRevision implements ManifestCommand {
        Manifest(HgImpl hg) {
            super(hg);
        }

        @Override
        public ManifestCommand setRevision(RevisionSelector revision) {
            setSelector(revision);
            return this;
        }

        @Override
        public ManifestCommand setRevision(NodeId revision) {
            setSelector(sel(revision));
            return this;
        }

        @Override
        public ManifestCommand setPath(String path) {
            setPathText(path);
            return this;
        }

        @Override
        public ManifestCommand setPath(RepoPath path) {
            setRaw(path);
            return this;
        }

        @Override
        public ManifestCommand setTimeout(java.time.Duration timeout) {
            setTimeoutValue(timeout);
            return this;
        }

        @Override
        public HgCursor<ManifestEntry> call() throws HgLookupException, HgRepositoryException {
            io.github.search5.hg4j.internal.query.StopCheck.@Nullable Deadline dl = deadline();
            try (var stop = io.github.search5.hg4j.internal.query.StopCheck.openAt(dl)) {
                Query q = query();
                int rev = ApiSupport.resolve(q, revision).rev();
                Iterator<Query.FileEntry> it = q.manifest(rev).iterator();
                return ApiSupport.cursor(bound(new Iterator<ManifestEntry>() {
                    @Override
                    public boolean hasNext() {
                        return it.hasNext();
                    }

                    @Override
                    public ManifestEntry next() {
                        Query.FileEntry e = it.next();
                        return new ManifestEntry(q.text(e.path()), NodeId.fromHex(e.nodeHex()), kind(e.flag()),
                                RepoPath.ofBytes(e.path()));
                    }
                }, dl), () -> { });
            } catch (IOException | RuntimeException e) {
                throw lookup(e);
            }
        }

        @Override
        public @Nullable PathEntry findOne() throws HgLookupException, HgRepositoryException {
            try (var stop = io.github.search5.hg4j.internal.query.StopCheck.openAt(deadline())) {
                Query q = query();
                int rev = ApiSupport.resolve(q, revision).rev();
                byte[] p = ApiSupport.checkedPath(path, rawPath, q, rev);
                try {
                    Query.PathEntryInfo e = q.entry(rev, p);
                    if (e.folder()) {
                        return new PathEntry.Folder(q.text(p));
                    }
                    return new PathEntry.File(new ManifestEntry(q.text(p), NodeId.fromHex(e.nodeHex()), kindOfItem(e.kind()),
                            RepoPath.ofBytes(p)));
                } catch (QueryException e) {
                    if (e.kind() == HgErrorKind.UNKNOWN) {
                        return null;
                    }
                    throw e;
                }
            } catch (IOException | RuntimeException e) {
                throw lookup(e);
            }
        }
    }

    static final class Tree extends AtRevision implements TreeCommand {
        private int depth = 1;
        private String after = "";
        private int max = -1;
        private boolean size;
        private boolean last;

        Tree(HgImpl hg) {
            super(hg);
        }

        @Override
        public TreeCommand setRevision(RevisionSelector revision) {
            setSelector(revision);
            return this;
        }

        @Override
        public TreeCommand setRevision(NodeId revision) {
            setSelector(sel(revision));
            return this;
        }

        @Override
        public TreeCommand setFolder(String folder) {
            setPathText(folder);
            return this;
        }

        @Override
        public TreeCommand setFolder(RepoPath folder) {
            setRaw(folder);
            return this;
        }

        @Override
        public TreeCommand setDepth(int depth) {
            if (depth < 1) {
                throw new IllegalArgumentException("depth must be >= 1");
            }
            this.depth = depth;
            return this;
        }

        @Override
        public TreeCommand setUnlimitedDepth() {
            this.depth = 0;
            return this;
        }

        @Override
        public TreeCommand setAfterKey(String afterKey) {
            this.after = afterKey;
            return this;
        }

        @Override
        public TreeCommand setMaxEntries(int maxEntries) {
            if (maxEntries < 1) {
                throw new IllegalArgumentException("maxEntries must be positive");
            }
            this.max = maxEntries;
            return this;
        }

        @Override
        public TreeCommand setIncludeSize(boolean includeSize) {
            this.size = includeSize;
            return this;
        }

        @Override
        public TreeCommand setIncludeLastChange(boolean includeLastChange) {
            this.last = includeLastChange;
            return this;
        }

        @Override
        public TreeCommand setTimeout(java.time.Duration timeout) {
            setTimeoutValue(timeout);
            return this;
        }

        @Override
        public HgCursor<TreeEntry> call() throws HgLookupException, HgRepositoryException {
            io.github.search5.hg4j.internal.query.StopCheck.@Nullable Deadline dl = deadline();
            try (var stop = io.github.search5.hg4j.internal.query.StopCheck.openAt(dl)) {
                Query q = query();
                int rev = ApiSupport.resolve(q, revision).rev();
                byte[] folder = rawPath != null ? rawPath.bytes() : path == null ? new byte[0]
                        : q.pathBytes(rev, path);
                byte[] base = ApiSupport.normalized(folder);
                if (base.length > 0) {
                    ApiSupport.checkedPath(null, RepoPath.ofBytes(base), q, rev);
                }
                Iterator<Query.TreeItem> it = q.treeIterator(rev, base, depth, keyBytes(q, rev), max, size);
                Map<String, Map<String, byte[]>> lastByFolder = new HashMap<>();
                int prefixLen = base.length == 0 ? 0 : base.length + 1;
                return ApiSupport.cursor(bound(new Iterator<TreeEntry>() {
                    @Override
                    public boolean hasNext() {
                        return it.hasNext();
                    }

                    @Override
                    public TreeEntry next() {
                        Query.TreeItem t = it.next();
                        boolean dir = t.kind() == 'd';
                        byte[] pathBytes = dir ? Arrays.copyOf(t.key(), t.key().length - 1) : t.key();
                        int slash = lastSlash(pathBytes);
                        byte[] nameBytes = Arrays.copyOfRange(pathBytes, slash + 1, pathBytes.length);
                        int level = 1;
                        for (int i = prefixLen; i < pathBytes.length; i++) {
                            if (pathBytes[i] == '/') {
                                level++;
                            }
                        }
                        NodeId lastChange = null;
                        if (last) {
                            try {
                                byte[] parent = slash < 0 ? new byte[0] : Arrays.copyOf(pathBytes, slash);
                                Map<String, byte[]> m = lastByFolder.get(new String(parent, java.nio.charset.StandardCharsets.ISO_8859_1));
                                if (m == null) {
                                    m = new HashMap<>();
                                    for (Query.LastChange c : q.lastChange(rev, parent)) {
                                        m.put(new String(c.name(), java.nio.charset.StandardCharsets.ISO_8859_1), c.node());
                                    }
                                    lastByFolder.put(new String(parent, java.nio.charset.StandardCharsets.ISO_8859_1), m);
                                }
                                byte[] n = m.get(new String(nameBytes, java.nio.charset.StandardCharsets.ISO_8859_1));
                                lastChange = n == null ? null : NodeId.fromBytes(n);
                            } catch (IOException e) {
                                throw new java.io.UncheckedIOException(e);
                            }
                        }
                        RepoPath raw = RepoPath.ofBytes(pathBytes);
                        if (dir) {
                            return new TreeEntry.Folder(q.text(pathBytes), q.text(nameBytes), level, lastChange, raw);
                        }
                        return new TreeEntry.File(q.text(pathBytes), q.text(nameBytes), level, kindOfItem(t.kind()),
                                NodeId.fromHex(t.nodeHex()), size ? t.size() : null, lastChange, raw);
                    }
                }, dl), () -> { });
            } catch (IOException | RuntimeException e) {
                throw lookup(e);
            }
        }

        /** Converts the text of a continuation key into manifest bytes; the trailing {@code /} of a folder key is kept. */
        private byte[] keyBytes(Query q, int rev) throws IOException {
            boolean folder = after.endsWith("/");
            byte[] k = q.pathBytes(rev, folder ? after.substring(0, after.length() - 1) : after);
            if (folder) {
                k = Arrays.copyOf(k, k.length + 1);
                k[k.length - 1] = '/';
            }
            return k;
        }

        private static int lastSlash(byte[] b) {
            for (int i = b.length - 1; i >= 0; i--) {
                if (b[i] == '/') {
                    return i;
                }
            }
            return -1;
        }
    }

    static final class CopySourceCmd extends AtRevision implements CopySourceCommand {
        CopySourceCmd(HgImpl hg) {
            super(hg);
        }

        @Override
        public CopySourceCommand setRevision(RevisionSelector revision) {
            setSelector(revision);
            return this;
        }

        @Override
        public CopySourceCommand setRevision(NodeId revision) {
            setSelector(sel(revision));
            return this;
        }

        @Override
        public CopySourceCommand setPath(String path) {
            setPathText(path);
            return this;
        }

        @Override
        public CopySourceCommand setPath(RepoPath path) {
            setRaw(path);
            return this;
        }

        @Override
        public @Nullable CopySource call() throws HgLookupException, HgRepositoryException {
            try {
                Query q = query();
                int rev = ApiSupport.resolve(q, revision).rev();
                byte[] p = ApiSupport.checkedPath(path, rawPath, q, rev);
                Query.CopyInfo c = q.copySource(rev, p);
                return c == null ? null : new CopySource(q.text(c.path()), NodeId.fromHex(c.nodeHex()), RepoPath.ofBytes(c.path()));
            } catch (IOException | RuntimeException e) {
                throw lookup(e);
            }
        }
    }

    // ---------------------------------------------------------------- tags, branches, bookmarks

    static final class Tags extends Base implements TagsCommand {
        private @Nullable String name;

        Tags(HgImpl hg) {
            super(hg);
        }

        @Override
        public TagsCommand setName(String name) {
            this.name = name;
            return this;
        }

        @Override
        public TagsCommand setTimeout(java.time.Duration timeout) {
            setTimeoutValue(timeout);
            return this;
        }

        @Override
        public List<TagInfo> call() throws HgLookupException, HgRepositoryException {
            try (var stop = io.github.search5.hg4j.internal.query.StopCheck.openAt(deadline())) {
                io.github.search5.hg4j.internal.query.HeapInjection.point("read.tags");
                Query q = query();
                boolean show = q.includesSecret();
                List<TagInfo> out = new ArrayList<>();
                if (name != null) {
                    out.add(info(q.tagOf(name), show));
                    return out;
                }
                for (Query.TagEntry t : q.tags()) {
                    out.add(info(t, show));
                }
                return out;
            } catch (IOException | RuntimeException e) {
                throw lookup(e);
            }
        }

        private static TagInfo info(Query.TagEntry t, boolean show) {
            return new TagInfo(t.name(), NodeId.fromBytes(t.node()), t.local(),
                    show ? (t.priv() ? TagVisibility.PRIVATE : TagVisibility.PUBLIC) : null);
        }
    }

    static final class Branches extends Base implements BranchesCommand {
        private boolean closed;
        private @Nullable BranchName branch;

        Branches(HgImpl hg) {
            super(hg);
        }

        @Override
        public BranchesCommand setIncludeClosed(boolean includeClosed) {
            this.closed = includeClosed;
            return this;
        }

        @Override
        public BranchesCommand setBranch(BranchName branch) {
            this.branch = branch;
            return this;
        }

        @Override
        public BranchesCommand setTimeout(java.time.Duration timeout) {
            setTimeoutValue(timeout);
            return this;
        }

        @Override
        public List<BranchHead> call() throws HgLookupException, HgRepositoryException {
            try (var stop = io.github.search5.hg4j.internal.query.StopCheck.openAt(deadline())) {
                io.github.search5.hg4j.internal.query.HeapInjection.point("read.branches");
                Query q = query();
                List<BranchHead> out = new ArrayList<>();
                if (branch != null) {
                    for (Query.HeadInfo h : q.headInfos(branch.value(), closed)) {
                        out.add(new BranchHead(branch, NodeId.fromBytes(h.node()),
                                h.closed() ? io.github.search5.hg4j.query.BranchState.CLOSED : io.github.search5.hg4j.query.BranchState.OPEN));
                    }
                    return out;
                }
                for (Query.BranchEntry b : q.branches(closed)) {
                    out.add(new BranchHead(new BranchName(b.name()), NodeId.fromBytes(b.node()), b.state()));
                }
                return out;
            } catch (IOException | RuntimeException e) {
                throw lookup(e);
            }
        }
    }

    static final class BookmarkList extends Base implements BookmarkListCommand {
        BookmarkList(HgImpl hg) {
            super(hg);
        }

        @Override
        public List<BookmarkInfo> call() throws HgRepositoryException {
            Query q = query();
            List<BookmarkInfo> out = new ArrayList<>();
            for (Query.BookmarkEntry b : q.bookmarks()) {
                out.add(new BookmarkInfo(b.name(), NodeId.fromBytes(b.node())));
            }
            return out;
        }
    }

    // ---------------------------------------------------------------- status

    static final class Status extends Base implements StatusCommand {
        private @Nullable RevisionSelector from;
        private @Nullable RevisionSelector to;
        private List<byte[]> filters = List.of();
        private @Nullable List<String> filterTexts;
        private @Nullable HgImpl other;
        private java.time.@Nullable Duration timeout;

        Status(HgImpl hg) {
            super(hg);
        }

        @Override
        public StatusCommand setFrom(RevisionSelector from) {
            this.from = from;
            return this;
        }

        @Override
        public StatusCommand setFrom(NodeId from) {
            this.from = sel(from);
            return this;
        }

        @Override
        public StatusCommand setTo(RevisionSelector to) {
            this.to = to;
            return this;
        }

        @Override
        public StatusCommand setTo(NodeId to) {
            this.to = sel(to);
            return this;
        }

        @Override
        public StatusCommand setPaths(Collection<String> paths) {
            this.filterTexts = List.copyOf(paths);
            this.filters = List.of();
            return this;
        }

        @Override
        public StatusCommand setRepoPaths(Collection<RepoPath> paths) {
            List<byte[]> l = new ArrayList<>();
            for (RepoPath p : paths) {
                l.add(ApiSupport.normalized(p.bytes()));
            }
            this.filters = l;
            this.filterTexts = null;
            return this;
        }

        @Override
        public StatusCommand setTimeout(java.time.Duration timeout) {
            if (timeout.isZero() || timeout.isNegative()) {
                throw new IllegalArgumentException("the timeout must be positive");
            }
            this.timeout = timeout;
            return this;
        }

        @Override
        public StatusCommand setOtherRepository(Hg other) {
            if (!(other instanceof HgImpl impl)) {
                throw new IllegalArgumentException("not a handle opened by Hg.open");
            }
            this.other = impl;
            return this;
        }

        @SuppressWarnings("try")
        @Override
        public HgCursor<FileStatus> call() throws HgLookupException, HgRepositoryException {
            if (from == null || to == null) {
                throw new IllegalArgumentException("from and to are required");
            }
            try (var stop = io.github.search5.hg4j.internal.query.StopCheck.open(timeout)) {
                io.github.search5.hg4j.internal.query.HeapInjection.point("read.status");
                Query q = query();
                Query qb = other != null ? other.query() : q; // each side is resolved in the scope of its own handle
                int a = ApiSupport.resolve(q, from).rev();
                int b = ApiSupport.resolve(qb, to).rev();
                List<byte[]> wanted = filterTexts == null ? filters : ApiSupport.filterBytes(filterTexts, q, a, qb, b);
                List<Query.StatusItem> items = new ArrayList<>();
                for (Query.StatusItem s : Query.statusAcross(q, a, qb, b)) {
                    if (wanted.isEmpty() || matches(wanted, s.path())) {
                        items.add(s);
                    }
                }
                Iterator<Query.StatusItem> it = items.iterator();
                return ApiSupport.cursor(new Iterator<FileStatus>() {
                    @Override
                    public boolean hasNext() {
                        return it.hasNext();
                    }

                    @Override
                    public FileStatus next() {
                        Query.StatusItem s = it.next();
                        FileStatusKind k = s.status() == 'A' ? FileStatusKind.ADDED
                                : s.status() == 'M' ? FileStatusKind.MODIFIED : FileStatusKind.REMOVED;
                        return new FileStatus(k, q.text(s.path()), s.copySource() == null ? null : q.text(s.copySource()),
                                s.oldKind() == 0 ? null : kindOfItem(s.oldKind()), s.newKind() == 0 ? null : kindOfItem(s.newKind()),
                                RepoPath.ofBytes(s.path()), s.copySource() == null ? null : RepoPath.ofBytes(s.copySource()));
                    }
                }, () -> { });
            } catch (IOException | RuntimeException e) {
                throw lookup(e);
            }
        }

        private static boolean matches(List<byte[]> filters, byte[] path) {
            for (byte[] f : filters) {
                if (Arrays.equals(f, path)) {
                    return true;
                }
                if (path.length > f.length && path[f.length] == '/' && Arrays.equals(path, 0, f.length, f, 0, f.length)) {
                    return true;
                }
            }
            return false;
        }
    }
}
