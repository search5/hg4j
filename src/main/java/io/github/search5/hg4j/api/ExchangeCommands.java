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

import io.github.search5.hg4j.BookmarkMove;
import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgFormatException;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.exchange.BundleException;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.remote.StreamBundleFile;
import io.github.search5.hg4j.internal.exchange.apply.ApplyJob;
import io.github.search5.hg4j.internal.exchange.apply.ApplyResult;
import io.github.search5.hg4j.internal.exchange.apply.ChangeApplier;
import io.github.search5.hg4j.internal.txn.TxnException;
import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgTransportException;
import io.github.search5.hg4j.internal.exchange.BundleMaker;
import io.github.search5.hg4j.internal.exchange.BundleSelector;
import io.github.search5.hg4j.internal.exchange.BundleSpecException;
import io.github.search5.hg4j.internal.query.ObjectFetch;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.Query;
import io.github.search5.hg4j.internal.query.QueryException;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.model.BundleResult;
import io.github.search5.hg4j.transport.BundleSpec;
import io.github.search5.hg4j.model.PullResult;
import io.github.search5.hg4j.model.CloneBundleRefreshResult;
import io.github.search5.hg4j.model.ForkResult;
import io.github.search5.hg4j.model.UnbundleResult;
import io.github.search5.hg4j.model.UnfetchedObject;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Implementations of the exchange commands (unbundle, bundle, fork, pull, cloneBundles).
 *
 * @implNote Applying changes is done in {@code internal.exchange.apply}.
 */
final class ExchangeCommands {
    private ExchangeCommands() {}

    /** Maps internal exchange exceptions to public ones. The message carries only the application's display name, never server paths. */
    static HgException map(Throwable thrown, @Nullable String displayName) {
        Throwable t = thrown instanceof java.io.UncheckedIOException u ? u.getCause() : thrown;
        if (t instanceof HgException h) {
            return h;
        }
        if (t instanceof RunGuard.Abort a) {
            return a.cancelled;
        }
        String prefix = displayName == null ? "" : displayName + ": ";
        if (t instanceof BundleException b) {
            String text = prefix + (b.detail().isEmpty() ? b.reason().name().toLowerCase(java.util.Locale.ROOT) : b.detail());
            return switch (b.reason()) {
                case LIMIT -> new HgLimitException(text, HgErrorKind.LIMIT_EXCEEDED, b);
                default -> new HgFormatException(text, HgErrorKind.BAD_BUNDLE, b);
            };
        }
        if (t instanceof TxnException e) {
            if (LockStates.isLockedWithOwner(e)) {
                return LockStates.locked(e);
            }
            String text = prefix + e.getMessage();
            return switch (e.kind()) {
                case BAD_BUNDLE, PROTOCOL, BAD_FORMAT -> new HgFormatException(text, e.kind(), e);
                case CANCELLED, TIMEOUT -> new HgCancelledException(e.getMessage(), e.kind());
                case LIMIT_EXCEEDED, TOO_LARGE, TOO_BIG, RESOURCE, BUSY -> new HgLimitException(e.getMessage(), e.kind(), e);
                case UNKNOWN, HIDDEN, AMBIGUOUS -> new HgLookupException(e.getMessage(), e.kind());
                case LOCKED, ABANDONED, ROLLBACK_INCOMPLETE, CORRUPT, NOT_A_REPOSITORY, IO, CONFIG, UNSUPPORTED_REQUIREMENT,
                        ALREADY_EXISTS -> new HgRepositoryException(e.getMessage(), e.kind());
                case AUTH -> new io.github.search5.hg4j.errors.HgAuthException(e.getMessage());
                case ADDRESS_REJECTED -> new io.github.search5.hg4j.errors.HgAddressRejectedException(e.getMessage());
                case TRANSPORT, REMOTE_NOT_FOUND, UNRELATED -> new HgTransportException(e.getMessage(), e.kind(), e);
                default -> new HgRejectedException(e.getMessage(), e.kind(), e);
            };
        }
        HgException w = WriteCommands.map(t);
        return w;
    }

    /** Inputs shared by the exchange commands. */
    abstract static class Base {
        final HgImpl hg;
        @Nullable HgHooks hooks;
        @Nullable Duration timeout;
        @Nullable HgProgressMonitor monitor;
        @Nullable Boolean evolution;

        Base(HgImpl hg) {
            this.hg = hg;
        }

        /** Whether this call exchanges obsolescence markers: its own setting, else the repository handle's. */
        boolean evolution() {
            return evolution != null ? evolution : hg.repo().evolutionExchange();
        }

        long lockWait() throws IOException {
            long ms = io.github.search5.hg4j.internal.write.WriteSupport.lockWait(hg.repo(), hg.environment().limits());
            if (timeout != null) {
                long t = timeout.toMillis();
                ms = ms < 0 ? t : Math.min(ms, t);
            }
            return ms;
        }

        RunGuard guard() {
            return new RunGuard(timeout, monitor);
        }

        void open() {
            if (hg.repo().closed()) {
                throw new IllegalStateException("the repository handle is closed");
            }
        }
    }

