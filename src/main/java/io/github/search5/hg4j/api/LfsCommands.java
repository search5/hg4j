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

import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgTransportException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.lfs.LargefileDir;
import io.github.search5.hg4j.internal.lfs.LfsPointer;
import io.github.search5.hg4j.internal.query.LfsFiles;
import io.github.search5.hg4j.internal.query.ObjectFetch;
import io.github.search5.hg4j.internal.query.Query;
import io.github.search5.hg4j.lfs.LfsMode;
import io.github.search5.hg4j.lfs.LfsObjectState;
import io.github.search5.hg4j.model.FetchObjectsResult;
import io.github.search5.hg4j.model.LfsFile;
import io.github.search5.hg4j.model.ObjectKind;
import io.github.search5.hg4j.model.ObjectRef;
import io.github.search5.hg4j.model.UnfetchedObject;
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.spi.CredentialsProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;

/**
 * Implementations of the LFS commands ({@code lfsFiles}, {@code fetchObjects}).
 *
 * @implNote Delegates to {@code internal.query} and {@code internal.lfs}.
 */
final class LfsCommands {
    private LfsCommands() {}

    static final class Files implements LfsFilesCommand {
        private final HgImpl hg;
        private @Nullable RevisionSelector revision;
        private LfsMode mode = LfsMode.CHANGED_BY;
        private boolean includeDeleted;
        private boolean checkObjects;

        Files(HgImpl hg) {
            this.hg = hg;
        }

        @Override
        public LfsFilesCommand setRevision(RevisionSelector revision) {
            this.revision = revision;
            return this;
        }

        @Override
        public LfsFilesCommand setRevision(NodeId revision) {
            this.revision = revision == null ? null : new RevisionSelector.Node(revision);
            return this;
        }

        @Override
        public LfsFilesCommand setMode(LfsMode mode) {
            this.mode = mode;
            return this;
        }

        @Override
        public LfsFilesCommand setIncludeDeleted(boolean includeDeleted) {
            this.includeDeleted = includeDeleted;
            return this;
        }

        @Override
        public LfsFilesCommand setCheckObjects(boolean checkObjects) {
            this.checkObjects = checkObjects;
            return this;
        }

        @Override
        public List<LfsFile> call() throws HgLookupException, HgRepositoryException {
            if (revision == null) {
                throw new IllegalArgumentException("a revision is required");
            }
            try {
                Query q = hg.query();
                int rev = ApiSupport.resolve(q, revision).rev();
                if (rev < 0) {
                    return List.of(); // The null node and the null revision have no files (like manifest; Mercurial's files -r null is empty too)
                }
                List<LfsFiles.Item> items = mode == LfsMode.ALL ? LfsFiles.all(q, rev, checkObjects)
                        : LfsFiles.changedBy(q, rev, includeDeleted, checkObjects);
                List<LfsFile> out = new ArrayList<>(items.size());
                for (LfsFiles.Item i : items) {
                    String path = q.text(i.path());
                    if (i.deleted()) {
                        out.add(new LfsFile(path, null, null, true, LfsObjectState.NOT_CHECKED));
                    } else {
                        LfsObjectState state = i.present() == null ? LfsObjectState.NOT_CHECKED
                                : i.present() ? LfsObjectState.PRESENT : LfsObjectState.MISSING;
                        out.add(new LfsFile(path, i.oid(), i.size(), false, state));
                    }
                }
                return List.copyOf(out);
            } catch (IOException | RuntimeException e) {
                throw ReadCommands.lookup(e);
            }
        }
    }

    /** {@code Hg.fetchObjects()}: fills missing objects from a local source repository, or lists the missing ones without connecting. */
    static final class Fetch implements FetchObjectsCommand {
        private final HgImpl hg;
        private @Nullable String source;
        private @Nullable Hg sourceRepository;
        private @Nullable List<NodeId> changesets;
        private @Nullable List<ObjectRef> objects;
        private boolean listOnly;
        private @Nullable Duration timeout;
        private @Nullable HgProgressMonitor monitor;
        private @Nullable Credentials credentials;
        private @Nullable CredentialsProvider provider;
        private @Nullable String lfsUrl;
        private @Nullable Long maxReceive;

