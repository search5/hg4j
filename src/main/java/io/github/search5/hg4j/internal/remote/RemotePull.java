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
package io.github.search5.hg4j.internal.remote;

import io.github.search5.hg4j.internal.txn.Recovery;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.exchange.Bundle2Caps;
import io.github.search5.hg4j.internal.exchange.BundleReader;
import io.github.search5.hg4j.internal.exchange.ChangegroupReader;
import io.github.search5.hg4j.internal.exchange.DeltaEntry;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.exchange.PartPayloads;
import io.github.search5.hg4j.internal.exchange.Segment;
import io.github.search5.hg4j.internal.exchange.UrlQuote;
import io.github.search5.hg4j.internal.exchange.apply.ApplyJob;
import io.github.search5.hg4j.internal.exchange.apply.ApplyResult;
import io.github.search5.hg4j.internal.exchange.apply.ChangeApplier;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.spi.CredentialsProvider;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.RemoteAddress;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;

/**
 * Pulls from a remote (HTTP or SSH) source.
 *
 * <p>The receiving work (discovery and data transfer) is finished into temporary files first. Only then does the
 * change-applying core take the repository lock and apply everything in one transaction. Only read commands are sent to the
 * remote.
 *
 * @implNote The flow is: resolve names ({@code -r}, {@code -b}, {@code -B}, {@code #fragment}) on the remote; try a clone bundle
 *     for an empty repository with no selection; then receive through one of three paths, a stream clone (only if enabled,
 *     nothing selected, not secret, no bookmark placements, not a share, and an empty target), {@code getbundle} (modern
 *     discovery with {@code known}, or the legacy discovery without it), or the legacy {@code changegroup} commands for servers
 *     without {@code getbundle}. Everything received is staged in a bundle2 file in the repository's spool area. The
 *     whole operation runs under one {@link Watchdog}; the received-byte counter (response bodies, clone bundles, and LFS
 *     objects included) enforces the receive limit with {@code LIMIT_EXCEEDED}. The overall deadline is the command's timeout or,
 *     if absent, the remote-timeout limit; each read is limited by the read timeout. Phases of received changesets come from
 *     {@code phase-heads} parts, from {@code listkeys phases} on older servers (everything is public if the server cannot
 *     tell), and {@code secret} entries are ignored so a received changeset never becomes more secret than the remote says.
 */
public final class RemotePull {
    private RemotePull() {}

    /**
     * Input of a pull. Fields are public and mutable; set them before calling {@link #pull(Params)}.
     *
     * <p>Defaults: pull everything, verify content hashes, fetch objects, use clone bundles, no stream clone, the lock wait is
     * ten minutes, and no cancellation.
     */
    public static final class Params {
        /** Repository that receives the changesets. */
        public final OpenRepo target;
        /** The remote source address. */
        public final RemoteUrl url;
        /** The source address as the user wrote it (without fragment); used verbatim to compare with {@code [paths]} aliases. */
        public @Nullable String sourceText;
        /** Address policy applied before every connection. */
        public AddressPolicy policy = AddressPolicy.defaults();
        /** Credentials given by the application; used before the provider and the configuration. */
        public @Nullable Credentials credentials;
        /** Supplies credentials on demand after a {@code 401}; consulted after {@link #credentials}. */
        public @Nullable CredentialsProvider provider;
        /** Revision names to pull (resolved on the remote). */
        public List<String> revisions = List.of();
        /** Branch names to pull. */
        public List<String> branches = List.of();
        /** Remote bookmarks to pull and import. */
        public List<String> bookmarks = List.of();
        /** The {@code #fragment} of the address: the heads of that branch if it names a branch, otherwise a revision name. */
        public @Nullable String fragment;
        /** Allows pulling from an unrelated repository. */
        public boolean force;
        /** Receives the changesets as {@code secret} and does not import remote bookmarks. */
        public boolean secret;
        /** Whether the content hash of every received revision is recomputed. */
        public boolean verifyReceived = true;
        /** Whether obsolescence markers are asked for and applied. */
        public boolean evolutionExchange;
        /** Set by the pull: what the received markers changed. */
        public ApplyJob.ObsEffects obsEffects = new ApplyJob.ObsEffects();
        /** Whether LFS and largefile objects of the received changesets are fetched. */
        public boolean fetchObjects = true;
        /** Whether clone bundles may be used (also needs {@code ui.clonebundles}). */
        public boolean useCloneBundles = true;
        /** Whether a stream clone is allowed; the application must enable it, because a stream cannot be content-verified. */
        public boolean stream;
        /** LFS server URL given by the application; takes precedence over the configuration. */
        public @Nullable String lfsUrl;
        /** If true, the {@code lfs.url} setting is ignored and the source's own LFS endpoint is used. */
        public boolean lfsUrlFromSource;
        /** Receive limit in bytes for this call; {@code null} uses the configured {@code receiveMaxBytes} limit. */
        public @Nullable Long maxReceiveBytes;
        /** Counter of the total bytes received by this operation. HTTP connections other than the source (LFS objects of an SSH source, clone bundles) are counted here too. */
        Peer.Counter received = n -> { };
        /** Overall deadline of the operation; {@code null} uses the remote-timeout limit. */
        public @Nullable Duration timeout;
        /** Polled during the work; {@code true} cancels the pull. */
        public BooleanSupplier cancelled = () -> false;
        /** Receives the {@code remote: } lines the remote printed (called on the command's thread). */
        public java.util.function.Consumer<String> remoteOutput = line -> { };
        /** Application hooks to run; {@code null} for none. */
        public @Nullable HgHooks hooks;
        /** Bookmark names for which this predicate is true are not imported. */
        public Predicate<String> bookmarkExcluded = n -> false;
        /** Bookmarks to place in the same transaction. */
        public List<ApplyJob.Placement> placements = List.of();
        /** Maximum time to wait for the target lock, in milliseconds. */
        public long lockWaitMillis = 600_000;