    static List<NodeId> ids(List<byte[]> nodes) {
        List<NodeId> out = new ArrayList<>(nodes.size());
        for (byte[] n : nodes) {
            out.add(NodeId.fromBytes(n));
        }
        return out;
    }

    static List<UnfetchedObject> unfetched(List<ObjectFetch.Failure> failures, HgImpl hg) {
        List<UnfetchedObject> out = new ArrayList<>();
        for (ObjectFetch.Failure f : failures) {
            ObjectFetch.Want w = f.want();
            out.add(new UnfetchedObject(w.largefile() ? io.github.search5.hg4j.model.ObjectKind.LARGEFILE
                    : io.github.search5.hg4j.model.ObjectKind.LFS, w.id(), w.size(),
                    io.github.search5.hg4j.internal.common.TextDecoding.decode(w.path(), java.nio.charset.StandardCharsets.ISO_8859_1),
                    w.changeset() == null ? null : NodeId.fromBytes(w.changeset()), switch (f.reason()) {
                        case NO_SOURCE -> UnfetchedObject.Reason.NO_SOURCE;
                        case MISSING_AT_SOURCE -> UnfetchedObject.Reason.MISSING_AT_SOURCE;
                        case MISMATCH -> UnfetchedObject.Reason.MISMATCH;
                        case NOT_AVAILABLE -> UnfetchedObject.Reason.NOT_AVAILABLE;
                        case DISCONNECTED -> UnfetchedObject.Reason.DISCONNECTED;
                    }));
        }
        return out;
    }

    static io.github.search5.hg4j.model.ObsMarkerEffects effects(ApplyJob job) {
        return new io.github.search5.hg4j.model.ObsMarkerEffects(job.obsEffects.newMarkers, job.obsEffects.obsoletedServed);
    }

    static List<BookmarkMove> moves(List<ApplyResult.BookmarkChange> changes) {
        List<BookmarkMove> out = new ArrayList<>();
        for (ApplyResult.BookmarkChange c : changes) {
            out.add(new BookmarkMove(c.name(), c.oldNode() == null ? null : NodeId.fromBytes(c.oldNode()),
                    c.newNode() == null ? null : NodeId.fromBytes(c.newNode())));
        }
        return out;
    }

    // ------------------------------------------------------------------ unbundle
    static final class Unbundle extends Base implements UnbundleCommand {
        private @Nullable Path file;
        private @Nullable InputStream stream;
        private @Nullable String sourceName;
        private boolean secret;
        private boolean verifyReceived = true;
        private final List<ApplyJob.Placement> placements = new ArrayList<>();

        Unbundle(HgImpl hg) {
            super(hg);
        }

        @Override
        public UnbundleCommand setSource(Path file) {
            this.file = file;
            this.stream = null;
            return this;
        }

        @Override
        public UnbundleCommand setSource(InputStream stream) {
            this.stream = stream;
            this.file = null;
            return this;
        }

        @Override
        public UnbundleCommand setSourceName(String displayName) {
            this.sourceName = displayName;
            return this;
        }

        @Override
        public UnbundleCommand setNewAsSecret(boolean secret) {
            this.secret = secret;
            return this;
        }

        @Override
        public UnbundleCommand setVerifyReceived(boolean verify) {
            this.verifyReceived = verify;
            return this;
        }

        @Override
        public UnbundleCommand setBookmark(String name, NodeId target, boolean force) {
            placements.add(new ApplyJob.Placement(name, target.toBytes(), force));
            return this;
        }

        @Override
        public UnbundleCommand setEvolutionExchange(@Nullable Boolean enabled) {
            this.evolution = enabled;
            return this;
        }

        @Override
        public UnbundleCommand setTimeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        @Override
        public UnbundleCommand setProgressMonitor(@Nullable HgProgressMonitor monitor) {
            this.monitor = monitor;
            return this;
        }

        @Override
        public UnbundleCommand setHooks(@Nullable HgHooks hooks) {
            this.hooks = hooks;
            return this;
        }