        Fetch(HgImpl hg) {
            this.hg = hg;
        }

        @Override
        public FetchObjectsCommand setSource(String source) {
            this.source = source;
            return this;
        }

        @Override
        public FetchObjectsCommand setSourceRepository(Hg source) {
            this.sourceRepository = source;
            return this;
        }

        @Override
        public FetchObjectsCommand setCredentials(Credentials credentials) {
            this.credentials = credentials;
            return this;
        }

        @Override
        public FetchObjectsCommand setCredentialsProvider(CredentialsProvider provider) {
            this.provider = provider;
            return this;
        }

        @Override
        public FetchObjectsCommand setLfsUrl(String url) {
            this.lfsUrl = url;
            return this;
        }

        @Override
        public FetchObjectsCommand setChangesets(List<NodeId> changesets) {
            this.changesets = List.copyOf(changesets);
            return this;
        }

        @Override
        public FetchObjectsCommand setObjects(List<ObjectRef> objects) {
            this.objects = List.copyOf(objects);
            return this;
        }

        @Override
        public FetchObjectsCommand setListOnly(boolean listOnly) {
            this.listOnly = listOnly;
            return this;
        }

        @Override
        public FetchObjectsCommand setMaxReceiveBytes(@Nullable Long maxBytes) {
            this.maxReceive = maxBytes;
            return this;
        }

        @Override
        public FetchObjectsCommand setTimeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        @Override
        public FetchObjectsCommand setProgressMonitor(@Nullable HgProgressMonitor monitor) {
            this.monitor = monitor;
            return this;
        }

        @Override
        public FetchObjectsResult call() throws HgRepositoryException, HgLookupException, HgRejectedException,
                HgLimitException, HgTransportException, HgCancelledException {
            // Check name formats first: a malformed name is never used in a path or address
            Set<String> wantedLfs = new HashSet<>();
            Set<String> wantedLarge = new HashSet<>();
            if (objects != null) {
                for (ObjectRef o : objects) {
                    boolean ok = o.kind() == ObjectKind.LFS ? LfsPointer.isOid(o.id()) : LargefileDir.isHash(o.id());
                    if (!ok) {
                        throw new HgRejectedException("malformed object name", HgErrorKind.USAGE);
                    }
                    (o.kind() == ObjectKind.LFS ? wantedLfs : wantedLarge).add(o.id());
                }
            }
            HgImpl src = null;
            if (!listOnly) {
                if (sourceRepository == null && source == null) {
                    throw new IllegalArgumentException("a source is required");
                }
                if (sourceRepository == null) {
                    return fetchFromAddress(wantedLfs, wantedLarge);
                }
                if (!(sourceRepository instanceof HgImpl h)) {
                    throw new IllegalArgumentException("the source repository must be a handle opened by this library");
                }
                if (h.scope().includesSecret() || h.scope().includesHidden()) {
                    // Only objects referenced by changesets the source shows are moved, so a secret-including handle cannot be a source
                    throw new HgRejectedException("the source repository must be a default-scope handle", HgErrorKind.USAGE);
                }
                src = h;
            }
            try {
                Query q = hg.query();
                int[] revs = null;
                if (changesets != null) {
                    revs = new int[changesets.size()];
                    for (int i = 0; i < revs.length; i++) {
                        revs[i] = q.resolveNode(changesets.get(i).toBytes()).rev();
                    }
                }
                List<ObjectFetch.Want> wants = ObjectFetch.scan(q.state(), revs);
                if (objects != null) {
                    wants = narrow(wants, wantedLfs, wantedLarge);
                }
                ObjectFetch.Result r = runLocal(wants, listOnly, src);
                List<UnfetchedObject> failed = new ArrayList<>();
                for (ObjectFetch.Failure f : r.failures()) {
                    ObjectFetch.Want w = f.want();
                    failed.add(new UnfetchedObject(w.largefile() ? ObjectKind.LARGEFILE : ObjectKind.LFS, w.id(), w.size(),
                            q.text(w.path()), w.changeset() == null ? null : NodeId.fromBytes(w.changeset()), reason(f.reason())));
                }
                return new FetchObjectsResult(r.fetchedCount(), r.fetchedBytes(), List.copyOf(failed));
            } catch (IOException | RuntimeException e) {
                HgLookupException l = ReadCommands.lookup(e);
                throw l;
            }
        }