        /**
         * Creates parameters with default values.
         *
         * @param target repository that receives the changesets
         * @param url the remote source address
         */
        public Params(OpenRepo target, RemoteUrl url) {
            this.target = target;
            this.url = url;
        }
    }

    /**
     * Result of a pull.
     *
     * @param result the result of the apply step
     * @param usedCloneBundle whether a clone bundle supplied part of the data
     */
    public record Outcome(ApplyResult result, boolean usedCloneBundle) {}

    /**
     * Receives from the remote and applies the changesets.
     *
     * @param p pull parameters
     * @return the apply result and whether a clone bundle was used
     * @throws IOException on failure, with kinds such as {@code TRANSPORT}, {@code AUTH}, {@code ADDRESS_REJECTED},
     *     {@code TIMEOUT}, {@code CANCELLED}, {@code LIMIT_EXCEEDED}, {@code UNRELATED}, {@code UNKNOWN}, {@code BAD_BUNDLE},
     *     {@code CONFIG}, or {@code USAGE}
     * @apiNote On failure the target repository is unchanged. The deadline, the read timeout, the receive limit, and the
     *     response-buffer limit are taken from the environment's {@code HgLimits} unless {@link Params#timeout} or
     *     {@link Params#maxReceiveBytes} override them. A deadline or cancellation seen while a read is blocked is reported as
     *     {@code TIMEOUT} or {@code CANCELLED} rather than as the underlying I/O error.
     */
    public static Outcome pull(Params p) throws IOException {
        HgLimits limits = p.target.environment().limits();
        long respMax = limits.remoteResponseBufferMaxBytes();
        Long receiveMax = p.maxReceiveBytes != null ? p.maxReceiveBytes : limits.receiveMaxBytes();
        long total = total(p, limits);
        Watchdog wd = new Watchdog(total, Math.max(1, limits.readTimeout().toMillis()), p.cancelled);
        long[] counter = {0};
        Peer.Counter received = n -> {
            counter[0] += n;
            if (receiveMax != null && counter[0] > receiveMax) {
                throw new RemoteException(HgErrorKind.LIMIT_EXCEEDED, "the received data exceeds the limit");
            }
        };
        p.received = received;
        try (Peer peer = openPeer(p, wd, received, respMax)) {
            Outcome done = run(p, peer, wd, respMax, limits);
            peer.finish();
            return done;
        } catch (IOException e) {
            throw wd.tripped() ? wd.translate(e) : e;
        } finally {
            wd.close();
        }
    }

    /** Overall deadline in milliseconds (0 for none): the command's deadline, or else the default remote-operation deadline. */
    private static long total(Params p, HgLimits limits) {
        java.time.Duration d = p.timeout != null ? p.timeout : limits.remoteTimeout();
        return d == null ? 0 : Math.max(1, d.toMillis());
    }

    /**
     * Fetches only objects from the source; changesets, phases, and bookmarks are untouched.
     *
     * @param p pull parameters (target, URL, policy, credentials, limits)
     * @param wants the objects to fetch
     * @return the number and size of fetched objects and a failure entry for each object not fetched
     * @throws IOException {@code CANCELLED}, {@code TIMEOUT}, {@code LIMIT_EXCEEDED}, or an invalid configuration; other
     *     failures are reported per object
     * @implNote Largefiles are wire commands ({@code statlfile}, {@code getlfile}), so the capabilities are asked first for
     *     both HTTP and SSH; with LFS objects only, a lazily opened HTTP connection is used that does not ask for
     *     capabilities. A failure swallowed for a single object still fails the operation if the total receive limit was
     *     exceeded.
     */
    public static io.github.search5.hg4j.internal.query.ObjectFetch.Result fetchObjects(Params p,
            List<io.github.search5.hg4j.internal.query.ObjectFetch.Want> wants) throws IOException {
        HgLimits limits = p.target.environment().limits();
        long total = total(p, limits);
        Watchdog wd = new Watchdog(total, Math.max(1, limits.readTimeout().toMillis()), p.cancelled);
        Long receiveMax = p.maxReceiveBytes != null ? p.maxReceiveBytes : limits.receiveMaxBytes();
        long[] counter = {0};
        Peer.Counter received = n -> {
            counter[0] += n;
            if (receiveMax != null && counter[0] > receiveMax) {
                throw new RemoteException(HgErrorKind.LIMIT_EXCEEDED, "the received data exceeds the limit");
            }
        };
        p.received = received;
        boolean needWire = wants.stream().anyMatch(w -> w.largefile()) && !p.url.scheme().equals("file");
        try (Peer peer = needWire ? openPeer(p, wd, received, limits.remoteResponseBufferMaxBytes())
                : lazyHttp(p, wd, received, limits.remoteResponseBufferMaxBytes())) {
            var fetched = RemoteObjects.fetch(p, peer, wants, wd);
            // a failure swallowed per object still counts if the total receive limit was exceeded
            received.add(0);
            peer.finish();
            return fetched;
        } catch (IOException e) {
            throw wd.tripped() ? wd.translate(e) : e;
        } finally {
            wd.close();
        }
    }

    /** An HTTP connection that does not ask for capabilities (used only to fetch objects). */
    private static Peer lazyHttp(Params p, Watchdog wd, Peer.Counter received, long respMax) throws IOException {
        HgLimits limits = p.target.environment().limits();
        return new HttpPeer(p.url, new AddressGuard(p.policy), wd, received, loginSource(p), limits.connectTimeout(),
                limits.readTimeout(), respMax, RemoteSecurity.from(p.target.config()));
    }

