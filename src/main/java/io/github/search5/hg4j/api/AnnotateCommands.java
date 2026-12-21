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

import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RepoPath;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.diff.UnifiedDiff;
import io.github.search5.hg4j.internal.query.Annotator;
import io.github.search5.hg4j.internal.query.QueryException;
import io.github.search5.hg4j.internal.query.Query;
import io.github.search5.hg4j.model.AnnotateOrigin;
import io.github.search5.hg4j.model.AnnotatedFile;
import io.github.search5.hg4j.model.AnnotatedFileImpl;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CancellationException;
import org.jspecify.annotations.Nullable;

/**
 * Implementation of {@code hg.annotate()}: delegates to the internal {@link Annotator} and maps errors and cancellation to
 * public exceptions.
 *
 * @implNote Read-only; it takes no lock.
 */
final class AnnotateCommands {
    private AnnotateCommands() {}

    static final class Annotate implements AnnotateCommand {
        private final HgImpl hg;
        private @Nullable RevisionSelector revision;
        private @Nullable String path;
        private @Nullable RepoPath rawPath;
        private boolean follow = true;
        private boolean text;
        private boolean ignoreAll;
        private boolean ignoreChange;
        private boolean ignoreBlank;
        private boolean ignoreEol;
        private @Nullable Duration timeout;
        private @Nullable HgProgressMonitor monitor;

        Annotate(HgImpl hg) {
            this.hg = hg;
        }

        @Override
        public AnnotateCommand setRevision(RevisionSelector revision) {
            this.revision = revision;
            return this;
        }

        @Override
        public AnnotateCommand setRevision(NodeId revision) {
            this.revision = revision == null ? null : new RevisionSelector.Node(revision);
            return this;
        }

        @Override
        public AnnotateCommand setPath(String path) {
            this.path = path;
            this.rawPath = null;
            return this;
        }

        @Override
        public AnnotateCommand setPath(RepoPath path) {
            this.rawPath = path;
            this.path = null;
            return this;
        }

        @Override
        public AnnotateCommand setFollowCopies(boolean follow) {
            this.follow = follow;
            return this;
        }

        @Override
        public AnnotateCommand setTreatAsText(boolean text) {
            this.text = text;
            return this;
        }

        @Override
        public AnnotateCommand setIgnoreAllSpace(boolean v) {
            this.ignoreAll = v;
            return this;
        }

        @Override
        public AnnotateCommand setIgnoreSpaceChange(boolean v) {
            this.ignoreChange = v;
            return this;
        }

        @Override
        public AnnotateCommand setIgnoreBlankLines(boolean v) {
            this.ignoreBlank = v;
            return this;
        }

        @Override
        public AnnotateCommand setIgnoreSpaceAtEol(boolean v) {
            this.ignoreEol = v;
            return this;
        }

        @Override
        public AnnotateCommand setTimeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        @Override
        public AnnotateCommand setProgressMonitor(@Nullable HgProgressMonitor monitor) {
            this.monitor = monitor;
            return this;
        }

        @Override
        public AnnotatedFile call() throws HgLookupException, HgLimitException, HgCancelledException, HgRepositoryException {
            if (revision == null) {
                throw new IllegalArgumentException("a revision is required");
            }
            if (path == null && rawPath == null) {
                throw new IllegalArgumentException("a path is required");
            }
            RunGuard guard = new RunGuard(timeout, monitor);
            try {
                guard.task("annotate", 0);
                guard.check();
                Query q = hg.query();
                int rev = ApiSupport.resolve(q, revision).rev();
                byte[] p = ApiSupport.checkedPath(path, rawPath, q, rev);
                if (p.length == 0) {
                    throw new QueryException(HgErrorKind.UNKNOWN, "no such file in the revision");
                }
                HgLimits limits = hg.environment().limits();
                Annotator.Options o = new Annotator.Options(follow, text,
                        new UnifiedDiff.Options(0, ignoreAll, ignoreChange, ignoreBlank, ignoreEol),
                        limits.annotateFileMaxBytes(), limits.annotateFileMaxLines());
                Annotator.Result r = Annotator.annotate(q, rev, p, o, guard.supplier());
                return build(q, rev, p, r);
            } catch (CancellationException e) {
                throw (HgCancelledException) guard.adapt(guard.cancelled());
            } catch (RunGuard.Abort e) {
                throw (HgCancelledException) guard.adapt(e.cancelled);
            } catch (HgException e) {
                throw rethrow(guard.adapt(e));
            } catch (IOException | RuntimeException e) {
                if (e instanceof IllegalStateException || e instanceof IllegalArgumentException) {
                    throw (RuntimeException) e;
                }
                throw rethrow(ApiSupport.map(e));
            } finally {
                guard.finish();
            }
        }

        private static AnnotatedFile build(Query q, int rev, byte[] path, Annotator.Result r) {
            List<Annotator.Origin> src = r.origins();
            AnnotateOrigin[] origins = new AnnotateOrigin[src.size()];
            for (int i = 0; i < origins.length; i++) {
                Annotator.Origin s = src.get(i);
                ZoneOffset off = Math.abs(s.tz()) <= 18 * 3600 ? ZoneOffset.ofTotalSeconds(-s.tz()) : ZoneOffset.UTC;
                OffsetDateTime date = OffsetDateTime.ofInstant(Instant.ofEpochSecond(s.time()), off);
                origins[i] = new AnnotateOrigin(ApiSupport.id(s.node()), s.rev(), q.text(s.user()), date, RepoPath.ofBytes(s.path()));
            }
            return new AnnotatedFileImpl(RepoPath.ofBytes(path), ApiSupport.id(q.state().revlog().node(rev)), r.binary(), r.contents(),
                    r.lineStart(), origins, r.originOf(), r.originLine());
        }

        private static HgLookupException rethrow(HgException e)
                throws HgLookupException, HgLimitException, HgCancelledException, HgRepositoryException {
            if (e instanceof HgCancelledException c) {
                throw c;
            }
            if (e instanceof HgLimitException l) {
                throw l;
            }
            if (e instanceof HgLookupException l) {
                throw l;
            }
            if (e instanceof HgRepositoryException r) {
                throw r;
            }
            throw new HgRepositoryException(e.getMessage(), HgErrorKind.IO, e);
        }
    }
}