        /** Fetches from a source given as address text (local path, http, https or ssh). */
        private FetchObjectsResult fetchFromAddress(Set<String> wantedLfs, Set<String> wantedLarge)
                throws HgRepositoryException, HgLookupException, HgRejectedException, HgLimitException, HgTransportException,
                HgCancelledException {
            ExchangeCommands.SourceAddress a = ExchangeCommands.SourceAddress.parse(source, hg);
            try {
                if (!a.remote()) {
                    if (!hg.environment().addressPolicy().allowLocalSources()) {
                        throw new io.github.search5.hg4j.errors.HgAddressRejectedException(
                                "local sources are not allowed (only http, https and ssh sources are accepted)");
                    }
                    try (Hg local = Hg.open(a.path(), io.github.search5.hg4j.OpenOptions.defaults().environment(hg.environment()))) {
                        return fetchWith(local, wantedLfs, wantedLarge);
                    }
                }
                Query q = hg.query();
                int[] revs = null;
                if (changesets != null) {
                    revs = new int[changesets.size()];
                    for (int i = 0; i < revs.length; i++) {
                        revs[i] = q.resolveNode(changesets.get(i).toBytes()).rev();
                    }
                }
                List<ObjectFetch.Want> wants = ObjectFetch.scan(q.state(), revs);
                if (objects != null) {
                    wants = narrow(wants, wantedLfs, wantedLarge);
                }
                var url = io.github.search5.hg4j.internal.remote.RemoteUrl.parse(a.display());
                var p = new io.github.search5.hg4j.internal.remote.RemotePull.Params(hg.repo(), url);
                p.policy = hg.environment().addressPolicy();
                p.credentials = credentials;
                p.provider = provider;
                p.lfsUrl = lfsUrl;
                p.maxReceiveBytes = maxReceive;
                p.timeout = timeout;
                p.cancelled = () -> Thread.currentThread().isInterrupted() || monitor != null && monitor.isCancelled();
                if (monitor != null) {
                    p.remoteOutput = monitor::remoteOutput;
                }
                ObjectFetch.Result r = io.github.search5.hg4j.internal.remote.RemotePull.fetchObjects(p, wants);
                List<UnfetchedObject> failed = new ArrayList<>();
                for (ObjectFetch.Failure f : r.failures()) {
                    ObjectFetch.Want w = f.want();
                    failed.add(new UnfetchedObject(w.largefile() ? ObjectKind.LARGEFILE : ObjectKind.LFS, w.id(), w.size(),
                            q.text(w.path()), w.changeset() == null ? null : NodeId.fromBytes(w.changeset()), reason(f.reason())));
                }
                return new FetchObjectsResult(r.fetchedCount(), r.fetchedBytes(), List.copyOf(failed));
            } catch (IOException | RuntimeException e) {
                HgException m = ExchangeCommands.map(e, null);
                if (m instanceof HgTransportException r) {
                    throw r;
                } else if (m instanceof HgCancelledException r) {
                    throw r;
                } else if (m instanceof HgLimitException r) {
                    throw r;
                } else if (m instanceof HgRejectedException r) {
                    throw r;
                } else if (m instanceof HgRepositoryException r) {
                    throw r;
                }
                throw ReadCommands.lookup(e);
            }
        }

