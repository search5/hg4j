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

import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RepoPath;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.diff.UnifiedDiff;
import io.github.search5.hg4j.internal.query.Differ;
import io.github.search5.hg4j.internal.query.Export;
import io.github.search5.hg4j.internal.query.Query;
import io.github.search5.hg4j.model.DiffStream;
import io.github.search5.hg4j.model.DiffSummary;
import io.github.search5.hg4j.model.FileDiff;
import io.github.search5.hg4j.model.FileDiffImpl;
import io.github.search5.hg4j.model.FileKind;
import io.github.search5.hg4j.query.DiffFormat;
import io.github.search5.hg4j.query.DiffLimits;
import io.github.search5.hg4j.query.DiffOptions;
import io.github.search5.hg4j.query.DiffStatus;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** Implementation of {@code hg.diff()}: delegates to the internal {@link Differ}. */
@SuppressWarnings("try")
final class DiffCommands {
    private DiffCommands() {}

    static final class Diff implements DiffCommand {
        private final HgImpl hg;
        private @Nullable RevisionSelector from;
        private @Nullable RevisionSelector to;
        private @Nullable RevisionSelector changeset;
        private int parent = 1;
        private @Nullable HgImpl other;
        private List<byte[]> filters = List.of();
        private @Nullable List<String> filterTexts;
        private DiffOptions options = DiffOptions.defaults();
        private DiffLimits limits = DiffLimits.defaults();
        private DiffFormat format = DiffFormat.UNIFIED;
        private java.time.@Nullable Duration timeout;

        Diff(HgImpl hg) {
            this.hg = hg;
        }

        @Override
        public DiffCommand setFrom(RevisionSelector from) {
            this.from = from;
            return this;
        }

        @Override
        public DiffCommand setFrom(NodeId from) {
            this.from = from == null ? null : new RevisionSelector.Node(from);
            return this;
        }

        @Override
        public DiffCommand setTo(RevisionSelector to) {
            this.to = to;
            return this;
        }

        @Override
        public DiffCommand setTo(NodeId to) {
            this.to = to == null ? null : new RevisionSelector.Node(to);
            return this;
        }

        @Override
        public DiffCommand setChangeset(RevisionSelector changeset) {
            this.changeset = changeset;
            return this;
        }

        @Override
        public DiffCommand setChangeset(NodeId changeset) {
            this.changeset = changeset == null ? null : new RevisionSelector.Node(changeset);
            return this;
        }

        @Override
        public DiffCommand setParentIndex(int parent) {
            if (parent != 1 && parent != 2) {
                throw new IllegalArgumentException("parent index must be 1 or 2");
            }
            this.parent = parent;
            return this;
        }

        @Override
        public DiffCommand setOtherRepository(Hg other) {
            if (!(other instanceof HgImpl impl)) {
                throw new IllegalArgumentException("not a handle opened by Hg.open");
            }
            this.other = impl;
            return this;
        }

        @Override
        public DiffCommand setPaths(Collection<String> paths) {
            this.filterTexts = List.copyOf(paths);
            this.filters = List.of();
            return this;
        }

        @Override
        public DiffCommand setRepoPaths(Collection<RepoPath> paths) {
            List<byte[]> l = new ArrayList<>();
            for (RepoPath p : paths) {
                l.add(ApiSupport.normalized(p.bytes()));
            }
            this.filters = l;
            this.filterTexts = null;
            return this;
        }

        @Override
        public DiffCommand setOptions(DiffOptions options) {
            this.options = options;
            return this;
        }

        @Override
        public DiffCommand setLimits(DiffLimits limits) {
            this.limits = limits;
            return this;
        }

        @Override
        public DiffCommand setFormat(DiffFormat format) {
            this.format = format;
            return this;
        }

        @Override
        public DiffCommand setTimeout(java.time.Duration timeout) {
            if (timeout.isZero() || timeout.isNegative()) {
                throw new IllegalArgumentException("the timeout must be positive");
            }
            this.timeout = timeout;
            return this;
        }