    /** Opens the connection: SSH (address check, key login, handshake) or HTTP (capabilities); the connection is closed if opening fails. */
    private static Peer openPeer(Params p, Watchdog wd, Peer.Counter received, long respMax) throws IOException {
        HgLimits limits = p.target.environment().limits();
        AddressGuard guard = new AddressGuard(p.policy);
        RemoteUrl url = p.url;
        if (url.scheme().equals("ssh")) {
            var target = guard.check("ssh", url.host(), url.port(), url.path());
            SshPeer ssh = new SshPeer(url, wd, received, respMax, p.remoteOutput);
            String remoteCmd = p.target.config().get("ui", "remotecmd");
            String cmd = remoteCommand(remoteCmd, url.path());
            ssh.open(target, RemoteCredentials.of(p.credentials), cmd, limits.connectTimeout());
            return ssh;
        }
        HttpPeer http = new HttpPeer(url, guard, wd, received, loginSource(p), limits.connectTimeout(), limits.readTimeout(), respMax,
                RemoteSecurity.from(p.target.config()));
        try {
            http.open();
        } catch (IOException | RuntimeException e) {
            http.close();
            throw e;
        }
        return http;
    }

    /** Builds the command line run on the remote: {@code <remotecmd> -R <quoted path> serve --stdio}. */
    static String remoteCommand(@org.jspecify.annotations.Nullable String remoteCmd, String path) {
        // as in Mercurial 7.2: only an empty value means the default hg; any other value is quoted like the path as one program name,
        // even with spaces or shell metacharacters, and is not trimmed, so the value is never interpreted as a shell command
        return (remoteCmd == null || remoteCmd.isEmpty() ? "hg" : shellQuote(remoteCmd)) + " -R " + shellQuote(path) + " serve --stdio";
    }