        @Override
        public UnbundleResult call() throws HgRepositoryException, HgLookupException, HgRejectedException, HgLimitException,
                HgFormatException, HgCancelledException {
            if (file == null && stream == null) {
                throw new IllegalArgumentException("a bundle source is required");
            }
            open();
            Path staged = null;
            StreamBundleFile stream2 = null;
            RunGuard guard = guard();
            try {
                guard.task("unbundle", 0);
                guard.check();
                Path src = file;
                if (src == null) {
                    // A stream is first received into a temporary file on the repository's file system
                    io.github.search5.hg4j.internal.txn.Recovery.removeStalePushSpools(hg.repo().layout());
                    staged = io.github.search5.hg4j.internal.txn.Recovery.newScratchFile(hg.repo().layout().hgDir(), "unbundle");
                    try (OutputStream o = guard.guarded(Files.newOutputStream(staged))) {
                        stream.transferTo(o);
                    }
                    src = staged;
                }
                ExchangeLimits limits = ExchangeLimits.of(hg.environment().limits());
                if (StreamBundleFile.isStreamBundle(src, limits)) {
                    // A stream bundle lays down the source's revlogs and phaseroots as they are; receiving as secret overrides the phase in the file
                    stream2 = StreamBundleFile.stage(src, hg.repo().layout().hgDir(), limits, guard.supplier());
                    if (secret) {
                        stream2.asSecret();
                    }
                }
                ApplyJob job = new ApplyJob(hg.repo(), stream2 == null ? src : null);
                if (stream2 != null) {
                    job.installer = stream2::install;
                    job.installsBundle2 = true;
                }
                job.txnName = "unbundle";
                HgProgressMonitor listener = monitor;
                if (listener != null) {
                    job.output = listener::remoteOutput;
                }
                job.hookSource = "unbundle";
                job.hookUrl = "bundle:" + (sourceName != null ? sourceName : src.toString());
                job.hooks = hooks;
                job.lockWaitMillis = lockWait();
                job.cancelled = guard.supplier();
                job.verifyContent = verifyReceived;
                job.evolutionExchange = evolution();
                job.phaseMode = secret && stream2 == null ? ApplyJob.PhaseMode.SECRET : ApplyJob.PhaseMode.FILE;
                job.placements = List.copyOf(placements);
                ApplyResult r = ChangeApplier.apply(job);
                if (file != null) {
                    guard.update(Files.size(file));
                }
                var missing = ObjectFetch.run(hg.repo().layout(), r.objectWants(), true, null, null, () -> false);
                return new UnbundleResult(ids(r.newNodes()), r.ignoredBookmarkEntries(), unfetched(missing.failures(), hg),
                        moves(r.bookmarkMoves()), effects(job));
            } catch (IOException | RuntimeException e) {
                HgException m = guard.adapt(map(e, sourceName));
                if (m instanceof HgRepositoryException r) {
                    throw r;
                } else if (m instanceof HgLookupException r) {
                    throw r;
                } else if (m instanceof HgRejectedException r) {
                    throw r;
                } else if (m instanceof HgLimitException r) {
                    throw r;
                } else if (m instanceof HgFormatException r) {
                    throw r;
                } else if (m instanceof HgCancelledException r) {
                    throw r;
                }
                throw new HgRejectedException(m.getMessage(), HgErrorKind.USAGE, m);
            } finally {
                guard.finish();
                if (stream2 != null) {
                    try {
                        stream2.close();
                    } catch (IOException ignored) {
                        // cleaning the temporary directory is best effort
                    }
                }
                if (staged != null) {
                    try {
                        io.github.search5.hg4j.internal.txn.Recovery.discardScratch(staged);
                    } catch (IOException ignored) {
                        // cleaning the temporary file is best effort
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ bundle
    static final class Bundle extends Base implements BundleCommand {
        private @Nullable Path output;
        private @Nullable OutputStream sink;
        private @Nullable BundleSpec spec;
        private List<RevisionSelector> revisions = List.of();
        private List<BranchName> branches = List.of();
        private boolean all;
        private List<NodeId> base = List.of();
        private @Nullable Hg destination;
        private @Nullable Path destinationPath;
        private boolean exact;
        private boolean force;
        private boolean obsolescence;

        Bundle(HgImpl hg) {
            super(hg);
        }

        @Override
        public BundleCommand setOutput(Path file) {
            this.output = file;
            return this;
        }

        @Override
        public BundleCommand setSink(OutputStream sink) {
            this.sink = sink;
            return this;
        }

        @Override
        public BundleCommand setSpec(BundleSpec spec) {
            this.spec = spec;
            return this;
        }

        @Override
        public BundleCommand setRevisions(List<RevisionSelector> revisions) {
            this.revisions = List.copyOf(revisions);
            return this;
        }

        @Override
        public BundleCommand setBranches(List<BranchName> branches) {
            this.branches = List.copyOf(branches);
            return this;
        }

        @Override
        public BundleCommand setAll(boolean all) {
            this.all = all;
            return this;
        }

        @Override
        public BundleCommand setBase(List<NodeId> base) {
            this.base = List.copyOf(base);
            return this;
        }

        @Override
        public BundleCommand setDestination(Hg destination) {
            this.destination = destination;
            return this;
        }

        @Override
        public BundleCommand setDestinationPath(Path destination) {
            this.destinationPath = destination;
            return this;
        }

        @Override
        public BundleCommand setExact(boolean exact) {
            this.exact = exact;
            return this;
        }

        @Override
        public BundleCommand setForce(boolean force) {
            this.force = force;
            return this;
        }

        @Override
        public BundleCommand setObsolescence(boolean obsolescence) {
            this.obsolescence = obsolescence;
            return this;
        }

        @Override
        public BundleCommand setEvolutionExchange(@Nullable Boolean enabled) {
            this.evolution = enabled;
            return this;
        }

        @Override
        public BundleCommand setTimeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        @Override
        public BundleCommand setProgressMonitor(@Nullable HgProgressMonitor monitor) {
            this.monitor = monitor;
            return this;
        }

        @Override
        public BundleCommand setHooks(@Nullable HgHooks hooks) {
            this.hooks = hooks;
            return this;
        }

        @Override
        public BundleResult call() throws HgRepositoryException, HgLookupException, HgRejectedException,
                io.github.search5.hg4j.errors.HgTransportException, HgLimitException, HgCancelledException {
            if (output == null && sink == null) {
                throw new IllegalArgumentException("an output file or sink is required");
            }
            open();
            BundleSpec requested = spec != null ? spec : defaultSpec(true);
            OpenRepo dest = null;
            RunGuard guard = guard();
            try {
                guard.task("bundle", 0);
                guard.check();
                if (requested.isStream() && (!all || !revisions.isEmpty() || !branches.isEmpty() || !base.isEmpty()
                        || destination != null || destinationPath != null || exact)) {
                    throw new HgRejectedException("a stream bundle needs all and takes the whole repository", HgErrorKind.USAGE);
                }
                if (all && (destination != null || destinationPath != null)) {
                    throw new HgRejectedException("all cannot be combined with a destination", HgErrorKind.USAGE);
                }
                OpenRepo repo = hg.repo();
                repo.invalidateState();
                if (spec == null) {
                    requested = defaultSpec(repo.layout().has("generaldelta"));
                }
                RepoState st = RepoState.of(repo);
                boolean incl = hg.scope().includesSecret();
                Query q = Query.of(st, hg.scope());
                List<Integer> picked = null;
                if (!revisions.isEmpty() || !branches.isEmpty()) {
                    picked = new ArrayList<>();
                    for (RevisionSelector sel : revisions) {
                        picked.add(ApiSupport.resolve(q, sel).rev());
                    }
                    var heads = st.changelog().branchHeads();
                    for (BranchName b : branches) {
                        var bh = heads.get(b.value());
                        // A branch with no visible head (secret-only included) counts as absent: an empty selection would mean "everything", so it is not passed on
                        List<Integer> mine = new ArrayList<>();
                        if (bh != null) {
                            bh.open().stream().filter(q::visible).forEach(mine::add);
                            if (mine.isEmpty()) {
                                bh.closed().stream().filter(q::visible).forEach(mine::add);
                            }
                        }
                        if (mine.isEmpty()) {
                            throw new QueryException(HgErrorKind.UNKNOWN, "unknown branch '" + b.value() + "'");
                        }
                        picked.addAll(mine);
                    }
                }
                List<byte[]> baseNodes = new ArrayList<>();
                for (NodeId b : all ? List.<NodeId>of() : base) { // all ignores base
                    if (!b.isZero()) {
                        baseNodes.add(b.toBytes());
                    }
                }
                RepoState dst = null;
                if (destination instanceof HgImpl di) {
                    dst = RepoState.of(di.repo());
                } else if (destinationPath != null) {
                    dest = OpenRepo.open(destinationPath, hg.environment());
                    dst = RepoState.of(dest);
                }
                List<byte[]> nodes;
                if (requested.isStream()) {
                    nodes = List.of();
                    if (st.revlog().count() == 0) { // A repository without changesets produces no file, stream bundles included
                        return new BundleResult(requested, false, 0, 0);
                    }
                } else {
                    nodes = BundleSelector.select(st, q::visible, picked, baseNodes, dst, exact, force);
                }
                if (nodes.isEmpty() && !requested.isStream()) {
                    return new BundleResult(requested, false, 0, 0);
                }
                var cl = st.revlog();
                byte[] phases = st.phases();
                if (!requested.isStream()) {
                    io.github.search5.hg4j.internal.hooks.SourceHooks.preoutgoing(repo, hooks, "bundle", guard.supplier());
                }
                io.github.search5.hg4j.internal.exchange.PhaseLookup lookup = node -> phases[cl.find(node)];
                String text = requested.asString();
                boolean specMarkers = text.matches("(?is).*;obsolescence=(1|yes|true|on|always)(;.*)?");
                if (specMarkers && !obsolescence && !evolution()) {
                    // the switch is off: an obsolescence= attribute in the given specification is still taken and the file is made
                    // without markers, as before; only the setter is refused
                    specMarkers = false;
                    text = withoutMarkers(text);
                }
                boolean markers = !requested.isStream() && (obsolescence || specMarkers);
                if (markers && !evolution()) {
                    throw new HgRejectedException("obsolescence markers are not supported", HgErrorKind.USAGE);
                }
                if (markers && requested.version() < 2) {
                    throw new HgRejectedException("obsolescence markers need a bundle2 specification", HgErrorKind.USAGE);
                }
                if (markers) {
                    text = withoutMarkers(text);
                    if (specMarkers || obsolescence) {
                        requested = BundleSpec.parse(requested.asString().concat(specMarkers ? "" : ";obsolescence=yes"));
                    }
                }
                long size;
                io.github.search5.hg4j.internal.exchange.StreamClone.FilePolicy streamPolicy =
                        io.github.search5.hg4j.internal.exchange.StreamClone.FilePolicy.DEFAULT;
                if (requested.isStream()) {
                    var settings = new io.github.search5.hg4j.internal.config.ServerSettings(repo.config().toConfigSet());
                    streamPolicy = new io.github.search5.hg4j.internal.exchange.StreamClone.FilePolicy(settings.phasesPublish(),
                            settings.uncompressedAllowSecret());
                }
                if (output != null) {
                    guard.check();
                    BundleMaker.make(repo.layout(), text, nodes, lookup, output, guard::guarded,
                            io.github.search5.hg4j.internal.txn.LockWait.of(repo, lockWait(), guard.supplier()),
                            repo.environment().strictNodemap(), streamPolicy, markers);
                    size = Files.size(output);
                } else {
                    io.github.search5.hg4j.internal.exchange.BundleSpec internal =
                            io.github.search5.hg4j.internal.exchange.BundleSpec.parse(text, repo.layout().has("generaldelta"))
                                    .forRepository(repo.layout().requirements());
                    java.util.concurrent.atomic.AtomicLong count = new java.util.concurrent.atomic.AtomicLong();
                    OutputStream counted = new java.io.FilterOutputStream(sink) {
                        @Override
                        public void write(int b) throws IOException {
                            out.write(b);
                            count.incrementAndGet();
                        }

                        @Override
                        public void write(byte[] b, int off, int len) throws IOException {
                            out.write(b, off, len);
                            count.addAndGet(len);
                        }
                    };
                    guard.check();
                    BundleMaker.write(repo.layout(), internal, nodes, lookup, guard.guarded(counted),
                            io.github.search5.hg4j.internal.txn.LockWait.of(repo, lockWait(), guard.supplier()),
                            repo.environment().strictNodemap(), streamPolicy, markers);
                    counted.flush();
                    size = count.get();
                }
                io.github.search5.hg4j.internal.hooks.SourceHooks.outgoing(repo, hooks, "bundle",
                        nodes.isEmpty() ? null : nodes.get(0), new io.github.search5.hg4j.internal.hooks.HookLog(), guard.supplier());
                return new BundleResult(requested, true, nodes.size(), size);
            } catch (BundleSelector.UnrelatedException e) {
                throw new HgTransportException("repository is unrelated", HgErrorKind.UNRELATED, e);
            } catch (BundleSpecException e) {
                throw new HgRejectedException(e.getMessage(), e.refusesSecret() ? HgErrorKind.SECRET : HgErrorKind.USAGE, e);
            } catch (HgRejectedException e) {
                throw e;
            } catch (IOException | RuntimeException e) {
                // BundleMaker.make removes the temporary file it was writing; a file that already existed at the destination is left alone
                HgException m = guard.adapt(map(e, null));
                if (m instanceof HgRepositoryException r) {
                    throw r;
                } else if (m instanceof HgLookupException r) {
                    throw r;
                } else if (m instanceof HgRejectedException r) {
                    throw r;
                } else if (m instanceof HgLimitException r) {
                    throw r;
                } else if (m instanceof HgCancelledException r) {
                    throw r;
                } else if (m instanceof HgTransportException r) {
                    throw r;
                }
                throw new HgRejectedException(m.getMessage(), HgErrorKind.USAGE, m);
            } finally {
                guard.finish();
                if (dest != null) {
                    dest.close();
                }
            }
        }

        /** The marker part is written by the maker itself, so the internal parser (which refuses the attribute) gets the text without it. */
        private static String withoutMarkers(String text) {
            // Non-boolean values stay so that the parser rejects them
            return text.replaceAll("(?i);obsolescence(version=[^;]*|=(1|yes|true|on|always|0|no|false|off|never)(?=;|$))", "");
        }

        /** Repositories without generaldelta default to v1, as in Mercurial 7.2. */
        private static BundleSpec defaultSpec(boolean generalDelta) throws HgRejectedException {
            return BundleSpec.parse(generalDelta ? "bzip2-v2" : "bzip2-v1");
        }
    }

    // ------------------------------------------------------------------ pull
    static final class Pull extends Base implements PullCommand {
        private @Nullable String source;
        private List<String> revisions = List.of();
        private List<String> branches = List.of();
        private List<String> bookmarks = List.of();
        private boolean secret;
        private boolean verifyReceived = true;
        private boolean fetch = true;
        private boolean force;
        private final List<ApplyJob.Placement> placements = new ArrayList<>();
        private io.github.search5.hg4j.transport.@Nullable Credentials credentials;
        private io.github.search5.hg4j.spi.@Nullable CredentialsProvider provider;
        private @Nullable String lfsUrl;
        private boolean lfsFromSource;
        private boolean useCloneBundles = true;
        private boolean stream;
        private @Nullable Long maxReceive;

        Pull(HgImpl hg) {
            super(hg);
        }

        @Override
        public PullCommand setSource(String source) {
            this.source = source;
            return this;
        }

        @Override
        public PullCommand setCredentials(io.github.search5.hg4j.transport.Credentials credentials) {
            this.credentials = credentials;
            return this;
        }

        @Override
        public PullCommand setCredentialsProvider(io.github.search5.hg4j.spi.CredentialsProvider provider) {
            this.provider = provider;
            return this;
        }

        @Override
        public PullCommand setRevisions(List<String> revisions) {
            this.revisions = List.copyOf(revisions);
            return this;
        }

        @Override
        public PullCommand setBranches(List<String> branches) {
            this.branches = List.copyOf(branches);
            return this;
        }

        @Override
        public PullCommand setBookmarks(List<String> bookmarks) {
            this.bookmarks = List.copyOf(bookmarks);
            return this;
        }

        @Override
        public PullCommand setNewAsSecret(boolean secret) {
            this.secret = secret;
            return this;
        }

        @Override
        public PullCommand setVerifyReceived(boolean verify) {
            this.verifyReceived = verify;
            return this;
        }

        @Override
        public PullCommand setBookmark(String name, NodeId target, boolean force) {
            placements.add(new ApplyJob.Placement(name, target.toBytes(), force));
            return this;
        }

        @Override
        public PullCommand setFetchObjects(boolean fetch) {
            this.fetch = fetch;
            return this;
        }

        @Override
        public PullCommand setLfsUrl(@Nullable String url) {
            this.lfsUrl = url;
            return this;
        }

        @Override
        public PullCommand setLfsUrlFromSource(boolean fromSource) {
            this.lfsFromSource = fromSource;
            return this;
        }

        @Override
        public PullCommand setUseCloneBundles(boolean use) {
            this.useCloneBundles = use;
            return this;
        }

        @Override
        public PullCommand setStream(boolean stream) {
            this.stream = stream;
            return this;
        }

        @Override
        public PullCommand setForce(boolean force) {
            this.force = force;
            return this;
        }

        @Override
        public PullCommand setMaxReceiveBytes(@Nullable Long maxBytes) {
            this.maxReceive = maxBytes;
            return this;
        }

        @Override
        public PullCommand setEvolutionExchange(@Nullable Boolean enabled) {
            this.evolution = enabled;
            return this;
        }

        @Override
        public PullCommand setTimeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        @Override
        public PullCommand setProgressMonitor(@Nullable HgProgressMonitor monitor) {
            this.monitor = monitor;
            return this;
        }

        @Override
        public PullCommand setHooks(@Nullable HgHooks hooks) {
            this.hooks = hooks;
            return this;
        }

        @Override
        public PullResult call() throws HgRepositoryException, HgLookupException, HgRejectedException, HgLimitException,
                HgTransportException, HgFormatException, HgCancelledException {
            if (source == null) {
                throw new IllegalArgumentException("a source is required");
            }
            open();
            OpenRepo src = null;
            RunGuard guard = guard();
            try {
                guard.task("pull", 0);
                guard.check();
                SourceAddress a = SourceAddress.parse(source, hg);
                if (a.remote()) {
                    return pullRemote(a);
                }
                if (!hg.environment().addressPolicy().allowLocalSources()) {
                    throw new io.github.search5.hg4j.errors.HgAddressRejectedException(
                            "local sources are not allowed (only http, https and ssh sources are accepted)");
                }
                if (!OpenRepo.hasHgDir(a.path())) {
                    throw new HgTransportException("repository not found", HgErrorKind.REMOTE_NOT_FOUND);
                }
                src = OpenRepo.open(a.path(), hg.environment());
                var p = new io.github.search5.hg4j.internal.pull.LocalPull.Params(src, hg.repo());
                p.revisions = revisions;
                p.branches = branches;
                p.fragment = a.fragment();
                p.bookmarks = bookmarks;
                p.force = force;
                p.secret = secret;
                p.verifyReceived = verifyReceived;
                p.fetchObjects = fetch;
                p.placements = List.copyOf(placements);
                p.hookUrl = "file:" + a.path().toAbsolutePath(); // HG_URL for a local source is file:<path>
                p.undoLines = List.of(a.display());
                p.hooks = hooks;
                p.lockWaitMillis = lockWait();
                p.cancelled = guard.supplier();
                p.maxReceiveBytes = maxReceive != null ? maxReceive : hg.environment().limits().receiveMaxBytes();
                p.wrap = guard::guarded;
                var excl = hg.environment().bookmarkExclusion();
                if (excl != null) {
                    p.bookmarkExcluded = excl;
                }
                ApplyResult r = io.github.search5.hg4j.internal.pull.LocalPull.pull(p);
                return toResult(r);
            } catch (IOException | RuntimeException e) {
                HgException m = guard.adapt(e instanceof io.github.search5.hg4j.internal.pull.LocalPull.UnrelatedException u
                        ? new HgTransportException(u.getMessage(), HgErrorKind.UNRELATED, u) : map(e, null));
                if (m instanceof HgRepositoryException r) {
                    throw r;
                } else if (m instanceof HgLookupException r) {
                    throw r;
                } else if (m instanceof HgRejectedException r) {
                    throw r;
                } else if (m instanceof HgLimitException r) {
                    throw r;
                } else if (m instanceof HgFormatException r) {
                    throw r;
                } else if (m instanceof HgCancelledException r) {
                    throw r;
                } else if (m instanceof HgTransportException r) {
                    throw r;
                }
                throw new HgRejectedException(m.getMessage(), HgErrorKind.USAGE, m);
            } catch (HgTransportException | HgRejectedException e) {
                throw e;
            } finally {
                guard.finish();
                if (src != null) {
                    src.close();
                }
            }
        }

        private PullResult pullRemote(SourceAddress a) throws IOException {
            io.github.search5.hg4j.internal.remote.RemoteUrl url = io.github.search5.hg4j.internal.remote.RemoteUrl.parse(a.display());
            var p = new io.github.search5.hg4j.internal.remote.RemotePull.Params(hg.repo(), url);
            p.sourceText = a.display();
            p.policy = hg.environment().addressPolicy();
            p.credentials = credentials;
            p.provider = provider;
            p.revisions = revisions;
            p.fragment = a.fragment();
            p.branches = branches;
            p.bookmarks = bookmarks;
            p.force = force;
            p.secret = secret;
            p.verifyReceived = verifyReceived;
            p.evolutionExchange = evolution();
            p.fetchObjects = fetch;
            p.useCloneBundles = useCloneBundles;
            p.stream = stream;
            p.lfsUrl = lfsUrl;
            p.lfsUrlFromSource = lfsFromSource;
            p.maxReceiveBytes = maxReceive;
            p.timeout = timeout;
            p.cancelled = () -> Thread.currentThread().isInterrupted() || monitor != null && monitor.isCancelled();
            if (monitor != null) {
                p.remoteOutput = monitor::remoteOutput;
            }
            p.hooks = hooks;
            p.placements = List.copyOf(placements);
            p.lockWaitMillis = lockWait();
            var excl = hg.environment().bookmarkExclusion();
            if (excl != null) {
                p.bookmarkExcluded = excl;
            }
            var out = io.github.search5.hg4j.internal.remote.RemotePull.pull(p);
            PullResult r = toResult(out.result());
            var fx = new io.github.search5.hg4j.model.ObsMarkerEffects(p.obsEffects.newMarkers, p.obsEffects.obsoletedServed);
            return new PullResult(r.newNodes(), r.bookmarkMoves(), r.phaseChanges(), r.skippedBookmarks(), r.unfetchedObjects(),
                    out.usedCloneBundle(), fx);
        }

        private PullResult toResult(ApplyResult r) {
            List<PullResult.PhaseChange> pc = new ArrayList<>();
            for (ApplyResult.PhaseChange c : r.phaseChanges()) {
                if (c.oldPhase() < 0) {
                    continue; // a new changeset has no previous phase
                }
                pc.add(new PullResult.PhaseChange(NodeId.fromBytes(c.node()), phase(c.oldPhase()), phase(c.newPhase())));
            }
            List<io.github.search5.hg4j.model.SkippedBookmark> sk = new ArrayList<>();
            for (ApplyResult.SkippedBookmark s : r.skippedBookmarks()) {
                sk.add(new io.github.search5.hg4j.model.SkippedBookmark(s.name(),
                        io.github.search5.hg4j.model.SkippedBookmark.Reason.valueOf(s.reason().name())));
            }
            return new PullResult(ids(r.newNodes()), moves(r.bookmarkMoves()), pc, sk,
                    unfetched(r.objectFailures(), hg), false);
        }

        private static io.github.search5.hg4j.Phase phase(int n) {
            return n == 0 ? io.github.search5.hg4j.Phase.PUBLIC : n == 1 ? io.github.search5.hg4j.Phase.DRAFT
                    : io.github.search5.hg4j.Phase.SECRET;
        }
    }

    /** Source address resolution: fragment, {@code file:} form and whether it is remote. */
    record SourceAddress(boolean remote, Path path, @Nullable String fragment, String display) {
        /**
         * A {@code path://<name>} alias is resolved from {@code [paths]} only when a local source is allowed (the value may be a
         * local path, so it is not resolved where only remote addresses are accepted).
         */
        static SourceAddress parse(String text, HgImpl hg) throws HgRejectedException {
            if (!text.startsWith("path:") || !hg.environment().addressPolicy().allowLocalSources()) {
                return parse(text);
            }
            int hash = text.indexOf('#');
            String name = text.substring(5, hash < 0 ? text.length() : hash);
            name = name.startsWith("//") ? name.substring(2) : name;
            name = name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
            String value = hg.repo().config().get("paths", name);
            if (value == null || value.isEmpty()) {
                throw new HgRejectedException("repository path://" + name + "/ not found", HgErrorKind.REMOTE_NOT_FOUND);
            }
            SourceAddress a = parse(value);
            Path path = a.remote() ? a.path() : hg.repo().layout().hgDir().toAbsolutePath().getParent().resolve(a.path());
            return new SourceAddress(a.remote(), path, hash < 0 ? a.fragment() : text.substring(hash + 1), a.display());
        }

        static SourceAddress parse(String text) throws HgRejectedException {
            for (int i = 0; i < text.length(); i++) {
                if (text.charAt(i) < 0x20 || text.charAt(i) == 0x7f) {
                    throw new HgRejectedException("the source address has control characters", HgErrorKind.USAGE);
                }
            }
            String s = text;
            String fragment = null;
            int hash = s.indexOf('#');
            if (hash >= 0) {
                fragment = s.substring(hash + 1);
                s = s.substring(0, hash);
            }
            // Mercurial 7.2 recognizes only lower-case schemes (HTTP:// and FILE:/// are taken as paths and give "not found")
            String lower = s;
            boolean url = s.startsWith("http://") || s.startsWith("https://") || s.startsWith("ssh://") || s.startsWith("file://");
            if (fragment != null && fragment.isEmpty()) {
                if (url) { // An empty fragment on a URL makes the whole address wrong; on a plain path it equals no fragment (Mercurial 7.2)
                    throw new HgRejectedException("the address does not appear to be an hg repository", HgErrorKind.REMOTE_NOT_FOUND);
                }
                fragment = null;
            }
            // Mercurial 7.2: the fragment of a URL (http, https, ssh, file://) is percent-decoded (`#%30` is revision 0); that of a plain path is kept as is
            if (fragment != null && (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("ssh://")
                    || lower.startsWith("file://"))) {
                fragment = new String(io.github.search5.hg4j.internal.exchange.UrlQuote
                        .unquote(fragment.getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8);
            }
            if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("ssh://")) {
                return new SourceAddress(true, Path.of("."), fragment, s);
            }
            if (lower.startsWith("path://") || lower.startsWith("path:")) {
                throw new io.github.search5.hg4j.errors.HgRejectedException("path:// aliases are not resolved",
                        HgErrorKind.USAGE);
            }
            String p = s;
            if (lower.startsWith("file://")) {
                String rest = s.substring(7);
                int slash = rest.indexOf('/');
                String host = slash < 0 ? rest : rest.substring(0, slash);
                if (!host.isEmpty() && !host.equals("localhost")) {
                    throw new HgRejectedException("file:// URLs can only refer to localhost", HgErrorKind.USAGE);
                }
                p = slash < 0 ? "" : rest.substring(slash);
            } else if (lower.startsWith("file:")) {
                p = s.substring(5);
            }
            return new SourceAddress(false, Path.of(p), fragment, s);
        }
    }

    // ------------------------------------------------------------------ fork
    static final class Fork extends Base implements ForkCommand {
        private @Nullable Path destination;
        private @Nullable String displayName;

        Fork(HgImpl hg) {
            super(hg);
        }

        @Override
        public ForkCommand setDestination(Path destination) {
            this.destination = destination;
            return this;
        }

        @Override
        public ForkCommand setDestinationName(String displayName) {
            this.displayName = displayName;
            return this;
        }

        @Override
        public ForkCommand setTimeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        @Override
        public ForkCommand setProgressMonitor(@Nullable HgProgressMonitor monitor) {
            this.monitor = monitor;
            return this;
        }

        @Override
        public ForkCommand setHooks(@Nullable HgHooks hooks) {
            this.hooks = hooks;
            return this;
        }

        @Override
        public ForkResult call() throws HgRepositoryException, HgRejectedException, HgCancelledException {
            if (destination == null) {
                throw new IllegalArgumentException("a destination is required");
            }
            open();
            RunGuard guard = guard();
            try {
                guard.task("fork", 0);
                guard.check();
                var req = new io.github.search5.hg4j.internal.fork.Forker.Request(hg.repo(), destination);
                req.hooks = hooks;
                req.lockWaitMillis = lockWait();
                req.cancelled = guard.supplier();
                var excl = hg.environment().bookmarkExclusion();
                if (excl != null) {
                    req.bookmarkExcluded = excl;
                }
                var out = io.github.search5.hg4j.internal.fork.Forker.fork(req);
                guard.update(out.changesetCount());
                return new ForkResult(out.hardLinked(), out.changesetCount(), unfetched(out.failures(), hg));
            } catch (IOException | RuntimeException e) {
                String prefix = displayName == null ? "" : displayName + ": ";
                HgException m = guard.adapt(map(e, null));
                if (e instanceof io.github.search5.hg4j.internal.fork.Forker.NotEmptyException) {
                    throw new HgRepositoryException(displayName == null ? "destination is not empty"
                            : "destination '" + displayName + "' is not empty", HgErrorKind.ALREADY_EXISTS);
                }
                if (m instanceof HgRepositoryException r) {
                    throw r;
                } else if (m instanceof HgRejectedException r) {
                    throw r;
                } else if (m instanceof HgCancelledException r) {
                    throw r;
                }
                throw new HgRepositoryException(prefix + m.getMessage(), HgErrorKind.IO, m);
            } finally {
                guard.finish();
            }
        }
    }

    // ------------------------------------------------------------------ clone bundle check
    static final class CloneBundles extends Base implements CloneBundlesCommand {
        CloneBundles(HgImpl hg) {
            super(hg);
        }

        @Override
        public CloneBundlesCommand setTimeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        @Override
        public CloneBundlesCommand setProgressMonitor(@Nullable HgProgressMonitor monitor) {
            this.monitor = monitor;
            return this;
        }

        @Override
        public CloneBundleRefreshResult call() throws HgRepositoryException, HgRejectedException, HgCancelledException {
            open();
            RunGuard guard = guard();
            try {
                guard.task("cloneBundles", 0);
                guard.check();
                var env = hg.environment();
                var r = io.github.search5.hg4j.internal.clonebundle.CloneBundleRefresher.refresh(hg.repo(),
                        env.cloneBundlePublisher(), "repository", guard.supplier(), guard::guarded);
                return new CloneBundleRefreshResult(r.created(), r.removed(), r.skipped());
            } catch (IOException | RuntimeException e) {
                HgException m = guard.adapt(map(e, null));
                if (m instanceof HgRepositoryException r) {
                    throw r;
                } else if (m instanceof HgRejectedException r) {
                    throw r;
                } else if (m instanceof HgCancelledException r) {
                    throw r;
                }
                throw new HgRejectedException(m.getMessage(), HgErrorKind.USAGE, m);
            } finally {
                guard.finish();
            }
        }
    }
}