        private FetchObjectsResult fetchWith(Hg local, Set<String> wantedLfs, Set<String> wantedLarge)
                throws IOException, HgRepositoryException, HgCancelledException {
            HgImpl h = (HgImpl) local;
            Query q = hg.query();
            int[] revs = null;
            if (changesets != null) {
                revs = new int[changesets.size()];
                for (int i = 0; i < revs.length; i++) {
                    revs[i] = q.resolveNode(changesets.get(i).toBytes()).rev();
                }
            }
            List<ObjectFetch.Want> wants = ObjectFetch.scan(q.state(), revs);
            if (objects != null) {
                wants = narrow(wants, wantedLfs, wantedLarge);
            }
            ObjectFetch.Result r = runLocal(wants, false, h);
            List<UnfetchedObject> failed = new ArrayList<>();
            for (ObjectFetch.Failure f : r.failures()) {
                ObjectFetch.Want w = f.want();
                failed.add(new UnfetchedObject(w.largefile() ? ObjectKind.LARGEFILE : ObjectKind.LFS, w.id(), w.size(),
                        q.text(w.path()), w.changeset() == null ? null : NodeId.fromBytes(w.changeset()), reason(f.reason())));
            }
            return new FetchObjectsResult(r.fetchedCount(), r.fetchedBytes(), List.copyOf(failed));
        }

        /** Fetches from a local source (or only lists). A deadline or cancellation stops the whole job. */
        private ObjectFetch.Result runLocal(List<ObjectFetch.Want> wants, boolean listOnly, @Nullable HgImpl src)
                throws IOException, HgRepositoryException, HgCancelledException {
            long deadline = timeout == null ? Long.MAX_VALUE : System.nanoTime() + timeout.toNanos();
            boolean[] timedOut = new boolean[1];
            BooleanSupplier stop = () -> {
                if (System.nanoTime() > deadline) {
                    timedOut[0] = true;
                }
                return timedOut[0] || Thread.currentThread().isInterrupted() || monitor != null && monitor.isCancelled();
            };
            ObjectFetch.Result r = ObjectFetch.run(hg.repo().layout(), wants, listOnly, src == null ? null : src.query(),
                    src == null ? null : src.repo().layout(), stop);
            if (stop.getAsBoolean()) {
                throw timedOut[0] ? new HgCancelledException("the deadline passed", HgErrorKind.TIMEOUT)
                        : new HgCancelledException("cancelled", HgErrorKind.CANCELLED);
            }
            return r;
        }

        private static List<ObjectFetch.Want> narrow(List<ObjectFetch.Want> wants, Set<String> lfs, Set<String> large) {
            List<ObjectFetch.Want> out = new ArrayList<>();
            Set<String> found = new HashSet<>();
            for (ObjectFetch.Want w : wants) {
                if (w.id() != null && (w.largefile() ? large : lfs).contains(w.id())) {
                    out.add(w);
                    found.add((w.largefile() ? "L" : "S") + w.id());
                }
            }
            // A name no changeset refers to cannot be shown to be referenced by a visible changeset, so it stays unfetched
            for (String id : lfs) {
                if (!found.contains("S" + id)) {
                    out.add(new ObjectFetch.Want(false, id, -1, new byte[0], null));
                }
            }
            for (String id : large) {
                if (!found.contains("L" + id)) {
                    out.add(new ObjectFetch.Want(true, id, -1, new byte[0], null));
                }
            }
            return out;
        }

        private static UnfetchedObject.Reason reason(ObjectFetch.Reason r) {
            return switch (r) {
                case NO_SOURCE -> UnfetchedObject.Reason.NO_SOURCE;
                case MISSING_AT_SOURCE -> UnfetchedObject.Reason.MISSING_AT_SOURCE;
                case MISMATCH -> UnfetchedObject.Reason.MISMATCH;
                case NOT_AVAILABLE -> UnfetchedObject.Reason.NOT_AVAILABLE;
                case DISCONNECTED -> UnfetchedObject.Reason.DISCONNECTED;
            };
        }
    }
}