        /** A prepared comparison: the query object and revision for each side, and the differ. */
        record Plan(Differ differ, Query q, int rev, boolean export) {}

        private Plan plan() throws HgLookupException, HgRepositoryException, HgRejectedException {
            if (options.contextLines() < 0) {
                throw new HgRejectedException("the number of context lines must not be negative", HgErrorKind.USAGE);
            }
            boolean byChangeset = changeset != null;
            if (byChangeset == (from != null || to != null)) {
                throw new IllegalArgumentException("give either from and to, or a changeset");
            }
            if (format == DiffFormat.EXPORT && !byChangeset) {
                throw new IllegalArgumentException("EXPORT needs setChangeset");
            }
            Differ.Config cfg = new Differ.Config(options.git(), options.noDates(), options.allText(),
                    new UnifiedDiff.Options(options.contextLines(), options.ignoreAllSpace(), options.ignoreSpaceChange(),
                            options.ignoreBlankLines(), options.ignoreSpaceAtEol()),
                    limits.sideMaxBytes(), limits.sideMaxLines(), limits.lineMaxBytes(), limits.resultMaxBytes(),
                    limits.resultMaxLines(), limits.requestTotalMaxBytes(), limits.requestTotalMaxLines(), limits.fileCountMax());
            try {
                Query q = hg.query();
                if (byChangeset) {
                    int rb = ApiSupport.resolve(q, changeset).rev();
                    if (rb < 0) {
                        return new Plan(new Differ(q, -1, q, -1, cfg, filters), q, rb, format == DiffFormat.EXPORT);
                    }
                    int p1 = q.state().revlog().p1(rb);
                    int p2 = q.state().revlog().p2(rb);
                    if (parent == 2 && p2 < 0) {
                        throw new HgRejectedException("the changeset is not a merge", HgErrorKind.NOMERGE);
                    }
                    int ra = parent == 2 ? p2 : p1;
                    return new Plan(new Differ(q, ra, q, rb, cfg, filtersFor(q, ra, q, rb)), q, rb, format == DiffFormat.EXPORT);
                }
                Query qb = other != null ? other.query() : q;
                int ra = ApiSupport.resolve(q, from).rev();
                int rb = ApiSupport.resolve(qb, to).rev();
                return new Plan(new Differ(q, ra, qb, rb, cfg, filtersFor(q, ra, qb, rb)), qb, rb, false);
            } catch (IOException | RuntimeException e) {
                if (e instanceof IllegalStateException || e instanceof IllegalArgumentException) {
                    throw (RuntimeException) e;
                }
                throw ReadCommands.lookup(e);
            }
        }

        private List<byte[]> filtersFor(Query qa, int a, Query qb, int b) throws IOException {
            return filterTexts == null ? filters : ApiSupport.filterBytes(filterTexts, qa, a, qb, b);
        }

        private static FileKind kind(char k) {
            return k == 'x' ? FileKind.EXECUTABLE : k == 'l' ? FileKind.SYMLINK : FileKind.REGULAR;
        }

        private static FileDiff toFileDiff(Query q, Differ.Item i) {
            DiffStatus st = switch (i.kind) {
                case 'A' -> DiffStatus.ADDED;
                case 'D' -> DiffStatus.DELETED;
                case 'C' -> DiffStatus.COPIED;
                case 'R' -> DiffStatus.RENAMED;
                default -> DiffStatus.MODIFIED;
            };
            return new FileDiffImpl(q.text(i.path), i.oldPath == null ? null : q.text(i.oldPath), st,
                    i.oldKind == 0 ? null : kind(i.oldKind), i.newKind == 0 ? null : kind(i.newKind), i.body, i.text);
        }