    private static String shellQuote(String s) {
        if (!s.isEmpty() && s.chars().allMatch(c -> Character.isLetterOrDigit(c) && c < 128 || "@%_+=:,./-".indexOf(c) >= 0)) {
            return s;
        }
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /** Credential lookup order after a 401: application credentials, the credentials provider, then the {@code [auth]} configuration. */
    private static LoginSource loginSource(Params p) {
        return url -> {
            Login l = fromCredentials(p.credentials, url.user());
            if (l == null && p.provider != null) {
                l = fromCredentials(p.provider.get(new RemoteAddress(url.scheme(), url.host(), url.port(), url.path())), url.user());
            }
            if (l == null) {
                l = ConfigLogin.find(p.target.config(), url, p.target.environment().environmentVariables());
            }
            return l;
        };
    }

    private static @Nullable Login fromCredentials(@Nullable Credentials c, @Nullable String urlUser) {
        if (RemoteCredentials.of(c) instanceof RemoteCredentials ci && ci.hasPassword() && (urlUser == null || urlUser.equals(ci.user()))) {
            // the char[] copy is wiped by usePassword; the String made from it is immutable and stays until it is collected
            return ci.usePassword(p -> new Login(ci.user(), new String(p)));
        }
        return null;
    }

    // ---- flow ----

    /** State carried through one pull. */
    private static final class Session {
        final List<Path> stageDirs = new ArrayList<>();
        final Params p;
        final Peer peer;
        final Watchdog wd;
        final WireClient wc;
        final Graph g;
        final ExchangeLimits xl;
        final HgLimits limits;
        final long respMax;
        final boolean explicit;
        final boolean bundle2;
        final boolean getbundle;
        /** Remote bookmarks (name to node). */
        final Map<String, byte[]> remoteMarks = new LinkedHashMap<>();
        /** Tips selected by name; {@code null} means all remote heads. */
        @Nullable List<byte[]> picked;
        boolean cbAttempted;
        /** The received and unpacked stream (exists only if the application enabled stream clones); it is installed into the repository inside the apply transaction. */
        @Nullable StreamStage stage;

        Session(Params p, Peer peer, Watchdog wd, long respMax, HgLimits limits) throws IOException {
            this.p = p;
            this.peer = peer;
            this.wd = wd;
            this.respMax = respMax;
            this.limits = limits;
            this.wc = new WireClient(peer, respMax);
            this.g = new Graph(RepoState.of(p.target).revlog());
            this.xl = ExchangeLimits.of(limits);
            this.explicit = !p.revisions.isEmpty() || !p.branches.isEmpty() || !p.bookmarks.isEmpty() || p.fragment != null;
            this.getbundle = peer.has("getbundle");
            this.bundle2 = peer.has("bundle2") && getbundle;
        }

        List<byte[]> wantedHeads(List<byte[]> remoteHeads) {
            return picked != null ? dedupe(picked) : remoteHeads;
        }

        boolean anyNew(List<byte[]> wanted) {
            for (byte[] h : wanted) {
                if (g.find(h) < 0) {
                    return true;
                }
            }
            return false;
        }
    }

    private static Outcome run(Params p, Peer peer, Watchdog wd, long respMax, HgLimits limits) throws IOException {
        Session s = new Session(p, peer, wd, respMax, limits);
        resolveNames(s);
        // discovery and receiving are all finished into temporary files first
        Recovery.removeStalePushSpools(p.target.layout());
        try (Recovery.PushSpool received = Recovery.openPullSpool(p.target.layout());
                Recovery.PushSpool cloneBundle = Recovery.openPullSpool(p.target.layout());
                Staging stg = new Staging(received.path())) {
            Path staged = received.path();
            Path cbFile = cloneBundle.path();
            boolean usedCb = tryCloneBundle(s, stg, cbFile);
            s.wc.headsCommand(peer.has("largefiles") ? "lheads" : "heads");
            ApplyJob.RemotePhases phases;
            if (streamV1Wanted(s)) {
                phases = receiveStreamV1(s, stg, staged);
            } else {
                phases = s.getbundle ? receiveWithGetbundle(s, stg, staged) : receiveClassic(s, stg, staged);
            }
            stg.finish();
            return new Outcome(apply(s, staged, phases), usedCb);
        } finally {
            if (s.stage != null) {
                s.stage.close();
            }
            for (Path dir : s.stageDirs) { // also remove directories of a stream that failed before becoming a stage
                io.github.search5.hg4j.internal.txn.Recovery.discardScratch(dir);
            }
        }
    }

    // ---- stream receiving ----

    /**
     * Tells whether a stream clone may be used: the application enabled it, no revisions were selected, the pull is not secret
     * and places no bookmarks, the target is not a share, and the target is empty. Otherwise a normal pull is used even if
     * streams are enabled, because a stream copies a whole history into an empty repository.
     */
    private static boolean streamAllowed(Session s) {
        Params p = s.p;
        return p.stream && !s.explicit && !p.secret && p.placements.isEmpty() && !p.target.layout().isShared() && s.g.size() == 0;
    }

    /**
     * Tells whether the remote advertises that it can serve a stream: the bundle2 {@code stream=v2} advertisement must come with
     * the old one ({@code stream} or {@code streamreqs}). A server that has secret changesets blocks streams and drops the old
     * advertisement; asking a server that only keeps the bundle2 advertisement would be refused, so a normal pull is used from
     * the start.
     */
    private static boolean remoteStreamV2(Peer peer) {
        if (!(peer.has("stream") || peer.has("streamreqs"))) {
            return false;
        }
        String v = peer.capabilities().get("bundle2");
        if (v == null) {
            return false;
        }
        List<String> st = Bundle2Caps.decode(new String(UrlQuote.unquote(v.getBytes(StandardCharsets.ISO_8859_1)),
                StandardCharsets.ISO_8859_1)).get("stream");
        return st != null && st.contains("v2");
    }

    /** Whether the legacy {@code stream_out} should be used: streams are allowed and the remote has no bundle2. */
    private static boolean streamV1Wanted(Session s) {
        return streamAllowed(s) && !s.bundle2 && (s.peer.has("stream") || s.peer.has("streamreqs"));
    }

    private static Path newStageDir(Session s) throws IOException {
        Path dir = StreamBundleFile.newStageDir(s.p.target.layout().hgDir());
        s.stageDirs.add(dir);
        return dir;
    }

    /** Adds the changesets of the unpacked changelog to the graph, so that later discovery treats them as already held. */
    private static void addStageToGraph(Graph g, StreamStage stage) throws IOException {
        io.github.search5.hg4j.internal.revlog.Revlog cl = stage.changelog();
        if (cl == null) {
            return;
        }
        byte[] nul = new byte[20];
        for (int r = 0; r < cl.count(); r++) {
            int a = cl.p1(r);
            int b = cl.p2(r);
            g.add(cl.node(r), a < 0 ? nul : cl.node(a), b < 0 ? nul : cl.node(b));
        }
    }

    /** Checks that every head the remote announced is in the received stream, before anything is installed. */
    private static void verifyStageHeads(StreamStage stage, List<byte[]> heads) throws IOException {
        io.github.search5.hg4j.internal.revlog.Revlog cl = stage.changelog();
        for (byte[] h : heads) {
            if (cl == null || cl.find(h) < 0) {
                throw new RemoteException(HgErrorKind.BAD_BUNDLE, "the stream does not contain the heads the remote advertised");
            }
        }
    }

    /** Unpacks a {@code STREAM2} part into a new scratch directory. */
    private static void takeStream2(Session s, Part part) throws IOException {
        s.stage = StreamStage.receive(newStageDir(s), part, s.wd);
    }

    /** {@code getbundle stream=1}: receives the remote's revlog files as they are and unpacks them. Phases are all public. */
    private static ApplyJob.RemotePhases receiveStream2(Session s, Staging stg, Path staged, List<byte[]> remoteHeads) throws IOException {
        Params p = s.p;
        Map<String, byte[]> args = new LinkedHashMap<>();
        args.put("heads", WireClient.latin(WireClient.joinHex(remoteHeads)));
        args.put("common", WireClient.latin(WireClient.NULL_HEX));
        args.put("bundlecaps", WireClient.latin(bundleCaps()));
        args.put("cg", WireClient.latin("0"));
        args.put("bookmarks", WireClient.latin("1"));
        args.put("listkeys", WireClient.latin("bookmarks"));
        args.put("stream", WireClient.latin("1"));
        if (s.peer.has("clonebundles") || s.peer.has("clonebundles_manifest")) {
            args.put("cbattempted", WireClient.latin(p.useCloneBundles && flag(p, "clonebundles", true) ? "1" : "0"));
        }
        Intake.Result got;
        try (InputStream in = s.peer.stream("getbundle", args)) {
            got = Intake.bundle2(in, stg.writer, s.xl, s.wd, part -> takeStream2(s, part), s.p.remoteOutput);
        } catch (RemoteException e) {
            throw withRemoteStderr(s.peer, e);
        }
        StreamStage stage = s.stage;
        if (stage == null) {
            throw new RemoteException(HgErrorKind.BAD_BUNDLE, "the remote did not send the stream data");
        }
        if (got.bookmarksSeen) {
            s.remoteMarks.putAll(got.bookmarks);
        }
        verifyStageHeads(stage, remoteHeads);
        return new ApplyJob.RemotePhases(true, n -> -1);
    }

    /**
     * When the remote reports a refusal in a bundle2 error part (a hook refusal, for example), appends what the remote wrote to
     * its standard error (hook output, for instance; SSH only). The Mercurial client shows this as {@code remote:} lines.
     */
    private static RemoteException withRemoteStderr(Peer peer, RemoteException e) {
        String d = peer.remoteDiagnostics();
        if (d.isEmpty() || e.getMessage() == null || !e.getMessage().startsWith("remote error:")) {
            return e;
        }
        return new RemoteException(e.kind(), e.getMessage() + " (remote: " + d.replace('\n', ' ') + ")", e);
    }

    /** Legacy {@code stream_out}: unpacks the status line and entries, and fetches bookmarks with {@code listkeys}. Phases cannot be received, so all are public. */
    private static ApplyJob.RemotePhases receiveStreamV1(Session s, Staging stg, Path staged) throws IOException {
        List<byte[]> remoteHeads = s.wc.heads();
        if (remoteHeads.isEmpty()) { // nothing to receive: the normal flow
            return s.getbundle ? receiveWithGetbundle(s, stg, staged) : receiveClassic(s, stg, staged);
        }
        String reqText = s.peer.capabilities().get("streamreqs");
        java.util.Set<String> reqs = new java.util.TreeSet<>();
        if (reqText == null || reqText.isEmpty()) {
            reqs.add("revlogv1");
        } else {
            reqs.addAll(Arrays.asList(reqText.split(",")));
        }
        try (InputStream in = s.peer.rawStream("stream_out", Map.of())) {
            s.stage = StreamStage.receiveV1(newStageDir(s), in, reqs, s.wd);
        }
        verifyStageHeads(s.stage, remoteHeads);
        if (s.peer.has("pushkey")) {
            s.remoteMarks.putAll(s.wc.bookmarks());
        }
        return new ApplyJob.RemotePhases(true, n -> -1);
    }

    /** Resolves {@code -r}, {@code -b}, {@code -B}, and the {@code #fragment} on the remote and reads the remote bookmarks. */
    private static void resolveNames(Session s) throws IOException {
        Params p = s.p;
        if (!p.revisions.isEmpty() && !s.peer.has("lookup")) {
            throw noLookup();
        }
        boolean needMarks = s.peer.has("pushkey") && (s.explicit || !s.bundle2);
        if (!s.explicit) {
            if (needMarks) {
                s.remoteMarks.putAll(s.wc.bookmarks());
            }
            return;
        }
        List<byte[]> picked = new ArrayList<>();
        List<String> revisions = new ArrayList<>(p.revisions);
        if (!p.branches.isEmpty() || p.fragment != null) {
            Map<String, List<byte[]>> bm = s.peer.has("branchmap") ? s.wc.branchmap() : Map.of();
            if (p.fragment != null) {
                List<byte[]> hs = bm.get(p.fragment);
                if (hs != null) {
                    picked.addAll(hs);
                } else if (!s.peer.has("lookup")) {
                    throw noLookup();
                } else {
                    revisions.add(p.fragment);
                }
            }
            for (String b : p.branches) {
                List<byte[]> hs = bm.get(b);
                if (hs == null) {
                    throw new RemoteException(HgErrorKind.UNKNOWN, "unknown branch '" + b + "'");
                }
                picked.addAll(hs);
            }
        }
        WireClient.Names names = s.wc.bookmarksAndLookups(revisions, needMarks);
        s.remoteMarks.putAll(names.bookmarks());
        picked.addAll(names.lookups());
        for (String b : p.bookmarks) {
            byte[] node = s.remoteMarks.get(b);
            if (node == null || node.length != 20) {
                throw new RemoteException(HgErrorKind.UNKNOWN, "remote bookmark " + b + " not found!");
            }
            picked.add(node);
        }
        s.picked = picked;
    }

    private static RemoteException noLookup() {
        return new RemoteException(HgErrorKind.USAGE, "other repository doesn't support revision lookup, so a rev cannot be specified.");
    }

    /** For an empty repository with no selection, downloads a clone bundle and adds it to the staging file. Returns {@code true} if one was used. */
    private static boolean tryCloneBundle(Session s, Staging stg, Path cbFile) throws IOException {
        Params p = s.p;
        boolean enabled = p.useCloneBundles && flag(p, "clonebundles", true);
        boolean advertised = s.peer.has("clonebundles") || s.peer.has("clonebundles_manifest");
        if (s.g.size() != 0 || s.explicit || !enabled || !advertised) {
            return false;
        }
        s.cbAttempted = true;
        HttpPeer dl = s.peer instanceof HttpPeer h ? h : new HttpPeer(p.url, new AddressGuard(p.policy), s.wd, p.received, u -> null,
                s.limits.connectTimeout(), s.limits.readTimeout(), s.respMax, RemoteSecurity.from(p.target.config()));
        try {
            Path got = CloneBundleStep.fetch(s.peer, dl, s.wc, s.respMax, p.target.config().getList("ui", "clonebundleprefers"),
                    flag(p, "clonebundlefallback", false), cbFile, streamAllowed(s));
            if (got == null) {
                return false;
            }
            if (StreamBundleFile.isStreamBundle(got, s.xl)) { // reached only if the manifest filter allowed streams
                s.stage = StreamBundleFile.read(got, newStageDir(s), s.xl, s.wd);
                addStageToGraph(s.g, s.stage);
                return true;
            }
            stg.addChangegroupsFrom(got, s.xl);
            scanInto(s.g, got, s.xl);
            return true;
        } finally {
            if (dl != s.peer) {
                dl.close();
            }
        }
    }

    /** For servers with {@code getbundle}: finds the common changesets and receives in one request (with phases and bookmarks too if bundle2). */
    private static ApplyJob.RemotePhases receiveWithGetbundle(Session s, Staging stg, Path staged) throws IOException {
        Params p = s.p;
        List<byte[]> remoteHeads;
        List<byte[]> commonHeads;
        if (s.peer.has("known")) {
            List<byte[]> sample = Discovery.initialSample(s.g);
            WireClient.HeadsKnown hk = s.wc.headsAndKnown(sample);
            remoteHeads = hk.heads();
            commonHeads = Discovery.modern(s.g, s.wc, s.wd, sample, hk.known(), remoteHeads).heads();
        } else { // a server without known: legacy discovery finds the common part, then getbundle is used
            remoteHeads = s.wc.heads();
            commonHeads = Discovery.classic(s.g, s.wc, s.wd, remoteHeads).bases();
        }
        if (s.g.size() > 0 && !remoteHeads.isEmpty() && commonHeads.isEmpty() && !p.force) {
            throw new RemoteException(HgErrorKind.UNRELATED, "repository is unrelated");
        }
        if (streamAllowed(s) && s.bundle2 && remoteStreamV2(s.peer) && !remoteHeads.isEmpty()) {
            return receiveStream2(s, stg, staged, remoteHeads);
        }
        List<byte[]> wanted = s.wantedHeads(remoteHeads);
        boolean needCg = s.anyNew(wanted);
        if (!s.bundle2 && !needCg) {
            return legacyPhases(p, s.peer, s.wc, s.g, remoteHeads, commonHeads); // nothing to receive: getbundle is not sent either
        }
        Map<String, byte[]> args = new LinkedHashMap<>();
        args.put("heads", WireClient.latin(WireClient.joinHex(wanted)));
        args.put("common", WireClient.latin(commonHeads.isEmpty() ? WireClient.NULL_HEX : WireClient.joinHex(commonHeads)));
        if (!s.bundle2) {
            try (InputStream in = s.peer.stream("getbundle", args)) {
                Intake.changegroup01(in, stg.writer, s.wd);
            }
            stg.finish();
            scanInto(s.g, staged, s.xl);
            return legacyPhases(p, s.peer, s.wc, s.g, remoteHeads, commonHeads);
        }
        args.put("bundlecaps", WireClient.latin(bundleCaps(p.evolutionExchange)));
        if (p.evolutionExchange) {
            args.put("obsmarkers", WireClient.latin("1"));
        }
        args.put("cg", WireClient.latin(needCg ? "1" : "0"));
        args.put("phases", WireClient.latin("1"));
        if (!s.explicit) {
            args.put("bookmarks", WireClient.latin("1"));
            args.put("listkeys", WireClient.latin("bookmarks"));
        }
        if (s.peer.has("clonebundles") || s.peer.has("clonebundles_manifest")) {
            args.put("cbattempted", WireClient.latin(p.useCloneBundles && flag(p, "clonebundles", true) ? "1" : "0"));
        }
        int knownBefore = s.g.size(); // includes the nodes of an earlier clone bundle: everything present before this getbundle's changegroup
        Intake.Result got;
        try (InputStream in = s.peer.stream("getbundle", args)) {
            got = Intake.bundle2(in, stg.writer, s.xl, s.wd, null, s.p.remoteOutput, s.p.evolutionExchange);
        } catch (RemoteException e) {
            throw withRemoteStderr(s.peer, e);
        }
        if (!s.explicit && got.bookmarksSeen) {
            s.remoteMarks.putAll(got.bookmarks);
        }
        stg.finish();
        scanInto(s.g, staged, s.xl);
        checkPhaseHeads(s.g, got, knownBefore);
        List<PartPayloads.PhaseHead> all = new java.util.ArrayList<>(got.phaseHeadsEarly);
        all.addAll(got.phaseHeads);
        return new ApplyJob.RemotePhases(false, new Phased(s.g, all)::phaseOf);
    }

    /**
     * A node named by a {@code phase-heads} part must already be in the repository when that part is processed (as observed in
     * Mercurial 7.2): an unknown node, or a node of a changegroup that has not been received yet, makes the whole pull fail
     * with {@code BAD_BUNDLE}. The null node is always known.
     */
    private static void checkPhaseHeads(Graph g, Intake.Result got, int knownBefore) throws RemoteException {
        for (PartPayloads.PhaseHead e : got.phaseHeadsEarly) {
            int i = g.find(e.node());
            if (i >= knownBefore || i < 0 && !isNull(e.node())) {
                throw unknownPhaseNode();
            }
        }
        for (PartPayloads.PhaseHead e : got.phaseHeads) {
            if (g.find(e.node()) < 0 && !isNull(e.node())) {
                throw unknownPhaseNode();
            }
        }
    }

    private static boolean isNull(byte[] node) {
        for (byte b : node) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private static RemoteException unknownPhaseNode() {
        return new RemoteException(HgErrorKind.BAD_BUNDLE, "the remote sent a phase-heads entry for a node it has not sent");
    }

    /** Servers without {@code getbundle}: finds the common part with heads, branches, and between, and receives with {@code changegroupsubset} or {@code changegroup}. */
    private static ApplyJob.RemotePhases receiveClassic(Session s, Staging stg, Path staged) throws IOException {
        List<byte[]> remoteHeads = s.wc.heads();
        Discovery.Classic c = Discovery.classic(s.g, s.wc, s.wd, remoteHeads);
        if (s.g.size() > 0 && !remoteHeads.isEmpty() && c.bases().isEmpty() && !s.p.force) {
            throw new RemoteException(HgErrorKind.UNRELATED, "repository is unrelated");
        }
        List<byte[]> wanted = s.wantedHeads(remoteHeads);
        if (s.anyNew(wanted)) {
            boolean wholeHistory = s.picked == null && c.bases().isEmpty();
            InputStream in;
            if (!wholeHistory && s.peer.has("changegroupsubset")) {
                in = s.peer.stream("changegroupsubset", WireClient.args("bases",
                        c.bases().isEmpty() ? WireClient.NULL_HEX : WireClient.joinHex(c.bases()), "heads", WireClient.joinHex(wanted)));
            } else if (s.picked != null) {
                throw new RemoteException(HgErrorKind.USAGE,
                        "partial pull cannot be done because other repository doesn't support changegroupsubset.");
            } else {
                in = s.peer.stream("changegroup", WireClient.args("roots",
                        c.roots().isEmpty() ? WireClient.NULL_HEX : WireClient.joinHex(c.roots())));
            }
            try (InputStream body = in) {
                Intake.changegroup01(body, stg.writer, s.wd);
            }
        }
        stg.finish();
        scanInto(s.g, staged, s.xl);
        return legacyPhases(s.p, s.peer, s.wc, s.g, remoteHeads, c.bases());
    }

    /** Applies everything under the repository lock in one transaction. */
    private static ApplyResult apply(Session s, Path staged, ApplyJob.RemotePhases phases) throws IOException {
        Params p = s.p;
        ApplyJob job = new ApplyJob(p.target, staged);
        job.txnName = "pull\n" + p.url.display();
        job.hookSource = "pull";
        job.hookUrl = p.url.display();
        job.sourceKey = io.github.search5.hg4j.internal.exchange.apply.SourceAlias.remoteKey(p.sourceText != null ? p.sourceText : p.url.display());
        job.undoLines = List.of(p.url.display());
        job.hooks = p.hooks;
        job.lockWaitMillis = p.lockWaitMillis;
        job.cancelled = () -> p.cancelled.getAsBoolean() || s.wd.tripped();
        job.limits = s.xl;
        job.placements = p.placements;
        job.verifyContent = p.verifyReceived;
        job.evolutionExchange = p.evolutionExchange;
        p.obsEffects = job.obsEffects;
        StreamStage stage = s.stage;
        if (stage != null) {
            job.installer = tx -> StreamInstall.install(tx, stage);
        }
        List<ApplyResult.SkippedBookmark> skipped = new ArrayList<>();
        Map<String, byte[]> marks = new TreeMap<>();
        for (Map.Entry<String, byte[]> e : s.remoteMarks.entrySet()) {
            if (io.github.search5.hg4j.internal.write.BookmarkWriter.divergent(e.getKey().getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
                continue; // diverged names are not imported even if the remote sends them
            }
            if (!validName(e.getKey()) || io.github.search5.hg4j.internal.write.BookmarkWriter.readsAsRevision(e.getKey())) {
                skipped.add(new ApplyResult.SkippedBookmark(e.getKey(), ApplyResult.SkippedBookmark.Reason.INVALID_NAME));
            } else if (e.getValue().length != 20) {
                skipped.add(new ApplyResult.SkippedBookmark(e.getKey(), ApplyResult.SkippedBookmark.Reason.INVALID_NODE));
            } else {
                marks.put(e.getKey(), e.getValue());
            }
        }
        if (p.secret) {
            // new changesets are secret, the phase of existing ones is unchanged, and remote bookmarks are not applied
            job.phaseMode = ApplyJob.PhaseMode.SECRET;
            job.applyRemoteBookmarks = false;
        } else {
            job.phaseMode = ApplyJob.PhaseMode.PULL;
            job.remote = phases;
            job.applyRemoteBookmarks = true;
            job.remoteBookmarks = marks;
            job.importBookmarks = Set.copyOf(p.bookmarks);
            job.bookmarkExcluded = p.bookmarkExcluded;
            job.preSkipped = skipped;
        }
        if (p.fetchObjects) {
            job.objectFetcher = wants -> {
                try {
                    return RemoteObjects.fetch(p, s.peer, wants, s.wd);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            };
        }
        try {
            return ChangeApplier.apply(job);
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private static boolean flag(Params p, String name, boolean dflt) throws IOException {
        try {
            return p.target.config().getBoolean("ui", name, dflt);
        } catch (io.github.search5.hg4j.errors.HgRepositoryException e) {
            throw new RemoteException(HgErrorKind.CONFIG, "invalid ui." + name + " setting", e);
        }
    }

    private static boolean validName(String name) {
        if (name.isEmpty() || !name.equals(name.strip())) {
            return false;
        }
        return name.indexOf('\n') < 0 && name.indexOf('\r') < 0 && name.indexOf('\0') < 0;
    }

    private static List<byte[]> dedupe(List<byte[]> nodes) {
        List<byte[]> out = new ArrayList<>();
        outer:
        for (byte[] n : nodes) {
            for (byte[] o : out) {
                if (Arrays.equals(o, n)) {
                    continue outer;
                }
            }
            out.add(n);
        }
        return out;
    }

    /** Returns the bundle capabilities this client announces; {@code remote-changegroup} and {@code obsmarkers} are not announced. */
    static String bundleCaps() {
        return bundleCaps(false);
    }

    /** Like {@link #bundleCaps()}; with {@code evolution} the client also announces {@code obsmarkers=V0,V1}. */
    static String bundleCaps(boolean evolution) {
        Map<String, List<String>> caps = new LinkedHashMap<>();
        caps.put("HG20", List.of());
        caps.put("bookmarks", List.of());
        caps.put("changegroup", List.of("01", "02", "03"));
        caps.put("checkheads", List.of("related"));
        caps.put("delta-compression", List.of("none", "zlib", "zstd"));
        caps.put("digests", List.of("md5", "sha1", "sha512"));
        caps.put("error", List.of("abort", "unsupportedcontent", "pushraced", "pushkey"));
        caps.put("hgtagsfnodes", List.of());
        caps.put("listkeys", List.of());
        if (evolution) {
            caps.put("obsmarkers", List.of("V0", "V1"));
        }
        caps.put("phases", List.of("heads"));
        caps.put("pushkey", List.of());
        caps.put("stream", List.of("v2"));
        String enc = Bundle2Caps.encode(caps);
        return "HG20,bundle2=" + new String(UrlQuote.quote(enc.getBytes(StandardCharsets.ISO_8859_1), false), StandardCharsets.ISO_8859_1);
    }

    // ---- phase ----

    /** Phases from an old server: {@code listkeys phases}; if there is no {@code pushkey}, everything received is public. */
    private static ApplyJob.RemotePhases legacyPhases(Params p, Peer peer, WireClient wc, Graph g, List<byte[]> remoteHeads,
            List<byte[]> commonHeads) throws IOException {
        if (!peer.has("pushkey")) {
            return new ApplyJob.RemotePhases(true, n -> -1);
        }
        WireClient.PhaseKeys keys = wc.phaseKeys();
        Phased ph;
        if (keys.publishing()) {
            List<PartPayloads.PhaseHead> heads = new ArrayList<>();
            for (byte[] h : remoteHeads) {
                heads.add(new PartPayloads.PhaseHead(0, h));
            }
            ph = new Phased(g, heads);
            return new ApplyJob.RemotePhases(true, ph::phaseOf);
        }
        ph = Phased.fromDraftRoots(g, keys.draftRoots(), commonHeads);
        return new ApplyJob.RemotePhases(false, ph::phaseOf);
    }

    /** Answers the remote's phase for each node, as Mercurial 7.2 does: {@code -1} means unknown. */
    static final class Phased {
        private final Graph g;
        private final byte[] phase;

        Phased(Graph g, List<PartPayloads.PhaseHead> entries) {
            this.g = g;
            this.phase = new byte[g.size()];
            Arrays.fill(phase, (byte) -1);
            for (int ph = 0; ph <= 1; ph++) { // secret (2) entries are not used, as in Mercurial: a received changeset never becomes secret or lower because of them
                for (PartPayloads.PhaseHead e : entries) {
                    if (e.phase() != ph) {
                        continue;
                    }
                    int start = g.find(e.node());
                    if (start < 0 || phase[start] != -1) {
                        continue;
                    }
                    java.util.ArrayDeque<Integer> stack = new java.util.ArrayDeque<>();
                    stack.push(start);
                    phase[start] = (byte) ph;
                    while (!stack.isEmpty()) {
                        int r = stack.pop();
                        for (int par : new int[] {g.p1(r), g.p2(r)}) {
                            if (par >= 0 && phase[par] == -1) {
                                phase[par] = (byte) ph;
                                stack.push(par);
                            }
                        }
                    }
                }
            }
        }

        private Phased(Graph g, byte[] phase) {
            this.g = g;
            this.phase = phase;
        }

        /** Non-publishing old server: descendants of a draft root (among the new changesets) are draft, and ancestors of the common heads are public. */
        static Phased fromDraftRoots(Graph g, List<byte[]> roots, List<byte[]> commonHeads) {
            byte[] ph = new byte[g.size()];
            Arrays.fill(ph, (byte) -1);
            for (byte[] c : commonHeads) {
                int start = g.find(c);
                if (start >= 0) {
                    markPublic(g, ph, start);
                }
            }
            java.util.Set<Integer> rootRevs = new java.util.HashSet<>();
            for (byte[] r : roots) {
                int i = g.find(r);
                if (i >= 0) {
                    rootRevs.add(i);
                }
            }
            for (int r = 0; r < g.size(); r++) {
                if (rootRevs.contains(r) || (g.p1(r) >= 0 && ph[g.p1(r)] == 1) || (g.p2(r) >= 0 && ph[g.p2(r)] == 1)) {
                    ph[r] = 1;
                } else if (r >= g.baseCount() && ph[r] == -1) {
                    ph[r] = 0;
                }
            }
            return new Phased(g, ph);
        }

        private static void markPublic(Graph g, byte[] ph, int start) {
            java.util.ArrayDeque<Integer> stack = new java.util.ArrayDeque<>();
            stack.push(start);
            ph[start] = 0;
            while (!stack.isEmpty()) {
                int r = stack.pop();
                for (int par : new int[] {g.p1(r), g.p2(r)}) {
                    if (par >= 0 && ph[par] == -1) {
                        ph[par] = 0;
                        stack.push(par);
                    }
                }
            }
        }

        int phaseOf(byte[] node) {
            int i = g.find(node);
            if (i < 0 || i >= phase.length) {
                return -1;
            }
            int v = phase[i];
            if (v >= 0) {
                return v;
            }
            return i >= g.baseCount() ? 1 : -1;
        }
    }

    // ---- reading received changesets ----

    /** Adds the changelog entries (node and parents) of the staged file to the graph; the file content is not collected on the heap. */
    static void scanInto(Graph g, Path staged, ExchangeLimits xl) throws IOException {
        try (InputStream in = Files.newInputStream(staged); BundleReader r = BundleReader.open(in, xl)) {
            ChangegroupReader.Visitor v = new ChangegroupReader.Visitor() {
                boolean changelog;

                @Override
                public void segment(Segment segment) {
                    changelog = segment.kind() == Segment.Kind.CHANGELOG;
                }

                @Override
                public void delta(DeltaEntry entry) {
                    if (changelog) {
                        g.add(entry.node(), entry.p1(), entry.p2());
                    }
                }
            };
            if (r.kind() == BundleReader.Kind.BUNDLE1) {
                new ChangegroupReader(r.bundle1Body(), 1, xl).read(v);
                return;
            }
            Part part;
            while ((part = r.nextPart()) != null) {
                if (part.kind().equals("changegroup")) {
                    byte[] ver = part.param("version");
                    int version = ChangegroupReader.parseVersion(ver == null ? "01" : new String(ver, StandardCharsets.ISO_8859_1));
                    new ChangegroupReader(part.payload(), version, xl).read(v);
                }
            }
        }
    }
}