        @Override
        public DiffStream call() throws HgLookupException, HgRejectedException, HgRepositoryException {
            io.github.search5.hg4j.internal.query.StopCheck.@Nullable Deadline dl = io.github.search5.hg4j.internal.query.StopCheck.deadlineAfter(timeout);
            try (var stop = io.github.search5.hg4j.internal.query.StopCheck.openAt(dl)) {
                Plan p = plan();
                try {
                    Iterator<Differ.Item> it = ReadCommands.bound(p.differ().items(), dl);
                    return new Stream(p, it);
                } catch (IOException | RuntimeException e) {
                    throw ReadCommands.lookup(e);
                }
            }
        }

        @Override
        public DiffSummary copyTo(OutputStream out) throws HgLookupException, HgRejectedException, HgRepositoryException {
            try (var stop = io.github.search5.hg4j.internal.query.StopCheck.openAt(io.github.search5.hg4j.internal.query.StopCheck.deadlineAfter(timeout))) {
                return copyScoped(out);
            }
        }

        private DiffSummary copyScoped(OutputStream out) throws HgLookupException, HgRejectedException, HgRepositoryException {
            Plan p = plan();
            try {
                if (p.export()) {
                    out.write(Export.header(p.q(), p.rev(), parent == 2));
                }
                Iterator<Differ.Item> it = p.differ().items();
                if (format == DiffFormat.STAT) {
                    List<io.github.search5.hg4j.internal.query.DiffStatText.Entry> entries = new ArrayList<>();
                    while (it.hasNext()) {
                        Differ.Item i = it.next();
                        byte[] name = i.kind == 'R' && i.oldPath != null ? concat(concat(i.oldPath, " => ".getBytes(java.nio.charset.StandardCharsets.US_ASCII)), i.path) : i.path;
                        entries.add(new io.github.search5.hg4j.internal.query.DiffStatText.Entry(name, i.added, i.removed, i.binary && !i.sameContent));
                    }
                    out.write(io.github.search5.hg4j.internal.query.DiffStatText.format(entries, p.q().fallbackCharset()));
                    return summary(p.differ());
                }
                while (it.hasNext()) {
                    out.write(it.next().text);
                }
                return summary(p.differ());
            } catch (java.io.UncheckedIOException e) {
                throw ReadCommands.lookup(e.getCause());
            } catch (IOException e) {
                if (e instanceof io.github.search5.hg4j.internal.query.QueryException
                        || e instanceof io.github.search5.hg4j.internal.error.RepoFormatException) {
                    throw ReadCommands.lookup(e);
                }
                throw new HgRepositoryException("cannot write to the output", HgErrorKind.IO, e);
            } catch (RuntimeException e) {
                throw ReadCommands.lookup(e);
            }
        }
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    static DiffSummary summary(Differ d) {
        return new DiffSummary(d.files(), d.added(), d.removed(), d.tooLarge(), d.skipped(), d.truncated(), d.missingObjects());
    }

    /** Entry stream; {@code summary()} answers only after the stream was read to the end. */
    private static final class Stream implements DiffStream {
        private final HgCursor<FileDiff> cursor;
        private final Differ differ;
        private boolean finished;

        Stream(Diff.Plan plan, Iterator<Differ.Item> it) {
            this.differ = plan.differ();
            Query q = plan.q();
            Iterator<FileDiff> mapped = new Iterator<>() {
                @Override
                public boolean hasNext() {
                    boolean h = it.hasNext();
                    if (!h) {
                        finished = true;
                    }
                    return h;
                }

                @Override
                public FileDiff next() {
                    return Diff.toFileDiff(q, it.next());
                }
            };
            this.cursor = ApiSupport.cursor(mapped, () -> { });
        }

        @Override
        public Iterator<FileDiff> iterator() {
            return cursor.iterator();
        }

        @Override
        public void close() {
            cursor.close();
        }

        @Override
        public List<FileDiff> toBoundedList(int max) {
            return cursor.toBoundedList(max);
        }

        @Override
        public DiffSummary summary() {
            if (!finished) {
                throw new IllegalStateException("the stream has not been read to the end");
            }
            return DiffCommands.summary(differ);
        }
    }
}
